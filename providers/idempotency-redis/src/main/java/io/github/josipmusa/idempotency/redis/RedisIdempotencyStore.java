/*
 * Copyright 2026 Josip Musa
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.github.josipmusa.idempotency.redis;

import io.github.josipmusa.idempotency.core.AcquireResult;
import io.github.josipmusa.idempotency.core.AttributeJson;
import io.github.josipmusa.idempotency.core.IdempotencyContext;
import io.github.josipmusa.idempotency.core.IdempotencyIdentity;
import io.github.josipmusa.idempotency.core.IdempotencyStore;
import io.github.josipmusa.idempotency.core.Payload;
import io.github.josipmusa.idempotency.core.exception.IdempotencyCorruptRecordException;
import io.github.josipmusa.idempotency.core.exception.IdempotencyDurabilityException;
import io.github.josipmusa.idempotency.core.exception.IdempotencyForeignRecordException;
import io.github.josipmusa.idempotency.core.exception.IdempotencyLeaseLostException;
import io.github.josipmusa.idempotency.core.exception.IdempotencyStoreException;
import io.github.josipmusa.idempotency.core.exception.IdempotencyStoreUnavailableException;
import io.lettuce.core.KeyScanCursor;
import io.lettuce.core.RedisException;
import io.lettuce.core.RedisNoScriptException;
import io.lettuce.core.ScanArgs;
import io.lettuce.core.ScanCursor;
import io.lettuce.core.ScriptOutputType;
import io.lettuce.core.api.StatefulRedisConnection;
import io.lettuce.core.api.sync.RedisCommands;
import io.lettuce.core.codec.ByteArrayCodec;
import io.lettuce.core.codec.RedisCodec;
import io.lettuce.core.codec.StringCodec;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;

/**
 * Redis implementation of {@link IdempotencyStore}, backed by Lettuce.
 *
 * <p>Every state transition runs as one Lua script. The scripts use Redis {@code TIME}, so lock
 * ownership and expiry decisions do not depend on application clock synchronization.
 *
 * <h2>Connection</h2>
 * <p>The connection must use {@link #CODEC}, because response bodies are arbitrary binary values.
 * The caller owns the connection and is responsible for closing it.
 *
 * <pre>{@code
 * RedisClient client = RedisClient.create("redis://localhost:6379");
 * StatefulRedisConnection<String, byte[]> connection =
 *         client.connect(RedisIdempotencyStore.CODEC);
 * RedisIdempotencyStoreConfig config = RedisIdempotencyStoreConfig.builder()
 *         .keyPrefix("orders:idempotency:")
 *         .build();
 * IdempotencyStore store = new RedisIdempotencyStore(connection, config);
 * }</pre>
 *
 * <h2>Key layout</h2>
 * <p>A record lives at {@code <prefix>rec:<scope>:<key>}, so the same key under two scopes is
 * two hashes. The hash fields hold the record state.
 *
 * <h2>Namespace ownership</h2>
 * <p>Every record contains an owner and format marker. The store never overwrites or deletes data
 * without matching markers. A colliding foreign key fails closed, while purge skips it.
 *
 * <h2>Operational requirements</h2>
 * <p>Use Redis 7 or newer with persistence appropriate to the application and a {@code noeviction}
 * memory policy. An evicted live record can allow the protected operation to execute again.
 * Standalone and Sentinel deployments are supported. Redis Cluster is not supported.
 *
 * <p>Replica acknowledgement is disabled by default. When enabled, {@code WAIT} runs on the same
 * connection immediately after each mutation. A timeout means the primary may already contain the
 * mutation, so the store reports {@link IdempotencyDurabilityException} rather than implying that
 * the write failed.
 */
public class RedisIdempotencyStore implements IdempotencyStore {

    /** UTF-8 keys and raw byte values for lossless response storage. */
    public static final RedisCodec<String, byte[]> CODEC = RedisCodec.of(StringCodec.UTF8, ByteArrayCodec.INSTANCE);

    static final String RECORD_OWNER = "idempotency4j";

    /**
     * Bumped to 2 when the payload fields became {@code payload_type}, {@code payload} and
     * {@code attributes}. A record written under the previous layout fails closed as corrupt
     * rather than being read back as a payload it cannot express.
     */
    static final String FORMAT_VERSION = "2";

    private static final long MAX_POLL_INTERVAL_MS = 1_000;

    /**
     * KEYS: record. ARGV: lease duration, TTL, grace, fingerprint, lease id, owner, format.
     *
     * <p>The fingerprint argument is the empty string when the caller supplied none, and is
     * stored as such. An absent fingerprint on either side never mismatches.
     */
    private static final LuaScript ACQUIRE = LuaScript.of("""
            local rec = KEYS[1]
            local kind = redis.call('TYPE', rec).ok
            local status = nil
            if kind ~= 'none' then
                if kind ~= 'hash' then return {'FOREIGN'} end
                if redis.call('HGET', rec, 'owner') ~= ARGV[6] then return {'FOREIGN'} end
                if redis.call('HGET', rec, 'formatVersion') ~= ARGV[7] then return {'CORRUPT', 'formatVersion'} end
                status = redis.call('HGET', rec, 'status')
                if not status then return {'CORRUPT', 'status'} end
            end

            local clock = redis.call('TIME')
            local now = tonumber(clock[1]) * 1000 + math.floor(tonumber(clock[2]) / 1000)
            if status == 'COMPLETE' then
                local expiresAt = tonumber(redis.call('HGET', rec, 'expiresAt'))
                local storedFingerprint = redis.call('HGET', rec, 'fingerprint')
                if not expiresAt or not storedFingerprint then return {'CORRUPT', 'complete fields'} end
                if expiresAt > now then
                    if storedFingerprint ~= '' and ARGV[4] ~= '' and storedFingerprint ~= ARGV[4] then
                        return {'MISMATCH', storedFingerprint}
                    end
                    local payloadType = redis.call('HGET', rec, 'payload_type')
                    local completedAt = redis.call('HGET', rec, 'completedAt')
                    if not payloadType or not completedAt then return {'CORRUPT', 'payload fields'} end
                    return {'DUPLICATE',
                            payloadType,
                            redis.call('HGET', rec, 'payload') or '',
                            redis.call('HGET', rec, 'attributes') or '',
                            completedAt}
                end
            elseif status == 'IN_PROGRESS' then
                local leaseExpiresAt = tonumber(redis.call('HGET', rec, 'leaseExpiresAt'))
                if not leaseExpiresAt then return {'CORRUPT', 'leaseExpiresAt'} end
                if leaseExpiresAt > now then return {'BUSY', string.format('%.0f', leaseExpiresAt - now)} end
            elseif status ~= nil then
                return {'CORRUPT', 'status'}
            end

            local leaseDuration = tonumber(ARGV[1])
            local ttl = tonumber(ARGV[2])
            local grace = tonumber(ARGV[3])
            local leaseExpiresAt = now + leaseDuration
            local expiresAt = now + ttl
            local physicalTtl = math.max(leaseDuration, ttl) + grace
            redis.call('DEL', rec)
            redis.call('HSET', rec,
                'owner', ARGV[6],
                'formatVersion', ARGV[7],
                'status', 'IN_PROGRESS',
                'leaseExpiresAt', string.format('%.0f', leaseExpiresAt),
                'expiresAt', string.format('%.0f', expiresAt),
                'fingerprint', ARGV[4],
                'leaseId', ARGV[5])
            redis.call('PEXPIRE', rec, physicalTtl)
            return {'ACQUIRED'}
            """);

    /**
     * KEYS: record. ARGV: lease, TTL, grace, payload type, payload, attributes, owner, format.
     *
     * <p>The completion instant is the script's own {@code TIME}, not an argument: when a
     * record completed is the store's to decide, and Redis's clock is the one every other
     * expiry decision here is made against.
     */
    private static final LuaScript COMPLETE = LuaScript.of("""
            local rec = KEYS[1]
            local kind = redis.call('TYPE', rec).ok
            if kind == 'none' then return {'MISSING'} end
            if kind ~= 'hash' or redis.call('HGET', rec, 'owner') ~= ARGV[7] then return {'FOREIGN'} end
            if redis.call('HGET', rec, 'formatVersion') ~= ARGV[8] then return {'CORRUPT', 'formatVersion'} end
            local status = redis.call('HGET', rec, 'status')
            if status ~= 'IN_PROGRESS' then return {'CONFLICT', status or 'missing'} end
            if redis.call('HGET', rec, 'leaseId') ~= ARGV[1] then return {'STALE'} end

            local clock = redis.call('TIME')
            local now = tonumber(clock[1]) * 1000 + math.floor(tonumber(clock[2]) / 1000)
            local ttl = tonumber(ARGV[2])
            local physicalTtl = ttl + tonumber(ARGV[3])
            redis.call('HSET', rec,
                'status', 'COMPLETE',
                'expiresAt', string.format('%.0f', now + ttl),
                'payload_type', ARGV[4],
                'payload', ARGV[5],
                'attributes', ARGV[6],
                'completedAt', string.format('%.0f', now))
            redis.call('HDEL', rec, 'leaseExpiresAt', 'leaseId')
            redis.call('PEXPIRE', rec, physicalTtl)
            return {'OK'}
            """);

    /** KEYS: record. ARGV: lease, owner, format. */
    private static final LuaScript RELEASE = LuaScript.of("""
            local rec = KEYS[1]
            local kind = redis.call('TYPE', rec).ok
            if kind == 'none' then return {'MISSING'} end
            if kind ~= 'hash' or redis.call('HGET', rec, 'owner') ~= ARGV[2] then return {'FOREIGN'} end
            if redis.call('HGET', rec, 'formatVersion') ~= ARGV[3] then return {'CORRUPT', 'formatVersion'} end
            local status = redis.call('HGET', rec, 'status')
            if status ~= 'IN_PROGRESS' then return {'CONFLICT', status or 'missing'} end
            if redis.call('HGET', rec, 'leaseId') ~= ARGV[1] then return {'STALE'} end

            -- The record is deleted outright: a failed attempt leaves no trace, and the next
            -- acquire for this identity writes a fresh record.
            redis.call('DEL', rec)
            return {'OK'}
            """);

    /** KEYS: record. ARGV: lease, extension, grace, owner, format. */
    private static final LuaScript EXTEND_LEASE = LuaScript.of("""
            local rec = KEYS[1]
            local kind = redis.call('TYPE', rec).ok
            if kind == 'none' then return {'NOOP'} end
            if kind ~= 'hash' or redis.call('HGET', rec, 'owner') ~= ARGV[4] then return {'FOREIGN'} end
            if redis.call('HGET', rec, 'formatVersion') ~= ARGV[5] then return {'CORRUPT', 'formatVersion'} end
            if redis.call('HGET', rec, 'status') ~= 'IN_PROGRESS' then return {'NOOP'} end
            if redis.call('HGET', rec, 'leaseId') ~= ARGV[1] then return {'NOOP'} end

            local expiresAt = tonumber(redis.call('HGET', rec, 'expiresAt'))
            if not expiresAt then return {'CORRUPT', 'expiresAt'} end
            local clock = redis.call('TIME')
            local now = tonumber(clock[1]) * 1000 + math.floor(tonumber(clock[2]) / 1000)
            local newLeaseExpiresAt = now + tonumber(ARGV[2])
            local purgeableAt = math.max(expiresAt, newLeaseExpiresAt)
            local physicalTtl = math.max(1, purgeableAt - now + tonumber(ARGV[3]))
            redis.call('HSET', rec, 'leaseExpiresAt', string.format('%.0f', newLeaseExpiresAt))
            if redis.call('PTTL', rec) < physicalTtl then redis.call('PEXPIRE', rec, physicalTtl) end
            return {'OK'}
            """);

    /** KEYS: records. ARGV: owner, format. Returns the number of owned records deleted. */
    private static final LuaScript PURGE = LuaScript.of("""
            local clock = redis.call('TIME')
            local now = tonumber(clock[1]) * 1000 + math.floor(tonumber(clock[2]) / 1000)
            local deleted = 0
            for i = 1, #KEYS do
                local rec = KEYS[i]
                if redis.call('TYPE', rec).ok == 'hash'
                        and redis.call('HGET', rec, 'owner') == ARGV[1]
                        and redis.call('HGET', rec, 'formatVersion') == ARGV[2] then
                    local status = redis.call('HGET', rec, 'status')
                    local expiresAt = tonumber(redis.call('HGET', rec, 'expiresAt'))
                    local owned = false
                    if status == 'IN_PROGRESS' then
                        local leaseExpiresAt = tonumber(redis.call('HGET', rec, 'leaseExpiresAt'))
                        owned = leaseExpiresAt == nil or leaseExpiresAt > now
                    end
                    if (status == 'COMPLETE' or status == 'IN_PROGRESS')
                            and not owned and expiresAt and expiresAt <= now then
                        redis.call('DEL', rec)
                        deleted = deleted + 1
                    end
                end
            end
            return {deleted}
            """);

    private final RedisCommands<String, byte[]> commands;
    private final String recordKeyPrefix;
    private final String recordScanPattern;
    private final long pollIntervalMs;
    private final long graceMs;
    private final int purgeBatchSize;
    private final int maxPurgePagesPerCall;
    private final RedisReplicaAcknowledgement replicaAcknowledgement;
    private String purgeCursor = "0";

    public RedisIdempotencyStore(StatefulRedisConnection<String, byte[]> connection) {
        this(connection, RedisIdempotencyStoreConfig.defaults());
    }

    /** Convenience constructor for callers that only need to customize the namespace. */
    public RedisIdempotencyStore(StatefulRedisConnection<String, byte[]> connection, String keyPrefix) {
        this(
                connection,
                RedisIdempotencyStoreConfig.builder().keyPrefix(keyPrefix).build());
    }

    public RedisIdempotencyStore(
            StatefulRedisConnection<String, byte[]> connection, RedisIdempotencyStoreConfig config) {
        Objects.requireNonNull(connection, "connection must not be null");
        Objects.requireNonNull(config, "config must not be null");
        commands = connection.sync();
        recordKeyPrefix = config.keyPrefix() + "rec:";
        recordScanPattern = globEscape(recordKeyPrefix) + "*";
        pollIntervalMs = config.pollInterval().toMillis();
        graceMs = config.retentionGrace().toMillis();
        purgeBatchSize = config.purgeBatchSize();
        maxPurgePagesPerCall = config.maxPurgePagesPerCall();
        replicaAcknowledgement = config.replicaAcknowledgement();
    }

    /**
     * Reports {@code false}, and always will: Redis has no transaction a JDBC caller's business
     * writes could also be enrolled in, so a completion here can never commit with them.
     *
     * @return {@code false}
     */
    @Override
    public boolean supportsTransactionalCompletion() {
        return false;
    }

    @Override
    public AcquireResult tryAcquire(IdempotencyContext context) {
        Objects.requireNonNull(context, "context must not be null");
        long startedAtNanos = System.nanoTime();
        long waitNanos = context.waitTimeout().toNanos();
        String leaseId = UUID.randomUUID().toString();
        int busyAttempts = 0;
        boolean firstAttempt = true;
        // Remaining lease of the holder as of the last BUSY reply, reported as retryAfter
        // when the wait budget runs out. Zero until the first BUSY tells us otherwise.
        Duration remainingLease = Duration.ZERO;

        while (true) {
            if (!firstAttempt && elapsedNanos(startedAtNanos) >= waitNanos) {
                return AcquireResult.inFlight(remainingLease);
            }
            firstAttempt = false;
            BusyOr attempt = attemptAcquire(context, leaseId);
            if (attempt.result() != null) {
                return attempt.result();
            }
            remainingLease = attempt.remainingLease();

            long remainingNanos = waitNanos - elapsedNanos(startedAtNanos);
            if (remainingNanos <= 0) {
                return AcquireResult.inFlight(remainingLease);
            }
            try {
                TimeUnit.NANOSECONDS.sleep(Math.min(remainingNanos, jitteredBackoffNanos(busyAttempts++)));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return AcquireResult.inFlight(remainingLease);
            }
        }
    }

    /**
     * One {@code ACQUIRE} attempt: either a resolved {@link AcquireResult}, or a BUSY reply
     * carrying how long the current holder's lease still has to run.
     */
    private record BusyOr(AcquireResult result, Duration remainingLease) {
        static BusyOr resolved(AcquireResult result) {
            return new BusyOr(result, Duration.ZERO);
        }

        static BusyOr busy(Duration remainingLease) {
            return new BusyOr(null, remainingLease);
        }
    }

    @Override
    public void complete(IdempotencyIdentity identity, String leaseId, Payload payload, Duration ttl) {
        Objects.requireNonNull(identity, "identity must not be null");
        Objects.requireNonNull(payload, "payload must not be null");
        requireMillisecondDuration(ttl, "ttl");
        List<Object> reply = eval(
                COMPLETE,
                "complete",
                identity,
                keysFor(identity),
                arg(leaseId),
                arg(ttl.toMillis()),
                arg(graceMs),
                arg(payload.type()),
                payload.body(),
                attributesToJson(payload.attributes()),
                arg(RECORD_OWNER),
                arg(FORMAT_VERSION));
        requireOk(reply, identity, "complete");
        awaitReplication("complete", identity);
    }

    @Override
    public void release(IdempotencyIdentity identity, String leaseId) {
        Objects.requireNonNull(identity, "identity must not be null");
        List<Object> reply = eval(
                RELEASE, "release", identity, keysFor(identity), arg(leaseId), arg(RECORD_OWNER), arg(FORMAT_VERSION));
        requireOk(reply, identity, "release");
        awaitReplication("release", identity);
    }

    @Override
    public void extendLock(IdempotencyIdentity identity, String leaseId, Duration extension) {
        Objects.requireNonNull(identity, "identity must not be null");
        requireMillisecondDuration(extension, "extension");
        List<Object> reply = eval(
                EXTEND_LEASE,
                "extend lock for",
                identity,
                keysFor(identity),
                arg(leaseId),
                arg(extension.toMillis()),
                arg(graceMs),
                arg(RECORD_OWNER),
                arg(FORMAT_VERSION));
        String outcome = outcome(reply, identity, "extend lock");
        switch (outcome) {
            case "OK" -> awaitReplication("extend lock for", identity);
            case "NOOP" -> {
                // noop
            }
            case "FOREIGN" -> throw foreignRecord(identity);
            case "CORRUPT" -> throw corruptRecord(identity, reply);
            default -> throw unexpectedOutcome(outcome, identity, "extend lock");
        }
    }

    @Override
    public synchronized int purgeExpired() {
        long total = 0;
        ScanArgs scanArgs = ScanArgs.Builder.matches(recordScanPattern).limit(purgeBatchSize);
        int pages = 0;
        try {
            while (pages < maxPurgePagesPerCall) {
                KeyScanCursor<String> cursor = commands.scan(ScanCursor.of(purgeCursor), scanArgs);
                pages++;
                if (!cursor.getKeys().isEmpty()) {
                    String[] keys = cursor.getKeys().toArray(String[]::new);
                    List<Object> reply =
                            eval(PURGE, "purge expired records", null, keys, arg(RECORD_OWNER), arg(FORMAT_VERSION));
                    long deleted = number(reply, 0, "purge expired records");
                    total += deleted;
                    if (deleted > 0) {
                        awaitReplication("replicate purged records", null);
                    }
                }
                purgeCursor = cursor.isFinished() ? "0" : cursor.getCursor();
                if (cursor.isFinished()) {
                    break;
                }
            }
            return Math.toIntExact(total);
        } catch (IdempotencyStoreException e) {
            throw e;
        } catch (RedisException e) {
            throw new IdempotencyStoreUnavailableException("Failed to scan records for expiry", e);
        }
    }

    private BusyOr attemptAcquire(IdempotencyContext context, String leaseId) {
        IdempotencyIdentity identity = context.identity();
        List<Object> reply = eval(
                ACQUIRE,
                "acquire",
                identity,
                keysFor(identity),
                arg(context.leaseDuration().toMillis()),
                arg(context.ttl().toMillis()),
                arg(graceMs),
                arg(context.fingerprint().orElse("")),
                arg(leaseId),
                arg(RECORD_OWNER),
                arg(FORMAT_VERSION));

        String outcome = outcome(reply, identity, "acquire");
        return switch (outcome) {
            case "ACQUIRED" -> {
                awaitReplication("acquire", identity);
                yield BusyOr.resolved(AcquireResult.acquired(leaseId));
            }
            case "BUSY" -> BusyOr.busy(Duration.ofMillis(Long.parseLong(token(reply, 1, "acquire " + identity))));
            case "MISMATCH" ->
                BusyOr.resolved(AcquireResult.fingerprintMismatch(
                        token(reply, 1, "acquire " + identity), context.requestFingerprint()));
            case "DUPLICATE" -> BusyOr.resolved(readDuplicate(reply, identity));
            case "FOREIGN" -> throw foreignRecord(identity);
            case "CORRUPT" -> throw corruptRecord(identity, reply);
            default -> throw unexpectedOutcome(outcome, identity, "acquire");
        };
    }

    /** Materializes the {@link AcquireResult.Duplicate} carried by a {@code DUPLICATE} reply. */
    private AcquireResult readDuplicate(List<Object> reply, IdempotencyIdentity identity) {
        try {
            String type = token(reply, 1, "read payload");
            byte[] body = bytes(reply, 2, "read payload");
            Map<String, String> attributes = jsonToAttributes(bytes(reply, 3, "read payload"));
            Instant completedAt = Instant.ofEpochMilli(Long.parseLong(token(reply, 4, "read payload")));
            return AcquireResult.duplicate(new Payload(type, body, attributes), completedAt);
        } catch (IdempotencyCorruptRecordException e) {
            throw e;
        } catch (RuntimeException e) {
            throw new IdempotencyCorruptRecordException(
                    "Stored Redis payload for " + identity + " is malformed and cannot be replayed", e);
        }
    }

    private void requireOk(List<Object> reply, IdempotencyIdentity identity, String operation) {
        String result = outcome(reply, identity, operation);
        switch (result) {
            case "OK" -> {
                // do nothing
            }
            case "MISSING" ->
                throw new IdempotencyLeaseLostException(
                        "Cannot " + operation + " " + identity + ": no entry exists or it expired");
            case "CONFLICT" ->
                throw new IdempotencyLeaseLostException("Cannot " + operation + " " + identity + ": entry is "
                        + token(reply, 1, operation) + ", expected IN_PROGRESS");
            case "STALE" ->
                throw new IdempotencyLeaseLostException(
                        "Cannot " + operation + " " + identity + ": lease no longer owns the record");
            case "FOREIGN" -> throw foreignRecord(identity);
            case "CORRUPT" -> throw corruptRecord(identity, reply);
            default -> throw unexpectedOutcome(result, identity, operation);
        }
    }

    /**
     * Runs a script, naming the operation and the record in the exception if Redis fails.
     *
     * <p>The description is built only on failure: rendering an identity hashes its key, and
     * this runs on every store call.
     */
    private List<Object> eval(
            LuaScript script, String operation, IdempotencyIdentity identity, String[] keys, byte[]... args) {
        try {
            return evalCached(script, keys, args);
        } catch (RedisException e) {
            throw new IdempotencyStoreUnavailableException("Failed to " + describe(operation, identity), e);
        }
    }

    /**
     * Runs the script by digest, falling back to shipping its body when the server has not
     * seen it yet - after a restart, or when another client flushed the script cache.
     */
    @SuppressWarnings("unchecked")
    private List<Object> evalCached(LuaScript script, String[] keys, byte[]... args) {
        try {
            return (List<Object>) commands.evalsha(script.digest(), ScriptOutputType.MULTI, keys, args);
        } catch (RedisNoScriptException e) {
            return (List<Object>) commands.eval(script.body(), ScriptOutputType.MULTI, keys, args);
        }
    }

    private void awaitReplication(String operation, IdempotencyIdentity identity) {
        if (!replicaAcknowledgement.enabled()) {
            return;
        }
        try {
            long acknowledged = commands.waitForReplication(
                    replicaAcknowledgement.requiredReplicas(),
                    replicaAcknowledgement.timeout().toMillis());
            if (acknowledged < replicaAcknowledgement.requiredReplicas()) {
                throw new IdempotencyDurabilityException("Redis accepted the mutation to "
                        + describe(operation, identity) + ", but "
                        + acknowledged + " of " + replicaAcknowledgement.requiredReplicas()
                        + " required replicas acknowledged it");
            }
        } catch (IdempotencyDurabilityException e) {
            throw e;
        } catch (RedisException e) {
            throw new IdempotencyDurabilityException(
                    "Redis accepted the mutation to " + describe(operation, identity)
                            + ", but replica acknowledgement could not be confirmed",
                    e);
        }
    }

    private static String describe(String operation, IdempotencyIdentity identity) {
        return identity == null ? operation : operation + " " + identity;
    }

    private long jitteredBackoffNanos(int busyAttempts) {
        int shift = Math.min(busyAttempts, 10);
        long upperMs = pollIntervalMs > (MAX_POLL_INTERVAL_MS >> shift)
                ? MAX_POLL_INTERVAL_MS
                : Math.min(MAX_POLL_INTERVAL_MS, pollIntervalMs << shift);
        long lowerMs = Math.max(1, upperMs / 2);
        return TimeUnit.MILLISECONDS.toNanos(ThreadLocalRandom.current().nextLong(lowerMs, upperMs + 1));
    }

    private static long elapsedNanos(long startedAtNanos) {
        return System.nanoTime() - startedAtNanos;
    }

    private String[] keysFor(IdempotencyIdentity identity) {
        return new String[] {recordKeyPrefix + identity.scope() + ":" + identity.key()};
    }

    private static IdempotencyForeignRecordException foreignRecord(IdempotencyIdentity identity) {
        return new IdempotencyForeignRecordException(
                "Redis key for idempotency record " + identity + " is not owned by idempotency4j");
    }

    private static IdempotencyCorruptRecordException corruptRecord(IdempotencyIdentity identity, List<Object> reply) {
        String field = reply.size() > 1 ? token(reply, 1, "read corrupt-record reason") : "record";
        return new IdempotencyCorruptRecordException(
                "Redis record for " + identity + " has an invalid or unsupported " + field);
    }

    private static IdempotencyCorruptRecordException unexpectedOutcome(
            String outcome, IdempotencyIdentity identity, String operation) {
        return new IdempotencyCorruptRecordException(
                "Unexpected Redis " + operation + " outcome '" + outcome + "' for " + identity);
    }

    private static String outcome(List<Object> reply, IdempotencyIdentity identity, String operation) {
        if (reply == null || reply.isEmpty()) {
            throw new IdempotencyCorruptRecordException(
                    "Redis returned an empty " + operation + " result for " + identity);
        }
        return token(reply, 0, operation);
    }

    private static String globEscape(String value) {
        return value.replace("\\", "\\\\")
                .replace("*", "\\*")
                .replace("?", "\\?")
                .replace("[", "\\[");
    }

    private static void requireMillisecondDuration(Duration value, String name) {
        Objects.requireNonNull(value, name + " must not be null");
        if (value.toMillis() < 1) {
            throw new IllegalArgumentException(name + " must be at least 1ms, got: " + value);
        }
    }

    private static byte[] arg(long value) {
        return Long.toString(value).getBytes(StandardCharsets.US_ASCII);
    }

    private static byte[] arg(String value) {
        return Objects.requireNonNull(value, "Redis script argument must not be null")
                .getBytes(StandardCharsets.UTF_8);
    }

    private static String token(List<Object> reply, int index, String operation) {
        return new String(bytes(reply, index, operation), StandardCharsets.UTF_8);
    }

    private static byte[] bytes(List<Object> reply, int index, String operation) {
        try {
            return (byte[]) reply.get(index);
        } catch (IndexOutOfBoundsException | ClassCastException | NullPointerException e) {
            throw new IdempotencyCorruptRecordException("Malformed Redis result while attempting to " + operation, e);
        }
    }

    private static long number(List<Object> reply, int index, String operation) {
        try {
            return ((Number) reply.get(index)).longValue();
        } catch (IndexOutOfBoundsException | ClassCastException | NullPointerException e) {
            throw new IdempotencyCorruptRecordException("Malformed Redis result while attempting to " + operation, e);
        }
    }

    static byte[] attributesToJson(Map<String, String> attributes) {
        return AttributeJson.encode(attributes).getBytes(StandardCharsets.UTF_8);
    }

    static Map<String, String> jsonToAttributes(byte[] json) {
        if (json == null || json.length == 0) {
            return Map.of();
        }
        try {
            return AttributeJson.decode(new String(json, StandardCharsets.UTF_8));
        } catch (IdempotencyCorruptRecordException e) {
            throw new IdempotencyCorruptRecordException("Stored Redis payload attributes are malformed", e);
        }
    }
}

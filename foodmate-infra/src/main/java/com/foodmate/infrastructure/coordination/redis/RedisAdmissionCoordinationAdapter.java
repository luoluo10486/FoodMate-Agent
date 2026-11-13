package com.foodmate.infrastructure.coordination.redis;

import com.foodmate.application.runtime.admission.port.out.AdmissionCoordinationPort;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

/** 分布式 Agent 准入协调的 Redis 实现。 */
@Component
public final class RedisAdmissionCoordinationAdapter implements AdmissionCoordinationPort {
    private static final String PREFIX = "foodmate:agent:admission:";
    private static final int MAX_PRIORITY_BOOST_SECONDS = 30;
    private static final String GLOBAL_KEY = PREFIX + "active:global";
    private static final String QUEUE_KEY = PREFIX + "queue";
    private static final String USER_PREFIX = PREFIX + "active:user:";
    private static final String PERMIT_PREFIX = PREFIX + "permit:";

    private static final DefaultRedisScript<String> ACQUIRE =
            new DefaultRedisScript<>(
                    """
            local now = tonumber(ARGV[4])
            local lease_until = now + tonumber(ARGV[5])
            redis.call('ZREMRANGEBYSCORE', KEYS[1], '-inf', now)
            redis.call('ZREMRANGEBYSCORE', KEYS[2], '-inf', now)
            for _, queued_run in ipairs(redis.call('ZRANGE', KEYS[4], 0, -1)) do
              local queued_permit = 'foodmate:agent:admission:permit:' .. queued_run
              local queued_until = redis.call('HGET', queued_permit, 'queue_until')
              if queued_until == false or tonumber(queued_until) <= (now * 1000) then
                redis.call('ZREM', KEYS[4], queued_run)
                redis.call('DEL', queued_permit)
              end
            end
            for _, user_run in ipairs(redis.call('ZRANGE', KEYS[2], 0, -1)) do
              if not redis.call('ZSCORE', KEYS[1], user_run) then
                redis.call('ZREM', KEYS[2], user_run)
              end
            end
            local existing = redis.call('HGET', KEYS[3], 'state')
            if existing == 'active' then
              local active_until = redis.call('ZSCORE', KEYS[1], ARGV[1])
              if active_until and tonumber(active_until) > now then return existing end
              redis.call('ZREM', KEYS[1], ARGV[1])
              redis.call('ZREM', KEYS[2], ARGV[1])
              redis.call('DEL', KEYS[3])
            elseif existing == 'queued' then
              local queued_until = redis.call('HGET', KEYS[3], 'queue_until')
              if queued_until and tonumber(queued_until) > (now * 1000) then return existing end
              redis.call('ZREM', KEYS[4], ARGV[1])
              redis.call('DEL', KEYS[3])
            end
            local global_limit = tonumber(ARGV[6])
            local user_limit = tonumber(ARGV[7])
            local queue_limit = tonumber(ARGV[8])
            local user_active = redis.call('ZCARD', KEYS[2])
            local global_active = redis.call('ZCARD', KEYS[1])
            if global_active < global_limit and user_active < user_limit then
              redis.call('ZADD', KEYS[1], lease_until, ARGV[1])
              -- Count each active run separately. Session IDs are metadata and must not
              -- collapse two runs from one session into one user-capacity member.
              redis.call('ZADD', KEYS[2], lease_until, ARGV[1])
              redis.call('HSET', KEYS[3], 'state', 'active', 'user_id', ARGV[3], 'session_id', ARGV[2], 'run_id', ARGV[1])
              redis.call('PEXPIRE', KEYS[3], tonumber(ARGV[5]) * 1000)
              return 'active'
            end
            if redis.call('ZCARD', KEYS[4]) >= queue_limit then return 'capacity' end
            local priority_boost = math.min(tonumber(ARGV[10]) * 5, tonumber(ARGV[11]))
            redis.call('ZADD', KEYS[4], now - priority_boost, ARGV[1])
            redis.call('HSET', KEYS[3], 'state', 'queued', 'user_id', ARGV[3], 'session_id', ARGV[2], 'run_id', ARGV[1], 'queue_until', (now * 1000) + tonumber(ARGV[9]))
            redis.call('PEXPIRE', KEYS[3], tonumber(ARGV[9]))
            return 'queued'
            """,
                    String.class);

    private static final DefaultRedisScript<String> PROMOTE =
            new DefaultRedisScript<>(
                    """
            local now = tonumber(ARGV[1])
            redis.call('ZREMRANGEBYSCORE', KEYS[1], '-inf', now)
            redis.call('ZREMRANGEBYSCORE', KEYS[2], '-inf', now)
            for _, queued_run in ipairs(redis.call('ZRANGE', KEYS[4], 0, -1)) do
              local queued_permit = 'foodmate:agent:admission:permit:' .. queued_run
              local queued_until = redis.call('HGET', queued_permit, 'queue_until')
              if queued_until == false or tonumber(queued_until) <= (now * 1000) then
                redis.call('ZREM', KEYS[4], queued_run)
                redis.call('DEL', queued_permit)
              end
            end
            for _, user_run in ipairs(redis.call('ZRANGE', KEYS[2], 0, -1)) do
              if not redis.call('ZSCORE', KEYS[1], user_run) then
                redis.call('ZREM', KEYS[2], user_run)
              end
            end
            local state = redis.call('HGET', KEYS[3], 'state')
            if state ~= 'queued' then return 'none' end
            local queued_until = redis.call('HGET', KEYS[3], 'queue_until')
            if not queued_until or tonumber(queued_until) <= (now * 1000) then
              redis.call('ZREM', KEYS[4], ARGV[5])
              redis.call('DEL', KEYS[3])
              return 'expired'
            end
            if redis.call('ZCARD', KEYS[1]) >= tonumber(ARGV[2]) then return 'waiting' end
            local user_key = KEYS[2]
            if redis.call('ZCARD', user_key) >= tonumber(ARGV[3]) then return 'waiting' end
            local lease_until = now + tonumber(ARGV[4])
            redis.call('ZREM', KEYS[4], ARGV[5])
            redis.call('ZADD', KEYS[1], lease_until, ARGV[5])
            redis.call('ZADD', user_key, lease_until, ARGV[5])
            redis.call('HSET', KEYS[3], 'state', 'active')
            redis.call('HDEL', KEYS[3], 'queue_until')
            redis.call('PEXPIRE', KEYS[3], tonumber(ARGV[4]) * 1000)
            return 'active'
            """,
                    String.class);

    private static final DefaultRedisScript<Long> RELEASE =
            new DefaultRedisScript<>(
                    """
            local state = redis.call('HGET', KEYS[3], 'state')
            if not state then return 0 end
            local active_until = redis.call('ZSCORE', KEYS[1], ARGV[1])
            if state == 'active' and (not active_until or tonumber(active_until) <= tonumber(ARGV[2])) then
              redis.call('ZREM', KEYS[1], ARGV[1])
              redis.call('ZREM', KEYS[2], ARGV[1])
              redis.call('ZREM', KEYS[4], ARGV[1])
              redis.call('DEL', KEYS[3])
              return 0
            end
            redis.call('ZREM', KEYS[1], ARGV[1])
            redis.call('ZREM', KEYS[2], ARGV[1])
            redis.call('ZREM', KEYS[4], ARGV[1])
            redis.call('DEL', KEYS[3])
            return 1
            """,
                    Long.class);

    private static final DefaultRedisScript<Long> RENEW =
            new DefaultRedisScript<>(
                    """
            local state = redis.call('HGET', KEYS[3], 'state')
            if state ~= 'active' then return 0 end
            local active_until = redis.call('ZSCORE', KEYS[1], ARGV[1])
            if not active_until or tonumber(active_until) <= tonumber(ARGV[2]) then
              redis.call('ZREM', KEYS[1], ARGV[1])
              redis.call('ZREM', KEYS[2], ARGV[1])
              redis.call('DEL', KEYS[3])
              return 0
            end
            local lease_until = tonumber(ARGV[2]) + tonumber(ARGV[3])
            redis.call('ZADD', KEYS[1], lease_until, ARGV[1])
            redis.call('ZADD', KEYS[2], lease_until, ARGV[1])
            redis.call('PEXPIRE', KEYS[3], tonumber(ARGV[4]))
            return 1
            """,
                    Long.class);

    private static final DefaultRedisScript<Long> RECONCILE =
            new DefaultRedisScript<>(
                    """
            local now = tonumber(ARGV[1])
            local lease_seconds = tonumber(ARGV[2])
            local valid_count = tonumber(ARGV[3])
            local valid = {}
            for index = 1, valid_count do
              valid[ARGV[3 + index]] = true
            end
            local function remove_user_member(run_id, user_id)
              if user_id then
                redis.call('ZREM', 'foodmate:agent:admission:active:user:' .. user_id, run_id)
                return
              end
              local cursor = '0'
              repeat
                local scan = redis.call('SCAN', cursor, 'MATCH', 'foodmate:agent:admission:active:user:*', 'COUNT', 100)
                cursor = scan[1]
                for _, user_key in ipairs(scan[2]) do
                  redis.call('ZREM', user_key, run_id)
                end
              until cursor == '0'
            end
            for _, run_id in ipairs(redis.call('ZRANGE', KEYS[1], 0, -1)) do
              local permit_key = 'foodmate:agent:admission:permit:' .. run_id
              local state = redis.call('HGET', permit_key, 'state')
              local user_id = redis.call('HGET', permit_key, 'user_id')
              local active_until = redis.call('ZSCORE', KEYS[1], run_id)
              if valid[run_id] and state == 'active' and user_id and active_until and tonumber(active_until) > now then
                local lease_until = now + lease_seconds
                redis.call('ZADD', KEYS[1], lease_until, run_id)
                redis.call('ZADD', 'foodmate:agent:admission:active:user:' .. user_id, lease_until, run_id)
                redis.call('PEXPIRE', permit_key, lease_seconds * 1000)
              else
                redis.call('ZREM', KEYS[1], run_id)
                redis.call('ZREM', 'foodmate:agent:admission:queue', run_id)
                remove_user_member(run_id, user_id)
                redis.call('DEL', permit_key)
              end
            end
            return redis.call('ZCARD', KEYS[1])
            """,
                    Long.class);

    private static final DefaultRedisScript<Long> IS_ACTIVE =
            new DefaultRedisScript<>(
                    """
            local state = redis.call('HGET', KEYS[1], 'state')
            local active_until = redis.call('ZSCORE', KEYS[2], ARGV[1])
            if state == 'active' and active_until and tonumber(active_until) > tonumber(ARGV[2]) then return 1 end
            if state == 'active' then
              redis.call('ZREM', KEYS[2], ARGV[1])
              local user_id = redis.call('HGET', KEYS[1], 'user_id')
              if user_id then redis.call('ZREM', 'foodmate:agent:admission:active:user:' .. user_id, ARGV[1]) end
              redis.call('DEL', KEYS[1])
            end
            return 0
            """,
                    Long.class);

    private static final DefaultRedisScript<String> SNAPSHOT =
            new DefaultRedisScript<>(
                    """
            local now = tonumber(ARGV[1])
            redis.call('ZREMRANGEBYSCORE', KEYS[1], '-inf', now)
            for _, queued_run in ipairs(redis.call('ZRANGE', KEYS[2], 0, -1)) do
              local queued_permit = 'foodmate:agent:admission:permit:' .. queued_run
              local queued_until = redis.call('HGET', queued_permit, 'queue_until')
              if queued_until == false or tonumber(queued_until) <= (now * 1000) then
                redis.call('ZREM', KEYS[2], queued_run)
                redis.call('DEL', queued_permit)
              end
            end
            return tostring(redis.call('ZCARD', KEYS[1])) .. ':' .. tostring(redis.call('ZCARD', KEYS[2]))
            """,
                    String.class);

    private final StringRedisTemplate redis;

    public RedisAdmissionCoordinationAdapter(StringRedisTemplate redis) {
        this.redis = redis;
    }

    @Override
    public AdmissionCoordinationPort.AcquireResult acquire(
            AdmissionCoordinationPort.AcquireRequest request) {
        try {
            String result =
                    redis.execute(
                            ACQUIRE,
                            List.of(
                                    GLOBAL_KEY,
                                    userKey(request.userId()),
                                    permitKey(request.runId()),
                                    QUEUE_KEY),
                            request.runId(),
                            Long.toString(request.sessionId()),
                            Long.toString(request.userId()),
                            Long.toString(request.now().toEpochMilli() / 1000),
                            Long.toString(request.lease().toSeconds()),
                            Integer.toString(request.globalLimit()),
                            Integer.toString(request.userLimit()),
                            Integer.toString(request.queueLimit()),
                            Long.toString(request.queueLease().toMillis()),
                            Integer.toString(Math.max(0, request.priority())),
                            Integer.toString(MAX_PRIORITY_BOOST_SECONDS));
            return new AdmissionCoordinationPort.AcquireResult(
                    switch (result) {
                        case "active" -> AdmissionCoordinationPort.AcquireResult.State.ACTIVE;
                        case "queued" -> AdmissionCoordinationPort.AcquireResult.State.QUEUED;
                        case "capacity" -> AdmissionCoordinationPort.AcquireResult.State.CAPACITY;
                        default -> null;
                    });
        } catch (RuntimeException exception) {
            throw coordinationFailure(exception);
        }
    }

    @Override
    public List<String> releaseAndPromote(AdmissionCoordinationPort.ReleaseRequest request) {
        try {
            Map<Object, Object> current = redis.opsForHash().entries(permitKey(request.runId()));
            Object user = current.get("user_id");
            if (user == null) return List.of();
            Long released =
                    redis.execute(
                            RELEASE,
                            List.of(
                                    GLOBAL_KEY,
                                    userKey(Long.parseLong(user.toString())),
                                    permitKey(request.runId()),
                                    QUEUE_KEY),
                            request.runId(),
                            Long.toString(request.now().toEpochMilli() / 1000));
            if (released == null || released == 0) return List.of();

            return promoteCandidates(
                    request.globalLimit(),
                    request.userLimit(),
                    request.lease(),
                    request.now(),
                    request.maxCandidates());
        } catch (RuntimeException exception) {
            throw coordinationFailure(exception);
        }
    }

    @Override
    public List<String> promoteQueued(AdmissionCoordinationPort.PromoteRequest request) {
        try {
            return promoteCandidates(
                    request.globalLimit(),
                    request.userLimit(),
                    request.lease(),
                    request.now(),
                    request.maxCandidates());
        } catch (RuntimeException exception) {
            throw coordinationFailure(exception);
        }
    }

    @Override
    public AdmissionCoordinationPort.Snapshot snapshot() {
        try {
            String result =
                    redis.execute(
                            SNAPSHOT,
                            List.of(GLOBAL_KEY, QUEUE_KEY),
                            Long.toString(System.currentTimeMillis() / 1000));
            if (result == null) throw coordinationUnavailable();
            String[] values = result.split(":", -1);
            if (values.length != 2) throw coordinationUnavailable();
            return new AdmissionCoordinationPort.Snapshot(
                    Integer.parseInt(values[0]), Integer.parseInt(values[1]));
        } catch (RuntimeException exception) {
            throw coordinationFailure(exception);
        }
    }

    private List<String> promoteCandidates(
            int globalLimit, int userLimit, Duration lease, Instant now, int maxCandidates) {
        List<String> promoted = new ArrayList<>();
        for (String queuedRun : redis.opsForZSet().range(QUEUE_KEY, 0, maxCandidates - 1)) {
            Map<Object, Object> permit = redis.opsForHash().entries(permitKey(queuedRun));
            Object queuedUser = permit.get("user_id");
            if (queuedUser == null) continue;
            String result =
                    redis.execute(
                            PROMOTE,
                            List.of(
                                    GLOBAL_KEY,
                                    userKey(Long.parseLong(queuedUser.toString())),
                                    permitKey(queuedRun),
                                    QUEUE_KEY),
                            Long.toString(now.toEpochMilli() / 1000),
                            Integer.toString(globalLimit),
                            Integer.toString(userLimit),
                            Long.toString(lease.toSeconds()),
                            queuedRun);
            if ("active".equals(result)) promoted.add(queuedRun);
        }
        return promoted;
    }

    @Override
    public void renewActiveLeases(AdmissionCoordinationPort.RenewRequest request) {
        try {
            long nowSeconds = request.now().toEpochMilli() / 1000;
            for (String runId : redis.opsForZSet().range(GLOBAL_KEY, 0, -1)) {
                Map<Object, Object> permit = redis.opsForHash().entries(permitKey(runId));
                Object user = permit.get("user_id");
                if (user == null) continue;
                redis.execute(
                        RENEW,
                        List.of(
                                GLOBAL_KEY,
                                userKey(Long.parseLong(user.toString())),
                                permitKey(runId)),
                        runId,
                        Long.toString(nowSeconds),
                        Long.toString(request.lease().toSeconds()),
                        Long.toString(request.lease().toMillis()));
            }
        } catch (RuntimeException exception) {
            throw coordinationFailure(exception);
        }
    }

    @Override
    public void renewActiveLeases(
            AdmissionCoordinationPort.RenewRequest request, Set<String> validRunIds) {
        if (validRunIds == null) {
            renewActiveLeases(request);
            return;
        }
        try {
            List<String> arguments = new ArrayList<>(3 + validRunIds.size());
            arguments.add(Long.toString(request.now().toEpochMilli() / 1000));
            arguments.add(Long.toString(request.lease().toSeconds()));
            arguments.add(Integer.toString(validRunIds.size()));
            arguments.addAll(validRunIds);
            redis.execute(RECONCILE, List.of(GLOBAL_KEY), arguments.toArray());
        } catch (RuntimeException exception) {
            throw coordinationFailure(exception);
        }
    }

    @Override
    public boolean isActive(String runId) {
        try {
            Long active =
                    redis.execute(
                            IS_ACTIVE,
                            List.of(permitKey(runId), GLOBAL_KEY),
                            runId,
                            Long.toString(System.currentTimeMillis() / 1000));
            return active != null && active == 1L;
        } catch (RuntimeException exception) {
            throw coordinationFailure(exception);
        }
    }

    @Override
    public void requireAvailable() {
        if (redis == null) throw coordinationUnavailable();
    }

    private String userKey(long userId) {
        return USER_PREFIX + userId;
    }

    private String permitKey(String runId) {
        return PERMIT_PREFIX + runId;
    }

    private com.foodmate.shared.runtime.RuntimeException coordinationFailure(
            RuntimeException exception) {
        if (exception instanceof com.foodmate.shared.runtime.RuntimeException runtimeException)
            return runtimeException;
        return coordinationUnavailable();
    }

    private com.foodmate.shared.runtime.RuntimeException coordinationUnavailable() {
        return new com.foodmate.shared.runtime.RuntimeException(
                "RUNTIME_COORDINATION_UNAVAILABLE", "Redis admission coordination is unavailable");
    }
}

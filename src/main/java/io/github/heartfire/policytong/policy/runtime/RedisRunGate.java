package io.github.heartfire.policytong.policy.runtime;

import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;

/**
 * 管理短期运行名额与有界等待队列，不代替持久任务记录。
 * 全局并发名额、同会话互斥锁与队列均存放在 Redis，多实例共享同一份容量与队列顺序。
 */
public final class RedisRunGate {
    /** 直接申请名额（不排队），保留给旧调用方与容量基准测试。 */
    private static final DefaultRedisScript<Long> ACQUIRE = new DefaultRedisScript<>("""
            local t = redis.call('TIME')
            local now = t[1] * 1000 + math.floor(t[2] / 1000)
            redis.call('ZREMRANGEBYSCORE', KEYS[1], '-inf', now)
            if redis.call('EXISTS', KEYS[2]) == 1 then return -1 end
            if redis.call('ZCARD', KEYS[1]) >= tonumber(ARGV[2]) then return -2 end
            redis.call('SET', KEYS[2], ARGV[1], 'PX', ARGV[3])
            redis.call('ZADD', KEYS[1], now + tonumber(ARGV[3]), ARGV[1])
            redis.call('PEXPIRE', KEYS[1], tonumber(ARGV[3]) * 2)
            redis.call('HSET', KEYS[3], 'status', 'RUNNING', 'started_at', now, 'updated_at', now)
            redis.call('PEXPIRE', KEYS[3], ARGV[4])
            return 1
            """, Long.class);
    private static final DefaultRedisScript<Long> RENEW = new DefaultRedisScript<>("""
            local t = redis.call('TIME')
            local now = t[1] * 1000 + math.floor(t[2] / 1000)
            local score = redis.call('ZSCORE', KEYS[1], ARGV[1])
            if redis.call('GET', KEYS[2]) ~= ARGV[1] or not score or tonumber(score) <= now then return 0 end
            redis.call('PEXPIRE', KEYS[2], ARGV[2])
            redis.call('ZADD', KEYS[1], now + tonumber(ARGV[2]), ARGV[1])
            redis.call('PEXPIRE', KEYS[1], tonumber(ARGV[2]) * 2)
            redis.call('HSET', KEYS[3], 'updated_at', now)
            return 1
            """, Long.class);
    private static final DefaultRedisScript<Long> RELEASE = new DefaultRedisScript<>("""
            if redis.call('GET', KEYS[2]) == ARGV[1] then redis.call('DEL', KEYS[2]) end
            redis.call('ZREM', KEYS[1], ARGV[1])
            redis.call('HSET', KEYS[3], 'status', ARGV[2])
            redis.call('PEXPIRE', KEYS[3], ARGV[3])
            return 1
            """, Long.class);

    /**
     * 提交运行请求：同会话互斥 -> 队列为空且有名额则直接运行 -> 否则进入队尾。
     * KEYS: sessionKey, queue, active, queueEntries, queueSeq, runHash
     * ARGV: runId, maxRuns, maxQueue, leaseMs, retentionMs, queueHeartbeatMs
     */
    private static final DefaultRedisScript<String> SUBMIT = new DefaultRedisScript<>("""
            local t = redis.call('TIME')
            local now = t[1] * 1000 + math.floor(t[2] / 1000)
            local maxRuns = tonumber(ARGV[2])
            local maxQueue = tonumber(ARGV[3])
            local leaseMs = tonumber(ARGV[4])
            local retentionMs = tonumber(ARGV[5])
            local hb = tonumber(ARGV[6])
            local runId = ARGV[1]
            local function purge()
              local ids = redis.call('ZRANGE', KEYS[2], 0, -1)
              for _, id in ipairs(ids) do
                local raw = redis.call('HGET', KEYS[4], id)
                local expired = false
                local sess = nil
                if not raw then
                  expired = true
                else
                  local sep = string.find(raw, ':')
                  if not sep then
                    expired = true
                  else
                    local exp = tonumber(string.sub(raw, 1, sep - 1))
                    if (not exp) or exp <= now then
                      expired = true
                    else
                      sess = string.sub(raw, sep + 1)
                    end
                  end
                end
                if expired then
                  redis.call('ZREM', KEYS[2], id)
                  redis.call('HDEL', KEYS[4], id)
                  if sess and redis.call('GET', sess) == id then redis.call('DEL', sess) end
                end
              end
            end
            redis.call('ZREMRANGEBYSCORE', KEYS[3], '-inf', now)
            if redis.call('EXISTS', KEYS[1]) == 1 then return 'BUSY' end
            purge()
            local queued = redis.call('ZCARD', KEYS[2])
            local active = redis.call('ZCARD', KEYS[3])
            if queued == 0 and active < maxRuns then
              redis.call('SET', KEYS[1], runId, 'PX', leaseMs)
              redis.call('ZADD', KEYS[3], now + leaseMs, runId)
              redis.call('HSET', KEYS[6], 'status', 'RUNNING', 'started_at', now, 'updated_at', now)
              redis.call('PEXPIRE', KEYS[6], retentionMs)
              return 'RUN'
            end
            if queued >= maxQueue then return 'FULL' end
            local seq = redis.call('INCR', KEYS[5])
            redis.call('ZADD', KEYS[2], seq, runId)
            redis.call('HSET', KEYS[4], runId, tostring(now + hb) .. ':' .. KEYS[1])
            redis.call('PEXPIRE', KEYS[4], hb * 4)
            redis.call('SET', KEYS[1], runId, 'PX', hb)
            redis.call('HSET', KEYS[6], 'status', 'QUEUED', 'queued_at', now, 'updated_at', now)
            redis.call('PEXPIRE', KEYS[6], retentionMs)
            local rank = redis.call('ZRANK', KEYS[2], runId)
            return 'QUEUED:' .. tostring(rank)
            """, String.class);

    /**
     * 队首且有全局名额时原子领取名额；否则续约排队锁并返回当前前方人数。
     * KEYS: queue, active, queueEntries, runHash, sessionKey
     * ARGV: runId, maxRuns, leaseMs, retentionMs, queueHeartbeatMs
     */
    private static final DefaultRedisScript<String> POLL = new DefaultRedisScript<>("""
            local t = redis.call('TIME')
            local now = t[1] * 1000 + math.floor(t[2] / 1000)
            local runId = ARGV[1]
            local maxRuns = tonumber(ARGV[2])
            local leaseMs = tonumber(ARGV[3])
            local retentionMs = tonumber(ARGV[4])
            local hb = tonumber(ARGV[5])
            local function purge()
              local ids = redis.call('ZRANGE', KEYS[1], 0, -1)
              for _, id in ipairs(ids) do
                local raw = redis.call('HGET', KEYS[3], id)
                local expired = false
                local sess = nil
                if not raw then
                  expired = true
                else
                  local sep = string.find(raw, ':')
                  if not sep then
                    expired = true
                  else
                    local exp = tonumber(string.sub(raw, 1, sep - 1))
                    if (not exp) or exp <= now then
                      expired = true
                    else
                      sess = string.sub(raw, sep + 1)
                    end
                  end
                end
                if expired then
                  redis.call('ZREM', KEYS[1], id)
                  redis.call('HDEL', KEYS[3], id)
                  if sess and redis.call('GET', sess) == id then redis.call('DEL', sess) end
                end
              end
            end
            purge()
            local raw = redis.call('HGET', KEYS[3], runId)
            if not raw or not redis.call('ZSCORE', KEYS[1], runId) then
              redis.call('HSET', KEYS[4], 'status', 'QUEUE_EXPIRED', 'updated_at', now)
              redis.call('PEXPIRE', KEYS[4], retentionMs)
              return 'LOST'
            end
            if redis.call('GET', KEYS[5]) ~= runId then
              redis.call('ZREM', KEYS[1], runId)
              redis.call('HDEL', KEYS[3], runId)
              redis.call('HSET', KEYS[4], 'status', 'QUEUE_EXPIRED', 'updated_at', now)
              redis.call('PEXPIRE', KEYS[4], retentionMs)
              return 'LOCK_LOST'
            end
            redis.call('ZREMRANGEBYSCORE', KEYS[2], '-inf', now)
            local rank = redis.call('ZRANK', KEYS[1], runId)
            if rank == 0 and redis.call('ZCARD', KEYS[2]) < maxRuns then
              redis.call('ZREM', KEYS[1], runId)
              redis.call('HDEL', KEYS[3], runId)
              redis.call('PEXPIRE', KEYS[3], math.max(1000, hb * 4))
              redis.call('SET', KEYS[5], runId, 'PX', leaseMs)
              redis.call('ZADD', KEYS[2], now + leaseMs, runId)
              redis.call('HSET', KEYS[4], 'status', 'RUNNING', 'started_at', now, 'updated_at', now)
              redis.call('PEXPIRE', KEYS[4], retentionMs)
              return 'RUN'
            end
            redis.call('SET', KEYS[5], runId, 'PX', hb)
            redis.call('HSET', KEYS[3], runId, tostring(now + hb) .. ':' .. KEYS[5])
            redis.call('PEXPIRE', KEYS[3], hb * 4)
            redis.call('HSET', KEYS[4], 'updated_at', now)
            redis.call('PEXPIRE', KEYS[4], retentionMs)
            return 'WAIT:' .. tostring(rank)
            """, String.class);

    /** 取消排队中的请求；如果已经被领取运行则返回 0，不破坏运行中的锁。 */
    private static final DefaultRedisScript<Long> CANCEL_QUEUED = new DefaultRedisScript<>("""
            local t = redis.call('TIME')
            local now = t[1] * 1000 + math.floor(t[2] / 1000)
            if not redis.call('ZSCORE', KEYS[1], ARGV[1]) then return 0 end
            redis.call('ZREM', KEYS[1], ARGV[1])
            redis.call('HDEL', KEYS[2], ARGV[1])
            if redis.call('GET', KEYS[3]) == ARGV[1] then redis.call('DEL', KEYS[3]) end
            redis.call('HSET', KEYS[4], 'status', ARGV[2], 'updated_at', now)
            redis.call('PEXPIRE', KEYS[4], ARGV[3])
            return 1
            """, Long.class);

    public record Lease(String runId, String sessionKey) { }
    public sealed interface Admission permits Running, Queued { }
    public record Running(Lease lease) implements Admission { }
    public record Queued(String runId, String sessionKey, int ahead) implements Admission { }
    public enum PollState { RUNNING, QUEUED, LOST, LOCK_LOST }
    public record QueuePoll(PollState state, int ahead, Lease lease) { }

    public static final class Busy extends RuntimeException {
        private final String code;
        Busy(String code) { super(code); this.code = code; }
        public String code() { return code; }
    }

    private final StringRedisTemplate redis;
    private final String prefix;
    private final int maxRuns;
    private final int maxQueuedRuns;
    private final Duration leaseDuration;
    private final Duration queueHeartbeat;
    private final Duration statusRetention = Duration.ofHours(24);

    public RedisRunGate(StringRedisTemplate redis, String prefix, int maxRuns, Duration leaseDuration) {
        this(redis, prefix, maxRuns, leaseDuration, 20);
    }

    public RedisRunGate(StringRedisTemplate redis, String prefix, int maxRuns, Duration leaseDuration,
                        int maxQueuedRuns) {
        if (maxRuns < 1 || leaseDuration.toMillis() < 100 || maxQueuedRuns < 0) {
            throw new IllegalArgumentException("并发数需为正数，排队上限不能为负，租约至少为 100 毫秒");
        }
        this.redis = redis;
        this.prefix = prefix;
        this.maxRuns = maxRuns;
        this.maxQueuedRuns = maxQueuedRuns;
        this.leaseDuration = leaseDuration;
        long heartbeatMs = Math.max(100, Math.min(5000, leaseDuration.toMillis() / 3));
        this.queueHeartbeat = Duration.ofMillis(heartbeatMs);
    }

    public Lease acquire(String conversationId) {
        try {
            String sessionKey = sessionKey(conversationId);
            var lease = new Lease(UUID.randomUUID().toString(), sessionKey);
            Long result = redis.execute(ACQUIRE, List.of(activeKey(), sessionKey, runHashKey(lease.runId())),
                    lease.runId(), String.valueOf(maxRuns),
                    String.valueOf(leaseDuration.toMillis()), String.valueOf(statusRetention.toMillis()));
            if (Long.valueOf(-1).equals(result)) throw new Busy("CONVERSATION_BUSY");
            if (!Long.valueOf(1).equals(result)) throw new Busy("CAPACITY_REACHED");
            return lease;
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    public Admission submit(String conversationId) {
        try {
            String sessionKey = sessionKey(conversationId);
            String runId = UUID.randomUUID().toString();
            String result = redis.execute(SUBMIT,
                    List.of(sessionKey, queueKey(), activeKey(), queueEntriesKey(), queueSeqKey(), runHashKey(runId)),
                    runId, String.valueOf(maxRuns), String.valueOf(maxQueuedRuns),
                    String.valueOf(leaseDuration.toMillis()), String.valueOf(statusRetention.toMillis()),
                    String.valueOf(queueHeartbeat.toMillis()));
            if ("BUSY".equals(result)) throw new Busy("CONVERSATION_BUSY");
            if ("FULL".equals(result)) throw new Busy("QUEUE_FULL");
            if ("RUN".equals(result)) return new Running(new Lease(runId, sessionKey));
            if (result != null && result.startsWith("QUEUED:")) {
                return new Queued(runId, sessionKey, Integer.parseInt(result.substring("QUEUED:".length())));
            }
            throw new IllegalStateException("运行准入返回异常结果: " + result);
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    public QueuePoll pollQueued(String runId, String sessionKey) {
        String result = redis.execute(POLL,
                List.of(queueKey(), activeKey(), queueEntriesKey(), runHashKey(runId), sessionKey),
                runId, String.valueOf(maxRuns), String.valueOf(leaseDuration.toMillis()),
                String.valueOf(statusRetention.toMillis()), String.valueOf(queueHeartbeat.toMillis()));
        if ("RUN".equals(result)) {
            return new QueuePoll(PollState.RUNNING, 0, new Lease(runId, sessionKey));
        }
        if ("LOCK_LOST".equals(result)) return new QueuePoll(PollState.LOCK_LOST, 0, null);
        if (result != null && result.startsWith("WAIT:")) {
            return new QueuePoll(PollState.QUEUED, Integer.parseInt(result.substring("WAIT:".length())), null);
        }
        return new QueuePoll(PollState.LOST, 0, null);
    }

    public boolean cancelQueued(String runId, String sessionKey, String status) {
        Long result = redis.execute(CANCEL_QUEUED,
                List.of(queueKey(), queueEntriesKey(), sessionKey, runHashKey(runId)),
                runId, status == null ? "CANCELLED" : status, String.valueOf(statusRetention.toMillis()));
        return Long.valueOf(1).equals(result);
    }

    public boolean renew(Lease lease) {
        return Long.valueOf(1).equals(redis.execute(RENEW, keys(lease), lease.runId(), String.valueOf(leaseDuration.toMillis())));
    }

    public void release(Lease lease, String status) {
        redis.execute(RELEASE, keys(lease), lease.runId(), status, String.valueOf(statusRetention.toMillis()));
    }

    public long heartbeatMillis() { return Math.max(50, leaseDuration.toMillis() / 3); }
    public int maxRuns() { return maxRuns; }
    public int maxQueuedRuns() { return maxQueuedRuns; }
    public String prefix() { return prefix; }

    private String sessionKey(String conversationId) throws java.security.NoSuchAlgorithmException {
        return prefix + ":session:" + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(conversationId.getBytes(StandardCharsets.UTF_8)));
    }
    private String activeKey() { return prefix + ":active"; }
    private String queueKey() { return prefix + ":queue"; }
    private String queueEntriesKey() { return prefix + ":queue-entries"; }
    private String queueSeqKey() { return prefix + ":queue-seq"; }
    private String runHashKey(String runId) { return prefix + ":run:" + runId; }
    private List<String> keys(Lease lease) {
        return List.of(activeKey(), lease.sessionKey(), runHashKey(lease.runId()));
    }
}

package io.github.heartfire.policytong.policy.access;

import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;

import java.util.List;
import java.util.UUID;

/**
 * 公网 AI 请求频率限制：Redis ZSET 滑动窗口，登录用户按用户 ID、游客按可信来源 IP 哈希计数。
 * 仅在 policy.access.mode=public 时生效；Redis 不可用时拒绝本次请求，避免绕过保护。
 */
public final class PublicAiRateLimiter {
    private static final Logger log = LoggerFactory.getLogger(PublicAiRateLimiter.class);
    private static final DefaultRedisScript<String> CHECK = new DefaultRedisScript<>("""
            local t = redis.call('TIME')
            local now = t[1] * 1000 + math.floor(t[2] / 1000)
            local windowMs = tonumber(ARGV[2])
            local limit = tonumber(ARGV[3])
            redis.call('ZREMRANGEBYSCORE', KEYS[1], '-inf', now - windowMs)
            local count = redis.call('ZCARD', KEYS[1])
            if count >= limit then
              local oldest = redis.call('ZRANGE', KEYS[1], 0, 0, 'WITHSCORES')
              local retryMs = windowMs
              if oldest[2] then
                retryMs = math.max(1, tonumber(oldest[2]) + windowMs - now)
              end
              return 'LIMIT:' .. tostring(retryMs) .. ':' .. tostring(count)
            end
            redis.call('ZADD', KEYS[1], now, ARGV[1])
            redis.call('PEXPIRE', KEYS[1], windowMs * 2)
            return 'OK:' .. tostring(count + 1) .. ':0'
            """, String.class);

    public record Decision(boolean allowed, String code, String message, long retryAfterSeconds) {
        public static Decision permit() { return new Decision(true, null, null, 0); }
        public static Decision unavailable() {
            return new Decision(false, "RUNTIME_UNAVAILABLE", "服务暂不可用，请稍后重试。", 0);
        }
    }

    private final StringRedisTemplate redis;
    private final AiAccessProperties properties;
    private final AccessSubjectResolver subjects;
    private final String keyPrefix;

    public PublicAiRateLimiter(StringRedisTemplate redis, AiAccessProperties properties,
                               AccessSubjectResolver subjects) {
        this(redis, properties, subjects, "policy:ai:rate:");
    }

    PublicAiRateLimiter(StringRedisTemplate redis, AiAccessProperties properties,
                        AccessSubjectResolver subjects, String keyPrefix) {
        this.redis = redis;
        this.properties = properties;
        this.subjects = subjects;
        this.keyPrefix = keyPrefix;
    }

    public Decision check(UUID userId, HttpServletRequest request) {
        if (!properties.publicMode()) return Decision.permit();
        String subject = subjects.resolve(userId, request);
        int limit = Math.max(1, userId != null
                ? properties.getUserPerMinute() : properties.getGuestPerMinute());
        long windowMs = Math.max(1, properties.getWindowSeconds()) * 1000L;
        try {
            String result = redis.execute(CHECK, List.of(keyPrefix + subject),
                    UUID.randomUUID().toString(), String.valueOf(windowMs), String.valueOf(limit));
            if (result == null) return Decision.unavailable();
            if (result.startsWith("OK:")) return Decision.permit();
            if (result.startsWith("LIMIT:")) {
                String[] parts = result.split(":");
                long retryMs = parts.length > 1 ? Long.parseLong(parts[1]) : windowMs;
                long retrySeconds = Math.max(1, (retryMs + 999) / 1000);
                return new Decision(false, "RATE_LIMITED",
                        "请求过于频繁，请在 " + retrySeconds + " 秒后重试。", retrySeconds);
            }
            return Decision.unavailable();
        } catch (RuntimeException e) {
            log.warn("AI 公网限流不可用，拒绝本次请求 reason={}", e.getClass().getSimpleName());
            return Decision.unavailable();
        }
    }
}

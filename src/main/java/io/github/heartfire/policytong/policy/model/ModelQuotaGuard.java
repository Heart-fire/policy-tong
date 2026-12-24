package io.github.heartfire.policytong.policy.model;

import io.github.heartfire.policytong.policy.observability.RunMetricsRecorder;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.concurrent.TimeUnit;

/**
 * 模型共享额度保护：
 * - 在调用模型前检查 Redis 冷却标记，额度耗尽时快速失败，避免持续打爆上游；
 * - 捕获模型调用异常后分类为额度耗尽/短期限流/鉴权失败，并返回结构化 SSE 错误；
 * - 默认按模型 ID 记录冷却（单 Key / 账号级共享额度）；不自动切换模型。
 */
@Component
public final class ModelQuotaGuard {
    private static final Logger log = LoggerFactory.getLogger(ModelQuotaGuard.class);
    private static final String COOLDOWN_PREFIX = "policy:model:cooldown:";

    private final StringRedisTemplate redis;
    private final RunMetricsRecorder metrics;
    private final boolean enabled;
    private final long quotaCooldownSeconds;
    private final long rateLimitRetryAfterSeconds;
    private final long rateLimitCooldownSeconds;

    public ModelQuotaGuard(StringRedisTemplate redis, RunMetricsRecorder metrics,
                           @Value("${policy.model-quota.enabled:true}") boolean enabled,
                           @Value("${policy.model-quota.quota-cooldown-seconds:300}") long quotaCooldownSeconds,
                           @Value("${policy.model-quota.rate-limit-retry-after-seconds:5}") long rateLimitRetryAfterSeconds,
                           @Value("${policy.model-quota.rate-limit-cooldown-seconds:0}") long rateLimitCooldownSeconds) {
        this.redis = redis;
        this.metrics = metrics;
        this.enabled = enabled;
        this.quotaCooldownSeconds = Math.max(1L, quotaCooldownSeconds);
        this.rateLimitRetryAfterSeconds = Math.max(1L, rateLimitRetryAfterSeconds);
        this.rateLimitCooldownSeconds = Math.max(0L, rateLimitCooldownSeconds);
    }

    /** 请求进入模型调用前检查共享额度冷却状态；返回 null 表示可以调用。 */
    public ModelCallException precheck(String modelId) {
        if (!enabled) return null;
        String key = cooldownKey(modelId);
        try {
            String reason = redis.opsForValue().get(key);
            if (reason == null) return null;
            Long ttl = redis.getExpire(key, TimeUnit.SECONDS);
            long seconds = ttl != null && ttl > 0 ? ttl : quotaCooldownSeconds;
            if ("MODEL_RATE_LIMITED".equals(reason) || "RATE_LIMITED".equals(reason)) {
                return new ModelCallException("MODEL_RATE_LIMITED", "模型当前请求过于频繁，请稍后重试。", seconds, null);
            }
            return new ModelCallException("MODEL_QUOTA_EXHAUSTED", "模型共享额度暂不可用，请稍后重试。", seconds, null);
        } catch (RuntimeException e) {
            log.warn("model.quota.precheck_failed reason={}", e.getClass().getSimpleName());
            return null;
        }
    }

    /** 将上游模型异常转换为面向用户的分类异常，并按需写入共享额度冷却。 */
    public Throwable classify(String modelId, Throwable error) {
        if (error instanceof ModelCallException) return error;
        if (!enabled || error == null) return error;
        ModelErrorClassifier.Result result = ModelErrorClassifier.classify(error);
        switch (result.category()) {
            case QUOTA_EXHAUSTED -> {
                log.warn("model.quota.exhausted model={} status={}", modelId, result.statusCode());
                record("quota_exhausted");
                markCooldown(modelId, quotaCooldownSeconds, "MODEL_QUOTA_EXHAUSTED");
                return new ModelCallException("MODEL_QUOTA_EXHAUSTED",
                        "模型共享额度已耗尽，请稍后重试。", quotaCooldownSeconds, error);
            }
            case AUTH_FAILED -> {
                log.warn("model.quota.auth_failed model={} status={}", modelId, result.statusCode());
                record("auth_failed");
                return new ModelCallException("MODEL_AUTH_FAILED",
                        "模型服务配置异常，请联系管理员。", 0, error);
            }
            case RATE_LIMITED -> {
                long retryAfter = result.retryAfterSeconds() > 0 ? result.retryAfterSeconds() : rateLimitRetryAfterSeconds;
                log.warn("model.quota.rate_limited model={} status={} retryAfter={}s",
                        modelId, result.statusCode(), retryAfter);
                record("rate_limited");
                if (rateLimitCooldownSeconds > 0) {
                    markCooldown(modelId, Math.max(rateLimitCooldownSeconds, retryAfter), "MODEL_RATE_LIMITED");
                }
                return new ModelCallException("MODEL_RATE_LIMITED",
                        "模型当前请求过于频繁，请稍后重试。", retryAfter, error);
            }
            case NONE -> {
                return error;
            }
        }
        return error;
    }

    public Long cooldownSeconds(String modelId) {
        try {
            Long ttl = redis.getExpire(cooldownKey(modelId), TimeUnit.SECONDS);
            return ttl != null && ttl > 0 ? ttl : null;
        } catch (RuntimeException e) {
            return null;
        }
    }

    public void clearCooldown(String modelId) {
        try { redis.delete(cooldownKey(modelId)); }
        catch (RuntimeException e) { log.warn("model.quota.clear_failed reason={}", e.getClass().getSimpleName()); }
    }

    private void markCooldown(String modelId, long seconds, String reason) {
        try {
            redis.opsForValue().set(cooldownKey(modelId), reason, Duration.ofSeconds(Math.max(1L, seconds)));
        } catch (RuntimeException e) {
            log.warn("model.quota.cooldown_write_failed model={} reason={}", modelId, e.getClass().getSimpleName());
        }
    }

    private void record(String category) {
        if (metrics != null) metrics.recordModelFailure(category);
    }

    private static String cooldownKey(String modelId) {
        String safe = modelId == null || modelId.isBlank() ? "unknown" : modelId.trim().replaceAll("[^A-Za-z0-9._-]", "_");
        return COOLDOWN_PREFIX + safe;
    }
}

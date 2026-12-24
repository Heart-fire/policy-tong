package io.github.heartfire.policytong.policy.observability;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.Cursor;
import org.springframework.data.redis.core.ScanOptions;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.sql.SQLException;
import java.sql.SQLTimeoutException;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

/** 记录 Agent 运行观测指标：traceId、模式、模型、状态、耗时、输出字符数；日志 + Redis 计数，不阻塞主流程。 */
@Component
public final class RunMetricsRecorder {
    private static final Logger log = LoggerFactory.getLogger(RunMetricsRecorder.class);
    private static final String PREFIX = "policy:metrics:";
    /** 排队等待时间的累计桶上界（毫秒），用于从累计计数估算分位。 */
    private static final long[] QUEUE_WAIT_BUCKETS_MS = {1_000L, 5_000L, 10_000L, 30_000L, 60_000L, 120_000L};
    private final StringRedisTemplate redis;

    public record RunObservation(String traceId, Map<String, String> attributes, String outcome,
                                 long durationMs, long outputChars) { }

    public RunMetricsRecorder(StringRedisTemplate redis) { this.redis = redis; }

    public void record(RunObservation observation) {
        String mode = observation.attributes().getOrDefault("mode", "unknown");
        String model = observation.attributes().getOrDefault("model", "unknown");
        log.info("run.finish traceId={} mode={} model={} outcome={} durationMs={} outputChars={}",
                observation.traceId(), mode, model, observation.outcome(),
                observation.durationMs(), observation.outputChars());
        try {
            increment("runs:total", 1);
            increment("runs:status:" + safe(observation.outcome(), 32), 1);
            increment("modes:" + safe(mode, 32), 1);
            increment("models:" + safe(model, 80), 1);
            increment("duration:sum_ms", observation.durationMs());
            increment("chars:output:sum", observation.outputChars());
            String writingType = observation.attributes().get("writingType");
            if (writingType != null && !writingType.isBlank()) increment("writing-types:" + safe(writingType, 32), 1);
            String endpoint = observation.attributes().get("endpoint");
            if (endpoint != null && !endpoint.isBlank()) increment("endpoints:" + safe(endpoint, 60), 1);
            String queueWaitRaw = observation.attributes().get("queueWaitMs");
            if (queueWaitRaw != null && !queueWaitRaw.isBlank()) {
                long queueWaitMs = Math.max(0L, parseLong(queueWaitRaw));
                increment("queue:runs", 1);
                increment("queue:wait:sum_ms", queueWaitMs);
                for (long bucket : QUEUE_WAIT_BUCKETS_MS) {
                    if (queueWaitMs <= bucket) increment("queue:wait:le_" + bucket + "ms", 1);
                }
            }
        } catch (RuntimeException e) {
            log.warn("run.metrics.redis_failed reason={}", e.getClass().getSimpleName());
        }
    }

    /** 记录上游模型共享额度/限流/鉴权失败分类。 */
    public void recordModelFailure(String category) {
        try {
            increment("failures:model_" + safe(category, 32), 1);
        } catch (RuntimeException e) {
            log.warn("run.metrics.redis_failed reason={}", e.getClass().getSimpleName());
        }
    }

    /** 记录工具步骤失败：所有失败计入 tool:failures:<tool>，超时继续按类别计入 failures:<category>。 */
    public void recordToolFailure(String toolName, String summary) {
        String tool = safe(toolName, 80);
        log.warn("run.tool_failed tool={} summary={}", tool, summary == null ? "" : summary);
        try {
            increment("tool:failures:" + tool, 1);
            String category = classifyMessage(summary);
            if (category != null) {
                increment("failures:" + category, 1);
                increment("tool:timeouts:" + tool, 1);
            }
        } catch (RuntimeException e) {
            log.warn("run.metrics.redis_failed reason={}", e.getClass().getSimpleName());
        }
    }

    /** 记录运行异常中的超时/连接失败分类（异常尚未被步骤层吸收时，如快速回答 SQL 超时）。 */
    public void recordFailure(Throwable error) {
        String category = classifyFailure(error);
        if (category == null) return;
        try {
            increment("failures:" + category, 1);
        } catch (RuntimeException e) {
            log.warn("run.metrics.redis_failed reason={}", e.getClass().getSimpleName());
        }
    }

    private static String classifyFailure(Throwable error) {
        Throwable current = error;
        for (int depth = 0; current != null && depth < 8; depth++, current = current.getCause()) {
            if (current instanceof SQLTimeoutException) return "sql_timeout";
            if (current instanceof SQLException sql) {
                String state = sql.getSQLState();
                if ("57014".equals(state)) return "sql_timeout";
                if (state != null && state.startsWith("08")) return "db_connection_broken";
            }
            String category = classifyMessage(current.getMessage());
            if (category != null) return category;
        }
        return null;
    }

    private static String classifyMessage(String message) {
        if (message == null || message.isBlank()) return null;
        String text = message.toLowerCase(java.util.Locale.ROOT);
        if (text.contains("向量服务调用超时")) return "embedding_timeout";
        if (text.contains("工具执行超时")) return "tool_timeout";
        if (text.contains("取消") || text.contains("cancelled")) return null;
        if (text.contains("sql 超时") || text.contains("canceling statement due to user request")
                || text.contains("statement timeout") || text.contains("sqltimeout")) return "sql_timeout";
        if (text.contains("closed by interrupt") || text.contains("sqlstate(08006)") || text.contains("sqlstate 08006")) {
            return "db_connection_broken";
        }
        return null;
    }

    private static long parseLong(String value) {
        try { return Long.parseLong(value.trim()); }
        catch (RuntimeException e) { return 0L; }
    }

    public void recordRejected(String code) {
        log.warn("run.rejected reason={}", code);
        try {
            increment("runs:rejected", 1);
            increment("rejects:" + safe(code, 40), 1);
        } catch (RuntimeException e) {
            log.warn("run.metrics.redis_failed reason={}", e.getClass().getSimpleName());
        }
    }

    public Map<String, Object> stats() {
        Map<String, Object> out = new LinkedHashMap<>();
        try (Cursor<String> cursor = redis.scan(
                ScanOptions.scanOptions().match(PREFIX + "*").count(200).build())) {
            while (cursor.hasNext()) {
                String key = cursor.next();
                String value = redis.opsForValue().get(key);
                out.put(key.substring(PREFIX.length()), value);
            }
        } catch (RuntimeException e) {
            out.put("error", "metrics_unavailable");
        }
        out.put("collectedAt", Instant.now().toString());
        return out;
    }

    private void increment(String metric, long delta) {
        if (delta == 0) return;
        redis.opsForValue().increment(PREFIX + metric, delta);
    }

    private static String safe(String value, int max) {
        if (value == null) return "unknown";
        String cleaned = value.replaceAll("[^A-Za-z0-9_./\\-]", "_");
        return cleaned.length() > max ? cleaned.substring(0, max) : cleaned;
    }
}

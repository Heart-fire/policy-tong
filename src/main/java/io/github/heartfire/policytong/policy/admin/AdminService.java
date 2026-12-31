package io.github.heartfire.policytong.policy.admin;

import com.fasterxml.jackson.databind.JsonNode;
import io.github.heartfire.policytong.policy.auth.AuthFailure;
import io.github.heartfire.policytong.policy.document.CorpusFiles;
import io.github.heartfire.policytong.policy.document.ObjectStore;
import io.github.heartfire.policytong.policy.observability.RunMetricsRecorder;
import io.github.heartfire.policytong.policy.observability.RuntimeObservabilityService;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.net.URI;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/** 管理后台数据资源查询：只读统计、知识库文档、采集快照与附件、MinIO 对象读取。 */
@Service
public class AdminService {
    public record ObjectRead(byte[] bytes, String contentType, String filename, boolean inline) { }

    private final JdbcTemplate jdbc;
    private final ObjectStore corpusStore;
    private final RunMetricsRecorder runMetrics;
    private final RuntimeObservabilityService runtimeObservability;
    private final String endpoint;
    private final String consoleUrl;
    private final String bucket;
    private final String corpusPrefix;

    private final CollectorAdminClient collector;

    public AdminService(JdbcTemplate jdbc, @Qualifier("corpusObjectStore") ObjectStore corpusStore,
                        RunMetricsRecorder runMetrics, RuntimeObservabilityService runtimeObservability,
                        CollectorAdminClient collector,
                        @Value("${policy.storage.minio-endpoint:http://127.0.0.1:9000}") String endpoint,
                        @Value("${policy.storage.minio-console-url:http://127.0.0.1:9001}") String consoleUrl,
                        @Value("${policy.storage.minio-bucket:policy-corpus}") String bucket,
                        @Value("${policy.storage.minio-corpus-prefix:corpus}") String corpusPrefix) {
        this.jdbc = jdbc;
        this.corpusStore = corpusStore;
        this.runMetrics = runMetrics;
        this.runtimeObservability = runtimeObservability;
        this.collector = collector;
        this.endpoint = endpoint;
        this.consoleUrl = consoleUrl;
        this.bucket = bucket;
        this.corpusPrefix = corpusPrefix;
    }

    public Map<String, Object> overview() {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("stats", stats());
        result.put("storage", storageInfo());
        result.put("documents", documents());
        result.put("captures", captures());
        return result;
    }

    /** 概览页：核心统计 + 近 N 天会话/消息趋势 + 反馈好评率 + Redis 累计运行指标。 */
    public Map<String, Object> dashboard(int days) {
        int window = days == 30 ? 30 : 7;
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("days", window);
        result.put("stats", stats());
        result.put("trends", trends(window));
        result.put("feedback", feedbackSummary());
        result.put("runs", runsSummary());
        return result;
    }

    private List<Map<String, Object>> trends(int days) {
        LocalDate start = LocalDate.now().minusDays(days - 1L);
        Timestamp from = Timestamp.from(start.atStartOfDay(ZoneId.systemDefault()).toInstant());
        Map<LocalDate, Long> conversations = dailyCounts(
                "SELECT created_at::date AS d, count(*) AS c FROM policy_chat.t_conversation WHERE created_at >= ? GROUP BY created_at::date",
                from, "c");
        Map<LocalDate, long[]> messageStats = new LinkedHashMap<>();
        try {
            jdbc.query("""
                    SELECT created_at::date AS d, count(*) AS messages, count(DISTINCT user_id) AS active_users
                    FROM policy_chat.t_message WHERE created_at >= ? GROUP BY created_at::date
                    """, rs -> {
                messageStats.put(rs.getDate("d").toLocalDate(),
                        new long[]{rs.getLong("messages"), rs.getLong("active_users")});
            }, from);
        } catch (RuntimeException ignored) { }
        List<Map<String, Object>> rows = new ArrayList<>();
        for (LocalDate date = start; !date.isAfter(LocalDate.now()); date = date.plusDays(1)) {
            long[] ms = messageStats.getOrDefault(date, new long[]{0, 0});
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("date", date.toString());
            row.put("conversations", conversations.getOrDefault(date, 0L));
            row.put("messages", ms[0]);
            row.put("activeUsers", ms[1]);
            rows.add(row);
        }
        return rows;
    }

    private Map<LocalDate, Long> dailyCounts(String sql, Timestamp from, String countColumn) {
        Map<LocalDate, Long> out = new LinkedHashMap<>();
        try {
            jdbc.query(sql, rs -> {
                out.put(rs.getDate("d").toLocalDate(), rs.getLong(countColumn));
            }, from);
        } catch (RuntimeException ignored) { }
        return out;
    }

    private Map<String, Object> feedbackSummary() {
        long up = 0;
        long down = 0;
        try {
            List<Map<String, Object>> rows = jdbc.queryForList(
                    "SELECT rating, count(*) AS c FROM policy_chat.t_feedback GROUP BY rating");
            for (Map<String, Object> row : rows) {
                long c = row.get("c") == null ? 0 : ((Number) row.get("c")).longValue();
                int rating = row.get("rating") == null ? 0 : ((Number) row.get("rating")).intValue();
                if (rating > 0) up += c;
                else if (rating < 0) down += c;
            }
        } catch (RuntimeException ignored) { }
        long total = up + down;
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("total", total);
        out.put("up", up);
        out.put("down", down);
        out.put("positiveRate", total > 0 ? round1(up * 100.0 / total) : null);
        return out;
    }

    private Map<String, Object> runsSummary() {
        Map<String, Object> raw = new LinkedHashMap<>();
        try { raw.putAll(runMetrics.stats()); }
        catch (RuntimeException ignored) { }
        Map<String, Object> out = new LinkedHashMap<>();
        long total = number(raw.get("runs:total"));
        long completed = number(raw.get("runs:status:COMPLETED"));
        long durationSum = number(raw.get("duration:sum_ms"));
        out.put("total", total);
        out.put("completed", completed);
        out.put("failed", number(raw.get("runs:status:FAILED")));
        out.put("cancelled", number(raw.get("runs:status:CANCELLED")));
        out.put("rejected", number(raw.get("runs:rejected")));
        out.put("metricsAvailable", raw.containsKey("collectedAt") && !raw.containsKey("error"));
        out.put("successRate", total > 0 ? round1(completed * 100.0 / total) : null);
        out.put("durationSumMs", durationSum);
        out.put("avgDurationMs", total > 0 ? Math.round(durationSum / (double) total) : null);
        out.put("outputChars", number(raw.get("chars:output:sum")));
        out.put("statuses", namedCounts(raw, "runs:status:"));
        out.put("models", namedCounts(raw, "models:"));
        out.put("modes", namedCounts(raw, "modes:"));
        out.put("writingTypes", namedCounts(raw, "writing-types:"));
        out.put("endpoints", namedCounts(raw, "endpoints:"));
        out.put("rejects", namedCounts(raw, "rejects:"));
        out.put("failures", namedCounts(raw, "failures:"));
        out.put("toolFailures", namedCounts(raw, "tool:failures:"));
        long queueRuns = number(raw.get("queue:runs"));
        long queueWaitSum = number(raw.get("queue:wait:sum_ms"));
        out.put("queueRuns", queueRuns);
        out.put("queueWaitSumMs", queueWaitSum);
        out.put("queueWaitAvgMs", queueRuns > 0 ? round1(queueWaitSum / (double) queueRuns) : null);
        out.put("queueWaitP50Ms", queuePercentile(raw, 0.50));
        out.put("queueWaitP95Ms", queuePercentile(raw, 0.95));
        Map<String, Object> runtime = runtimeObservability.snapshot();
        out.put("runtime", runtime);
        out.put("alerts", alerts(runtime, raw, queueRuns));
        Object collectedAt = raw.get("collectedAt");
        out.put("collectedAt", collectedAt == null ? null : collectedAt.toString());
        out.put("scopeNote", "运行指标为 Redis 累计计数，与概览所选天数无关；队列等待分位按 1/5/10/30/60/120s 累计桶估算上界；当前并发/排队与 Hikari 连接池为实时快照。");
        return out;
    }

    private static final long[] QUEUE_WAIT_BUCKETS_MS = {1_000L, 5_000L, 10_000L, 30_000L, 60_000L, 120_000L};

    private static Long queuePercentile(Map<String, Object> raw, double percentile) {
        long total = number(raw.get("queue:runs"));
        if (total <= 0) return null;
        long target = (long) Math.ceil(total * percentile);
        for (long bucket : QUEUE_WAIT_BUCKETS_MS) {
            if (number(raw.get("queue:wait:le_" + bucket + "ms")) >= target) return bucket;
        }
        return 120_000L;
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> alerts(Map<String, Object> runtime, Map<String, Object> raw, long queueRuns) {
        List<Map<String, Object>> alerts = new ArrayList<>();
        long active = number(runtime.get("activeRuns"));
        long queued = number(runtime.get("queuedRuns"));
        long maxConcurrent = number(runtime.get("maxConcurrentRuns"));
        long maxQueued = number(runtime.get("maxQueuedRuns"));
        if (maxConcurrent > 0 && active >= maxConcurrent) {
            alerts.add(alert("INFO", "CONCURRENCY_FULL", "全局并发名额已满（" + active + "/" + maxConcurrent + "）"));
        }
        if (maxQueued > 0 && queued >= Math.max(1, (long) Math.floor(maxQueued * 0.8))) {
            alerts.add(alert(queued >= maxQueued ? "WARN" : "INFO", "QUEUE_PRESSURE",
                    "当前排队 " + queued + "/" + maxQueued + "，接近或达到队列上限"));
        }
        Object hikariObj = runtime.get("hikari");
        if (hikariObj instanceof Map<?, ?> hikari && Boolean.TRUE.equals(hikari.get("available"))) {
            long pending = hikari.get("threadsAwaitingConnection") instanceof Number n ? n.longValue() : 0L;
            if (pending > 0) {
                alerts.add(alert("WARN", "HIKARI_PENDING", "Hikari 有 " + pending + " 个线程在等待数据库连接"));
            }
        }
        long timeoutFailures = number(raw.get("failures:sql_timeout"))
                + number(raw.get("failures:embedding_timeout"))
                + number(raw.get("failures:tool_timeout"));
        if (timeoutFailures > 0) {
            alerts.add(alert("WARN", "TIMEOUT_FAILURES",
                    "累计出现超时失败 " + timeoutFailures + " 次（SQL " + number(raw.get("failures:sql_timeout"))
                            + " / Embedding " + number(raw.get("failures:embedding_timeout"))
                            + " / 工具 " + number(raw.get("failures:tool_timeout")) + "）"));
        }
        long broken = number(raw.get("failures:db_connection_broken"));
        if (broken > 0) {
            alerts.add(alert("WARN", "DB_CONNECTION_BROKEN", "累计出现客户端观察到的数据库连接中断 " + broken + " 次"));
        }
        long modelQuota = number(raw.get("failures:model_quota_exhausted"));
        long modelAuth = number(raw.get("failures:model_auth_failed"));
        if (modelQuota > 0 || modelAuth > 0) {
            alerts.add(alert("WARN", "MODEL_QUOTA_OR_AUTH",
                    "模型共享额度耗尽 " + modelQuota + " 次，模型鉴权/配置异常 " + modelAuth + " 次"));
        }
        long modelRate = number(raw.get("failures:model_rate_limited"));
        if (modelRate > 0) {
            alerts.add(alert("INFO", "MODEL_RATE_LIMITED", "上游模型短期限流累计 " + modelRate + " 次"));
        }
        Object cooldowns = runtime.get("modelCooldowns");
        if (cooldowns instanceof List<?> list && !list.isEmpty()) {
            for (Object item : list) {
                if (item instanceof Map<?, ?> row) {
                    Object model = row.get("model");
                    Object ttl = row.get("retryAfterSeconds");
                    alerts.add(alert("WARN", "MODEL_COOLDOWN",
                            "模型 " + model + " 共享额度冷却中，预计 " + ttl + " 秒后恢复"));
                }
            }
        }
        return alerts;
    }

    private static Map<String, Object> alert(String level, String code, String message) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("level", level);
        item.put("code", code);
        item.put("message", message);
        return item;
    }

    private List<Map<String, Object>> namedCounts(Map<String, Object> raw, String prefix) {
        List<Map<String, Object>> rows = new ArrayList<>();
        for (Map.Entry<String, Object> entry : raw.entrySet()) {
            String key = entry.getKey();
            if (!key.startsWith(prefix)) continue;
            String name = key.substring(prefix.length());
            if (name.isBlank()) continue;
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("name", "runs:status:".equals(prefix) ? name : name.replace('_', '/'));
            row.put("count", number(entry.getValue()));
            rows.add(row);
        }
        rows.sort(Comparator.comparingLong((Map<String, Object> r) -> (Long) r.get("count")).reversed());
        if (rows.size() > 20) return new ArrayList<>(rows.subList(0, 20));
        return rows;
    }

    private static long number(Object value) {
        if (value == null) return 0;
        if (value instanceof Number n) return n.longValue();
        try { return Long.parseLong(value.toString().trim()); }
        catch (NumberFormatException e) { return 0; }
    }

    private static double round1(double value) {
        return Math.round(value * 10.0) / 10.0;
    }

    /** 文档片段钻取：按版本 ID 返回文档元信息与片段列表。 */
    public Map<String, Object> documentChunks(String versionIdRaw) {
        UUID versionId;
        try { versionId = UUID.fromString(versionIdRaw); }
        catch (RuntimeException e) { throw new AuthFailure(400, "INVALID_REQUEST", "文档标识无效"); }
        List<Map<String, Object>> docs = jdbc.query("""
                SELECT v.id, v.title, v.parser_recipe, v.created_at, d.source_id,
                       COALESCE(s.manifest_entry->>'final_url', s.url) AS url
                FROM policy_corpus.t_policy_version v
                JOIN policy_corpus.t_policy_document d ON d.id=v.document_id
                LEFT JOIN policy_corpus.t_source_capture s ON s.id=v.origin_capture_id
                WHERE v.id=?
                """, (rs, rowNum) -> {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("versionId", rs.getObject("id", UUID.class).toString());
            row.put("title", rs.getString("title"));
            row.put("sourceId", rs.getString("source_id"));
            row.put("parserRecipe", rs.getString("parser_recipe"));
            row.put("url", rs.getString("url"));
            Timestamp created = rs.getTimestamp("created_at");
            row.put("createdAt", created == null ? null : created.toInstant().toString());
            return row;
        }, versionId);
        if (docs.isEmpty()) throw new AuthFailure(404, "DOCUMENT_NOT_FOUND", "文档不存在");
        List<Map<String, Object>> chunks = jdbc.query("""
                SELECT id, ordinal, block_id, kind, location, text
                FROM policy_corpus.t_policy_chunk
                WHERE version_id=? ORDER BY ordinal LIMIT 1000
                """, (rs, rowNum) -> {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", rs.getObject("id", UUID.class).toString());
            row.put("ordinal", rs.getInt("ordinal"));
            row.put("blockId", rs.getString("block_id"));
            row.put("kind", rs.getString("kind"));
            row.put("location", rs.getString("location"));
            row.put("text", rs.getString("text"));
            return row;
        }, versionId);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("document", docs.get(0));
        result.put("chunks", chunks);
        return result;
    }

    /** 用户列表（只读，不返回密码哈希）。 */
    public List<Map<String, Object>> users() {
        try {
            return jdbc.query("""
                    SELECT u.username, u.display_name, u.gender, u.role, u.created_at, u.updated_at,
                           (SELECT count(*) FROM policy_chat.t_conversation c WHERE c.user_id=u.id) AS conversations,
                           (SELECT count(*) FROM policy_chat.t_message m WHERE m.user_id=u.id) AS messages,
                           (SELECT count(*) FROM policy_chat.t_favorite_collection f WHERE f.user_id=u.id) AS favorites,
                           (SELECT count(*) FROM policy_chat.t_feedback fb WHERE fb.user_id=u.id) AS feedback
                    FROM policy_auth.t_user u ORDER BY u.created_at DESC
                    """, (rs, rowNum) -> {
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("username", rs.getString("username"));
                row.put("displayName", rs.getString("display_name"));
                row.put("gender", rs.getString("gender"));
                row.put("role", rs.getString("role"));
                row.put("conversations", rs.getLong("conversations"));
                row.put("messages", rs.getLong("messages"));
                row.put("favorites", rs.getLong("favorites"));
                row.put("feedback", rs.getLong("feedback"));
                Timestamp created = rs.getTimestamp("created_at");
                row.put("createdAt", created == null ? null : created.toInstant().toString());
                Timestamp updated = rs.getTimestamp("updated_at");
                row.put("updatedAt", updated == null ? null : updated.toInstant().toString());
                return row;
            });
        } catch (RuntimeException e) {
            return List.of();
        }
    }

    /** 认证审计事件（只读，最近 N 条）。 */
    public List<Map<String, Object>> authEvents(int limit) {
        int max = Math.max(1, Math.min(limit <= 0 ? 100 : limit, 200));
        try {
            return jdbc.query("""
                    SELECT event_type, username, ip, detail, created_at
                    FROM policy_auth.t_auth_event ORDER BY created_at DESC LIMIT ?
                    """, (rs, rowNum) -> {
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("eventType", rs.getString("event_type"));
                row.put("username", rs.getString("username"));
                row.put("ip", rs.getString("ip"));
                row.put("detail", rs.getString("detail"));
                Timestamp created = rs.getTimestamp("created_at");
                row.put("createdAt", created == null ? null : created.toInstant().toString());
                return row;
            }, max);
        } catch (RuntimeException e) {
            return List.of();
        }
    }

    /** 运行与模型页：Redis 累计运行指标 + 向量模型配置 + 最近入库任务。 */
    public Map<String, Object> runs() {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("runs", runsSummary());
        List<Map<String, Object>> profiles = new ArrayList<>();
        try {
            jdbc.query("""
                    SELECT id, provider, model, revision, dimensions
                    FROM policy_corpus.t_embedding_profile ORDER BY id
                    """, rs -> {
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("id", rs.getString("id"));
                row.put("provider", rs.getString("provider"));
                row.put("model", rs.getString("model"));
                row.put("revision", rs.getString("revision"));
                row.put("dimensions", rs.getInt("dimensions"));
                profiles.add(row);
            });
        } catch (RuntimeException ignored) { }
        result.put("embeddingProfiles", profiles);
        List<Map<String, Object>> tasks = new ArrayList<>();
        try {
            jdbc.query("""
                    SELECT id, task_type, operation_key, status, attempts, max_attempts,
                           last_error_code, created_at, updated_at
                    FROM policy_ingestion.t_policy_ingest_task ORDER BY created_at DESC LIMIT 50
                    """, rs -> {
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("id", rs.getObject("id", UUID.class).toString());
                row.put("taskType", rs.getString("task_type"));
                row.put("operationKey", rs.getString("operation_key"));
                row.put("status", rs.getString("status"));
                row.put("attempts", rs.getInt("attempts"));
                row.put("maxAttempts", rs.getInt("max_attempts"));
                row.put("lastErrorCode", rs.getString("last_error_code"));
                Timestamp created = rs.getTimestamp("created_at");
                row.put("createdAt", created == null ? null : created.toInstant().toString());
                Timestamp updated = rs.getTimestamp("updated_at");
                row.put("updatedAt", updated == null ? null : updated.toInstant().toString());
                tasks.add(row);
            });
        } catch (RuntimeException ignored) { }
        result.put("ingestTasks", tasks);
        result.put("attachmentProgress", attachmentProgress());
        return result;
    }

    /** 政策更新页：读取 MinIO updates/ 下的定向回归报告（由 apply-update + policy-update-eval 产出并发布）。 */
    public Map<String, Object> policyUpdates() {
        List<Map<String, Object>> updates = new ArrayList<>();
        String error = null;
        try {
            for (var object : corpusStore.list("updates/")) {
                Map<String, Object> view = new LinkedHashMap<>();
                view.put("key", object.key());
                view.put("size", object.size());
                try {
                    JsonNode node = CorpusFiles.JSON.readTree(corpusStore.get(object.key()));
                    view.put("available", true);
                    view.put("generatedAt", node.path("generatedAt").asText(null));
                    view.put("sourceId", firstText(node, "sourceId", "source_id"));
                    view.put("batchId", firstText(node, "batchId", "batch_id"));
                    view.put("manifestKey", firstText(node, "manifestKey", "manifest_key"));
                    JsonNode changedItems = node.path("changedItems");
                    int derivedNew = 0, derivedChanged = 0;
                    if (changedItems.isArray()) {
                        for (JsonNode item : changedItems) {
                            String type = firstText(item, "changeType", "change_type");
                            if ("NEW".equals(type)) derivedNew++;
                            else if ("CHANGED".equals(type)) derivedChanged++;
                        }
                    }
                    view.put("newCount", intValue(node, derivedNew, "newCount", "new_count"));
                    view.put("changedCount", intValue(node, derivedChanged, "changedCount", "changed_count"));
                    view.put("unchangedCount", intValue(node, 0, "unchangedCount", "unchanged_count"));
                    JsonNode summary = node.path("summary");
                    view.put("status", summary.path("status").asText("unknown"));
                    JsonNode affectedCases = node.path("affectedCases");
                    view.put("affectedCaseCount", summary.has("affectedCaseCount")
                            ? summary.path("affectedCaseCount").asInt() : affectedCases.size());
                    view.put("changedItems", changedItems);
                    view.put("affectedCases", affectedCases);
                    view.put("comparison", node.path("comparison"));
                    view.put("summary", summary);
                } catch (Exception e) {
                    view.put("available", false);
                    view.put("error", "更新报告解析失败");
                }
                updates.add(view);
            }
            updates.sort(Comparator.comparing((Map<String, Object> item) ->
                    String.valueOf(item.getOrDefault("generatedAt", ""))).reversed());
            if (updates.size() > 50) updates = new ArrayList<>(updates.subList(0, 50));
        } catch (IOException | RuntimeException e) {
            error = "读取更新记录失败";
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("updates", updates);
        if (error != null) result.put("error", error);
        return result;
    }

    private static String firstText(JsonNode node, String camel, String snake) {
        String value = node.path(camel).asText("");
        if (value.isBlank()) value = node.path(snake).asText("");
        return value;
    }

    private static int intValue(JsonNode node, int fallback, String camel, String snake) {
        if (node.has(camel) && node.path(camel).isIntegralNumber()) return node.path(camel).asInt();
        if (node.has(snake) && node.path(snake).isIntegralNumber()) return node.path(snake).asInt();
        return fallback;
    }

    /** 附件解析进度：解析任务状态汇总、附件状态汇总与按批次拆分。 */
    private Map<String, Object> attachmentProgress() {
        Map<String, Object> progress = new LinkedHashMap<>();
        Map<String, Long> taskCounts = new LinkedHashMap<>();
        for (String status : List.of("PENDING", "RETRY_WAIT", "RUNNING", "SUCCEEDED", "FAILED", "REJECTED")) {
            taskCounts.put(status, 0L);
        }
        try {
            jdbc.query("""
                    SELECT status, count(*) AS count
                    FROM policy_ingestion.t_policy_ingest_task
                    WHERE task_type = 'PARSE_ATTACHMENT'
                    GROUP BY status
                    """, rs -> {
                taskCounts.put(rs.getString("status"), rs.getLong("count"));
            });
        } catch (RuntimeException ignored) { }
        progress.put("tasks", taskCounts);
        progress.put("taskTotal", taskCounts.values().stream().mapToLong(Long::longValue).sum());

        Map<String, Long> attachmentCounts = new LinkedHashMap<>();
        for (String status : List.of("PENDING", "PARSED", "INDEXED", "NEEDS_EXTERNAL_PARSE", "REJECTED", "FAILED")) {
            attachmentCounts.put(status, 0L);
        }
        try {
            jdbc.query("""
                    SELECT status, count(*) AS count
                    FROM policy_corpus.t_policy_attachment
                    GROUP BY status
                    """, rs -> {
                attachmentCounts.put(rs.getString("status"), rs.getLong("count"));
            });
        } catch (RuntimeException ignored) { }
        progress.put("attachments", attachmentCounts);
        progress.put("attachmentTotal", attachmentCounts.values().stream().mapToLong(Long::longValue).sum());

        Map<String, Map<String, Object>> byBatch = new LinkedHashMap<>();
        try {
            jdbc.query("""
                    SELECT s.batch_id, a.status, count(*) AS count
                    FROM policy_corpus.t_policy_attachment a
                    JOIN policy_corpus.t_policy_version v ON v.id = a.parent_version_id
                    JOIN policy_corpus.t_source_capture s ON s.id = v.origin_capture_id
                    GROUP BY s.batch_id, a.status
                    ORDER BY s.batch_id DESC
                    """, rs -> {
                Map<String, Object> row = batchProgress(byBatch, rs.getString("batch_id"));
                long count = rs.getLong("count");
                row.put(rs.getString("status"), count);
                row.put("total", ((Number) row.get("total")).longValue() + count);
            });
        } catch (RuntimeException ignored) { }
        try {
            jdbc.query("""
                    SELECT s.batch_id, t.status, count(*) AS count
                    FROM policy_ingestion.t_policy_ingest_task t
                    JOIN policy_corpus.t_policy_attachment a ON a.id::text = t.payload->>'attachmentId'
                    JOIN policy_corpus.t_policy_version v ON v.id = a.parent_version_id
                    JOIN policy_corpus.t_source_capture s ON s.id = v.origin_capture_id
                    WHERE t.task_type = 'PARSE_ATTACHMENT'
                    GROUP BY s.batch_id, t.status
                    """, rs -> {
                Map<String, Object> row = batchProgress(byBatch, rs.getString("batch_id"));
                @SuppressWarnings("unchecked")
                Map<String, Long> taskStatus = (Map<String, Long>) row.computeIfAbsent(
                        "taskStatus", k -> new LinkedHashMap<String, Long>());
                taskStatus.put(rs.getString("status"), rs.getLong("count"));
            });
        } catch (RuntimeException ignored) { }
        List<Map<String, Object>> batches = new ArrayList<>(byBatch.values());
        if (batches.size() > 10) batches = batches.subList(0, 10);
        progress.put("batches", batches);
        return progress;
    }

    private static Map<String, Object> batchProgress(Map<String, Map<String, Object>> byBatch, String batchId) {
        return byBatch.computeIfAbsent(batchId, key -> {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("batchId", key);
            row.put("total", 0L);
            row.put("PENDING", 0L);
            row.put("PARSED", 0L);
            row.put("INDEXED", 0L);
            row.put("NEEDS_EXTERNAL_PARSE", 0L);
            row.put("REJECTED", 0L);
            row.put("FAILED", 0L);
            return row;
        });
    }

    private Map<String, Object> stats() {
        Map<String, Object> stats = new LinkedHashMap<>();
        stats.put("documents", count("SELECT count(*) FROM policy_corpus.t_policy_document"));
        stats.put("versions", count("SELECT count(*) FROM policy_corpus.t_policy_version"));
        stats.put("chunks", count("SELECT count(*) FROM policy_corpus.t_policy_chunk"));
        stats.put("embeddings", count("SELECT count(*) FROM policy_corpus.t_policy_embedding"));
        stats.put("captures", count("SELECT count(*) FROM policy_corpus.t_source_capture"));
        stats.put("indexedDocuments", count("SELECT count(*) FROM policy_corpus.t_document_index"));
        stats.put("users", count("SELECT count(*) FROM policy_auth.t_user"));
        stats.put("authEvents", count("SELECT count(*) FROM policy_auth.t_auth_event"));
        stats.put("conversations", count("SELECT count(*) FROM policy_chat.t_conversation"));
        stats.put("messages", count("SELECT count(*) FROM policy_chat.t_message"));
        stats.put("favoriteCollections", count("SELECT count(*) FROM policy_chat.t_favorite_collection"));
        stats.put("favoriteItems", count("SELECT count(*) FROM policy_chat.t_favorite_item"));
        stats.put("feedback", count("SELECT count(*) FROM policy_chat.t_feedback"));
        stats.put("ingestTasks", count("SELECT count(*) FROM policy_ingestion.t_policy_ingest_task"));
        return stats;
    }

    private long count(String sql) {
        try {
            Long value = jdbc.queryForObject(sql, Long.class);
            return value == null ? 0 : value;
        } catch (RuntimeException e) {
            return 0;
        }
    }

    private long count(String sql, Object... args) {
        try {
            Long value = jdbc.queryForObject(sql, Long.class, args);
            return value == null ? 0 : value;
        } catch (RuntimeException e) {
            return 0;
        }
    }

    /** 知识库容量统计：文档/片段/向量/附件计数、PostgreSQL 表占用与 MinIO 对象占用（按前缀汇总）。 */
    public Map<String, Object> capacity() {
        Map<String, Object> result = new LinkedHashMap<>();
        Map<String, Object> counts = new LinkedHashMap<>();
        counts.put("documents", count("SELECT count(*) FROM policy_corpus.t_policy_document"));
        counts.put("indexedDocuments", count("SELECT count(*) FROM policy_corpus.t_document_index"));
        counts.put("versions", count("SELECT count(*) FROM policy_corpus.t_policy_version"));
        counts.put("chunks", count("SELECT count(*) FROM policy_corpus.t_policy_chunk"));
        counts.put("embeddings", count("SELECT count(*) FROM policy_corpus.t_policy_embedding"));
        counts.put("captures", count("SELECT count(*) FROM policy_corpus.t_source_capture"));
        counts.put("attachments", count("SELECT count(*) FROM policy_corpus.t_policy_attachment"));
        Map<String, Long> attachmentStatus = new LinkedHashMap<>();
        try {
            jdbc.query("SELECT status, count(*) AS c FROM policy_corpus.t_policy_attachment GROUP BY status", rs -> {
                attachmentStatus.put(rs.getString("status"), rs.getLong("c"));
            });
        } catch (RuntimeException ignored) { }
        counts.put("attachmentStatus", attachmentStatus);
        result.put("counts", counts);

        Map<String, Object> pg = new LinkedHashMap<>();
        try {
            pg.put("available", true);
            pg.put("databaseBytes", jdbc.queryForObject("SELECT pg_database_size(current_database())", Long.class));
            List<Map<String, Object>> tables = jdbc.query("""
                    SELECT c.relname AS name,
                           pg_total_relation_size(c.oid) AS total_bytes,
                           pg_relation_size(c.oid) AS heap_bytes,
                           pg_indexes_size(c.oid) AS index_bytes
                    FROM pg_class c
                    JOIN pg_namespace n ON n.oid = c.relnamespace
                    WHERE n.nspname = 'policy_corpus' AND c.relkind = 'r'
                    ORDER BY total_bytes DESC
                    """, (rs, rowNum) -> {
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("name", rs.getString("name"));
                row.put("totalBytes", rs.getLong("total_bytes"));
                row.put("heapBytes", rs.getLong("heap_bytes"));
                row.put("indexBytes", rs.getLong("index_bytes"));
                return row;
            });
            pg.put("tables", tables);
        } catch (RuntimeException e) {
            pg.put("available", false);
            pg.put("tables", List.of());
        }
        result.put("postgres", pg);

        Map<String, Object> minio = new LinkedHashMap<>();
        long totalBytes = 0;
        int objectCount = 0;
        Map<String, long[]> groups = new LinkedHashMap<>();
        boolean available = true;
        try {
            for (ObjectStore.StoredObject item : corpusStore.list("")) {
                objectCount++;
                totalBytes += item.size();
                String key = item.key() == null ? "" : item.key();
                int slash = key.indexOf('/');
                String prefix = slash > 0 ? key.substring(0, slash) : "other";
                long[] agg = groups.computeIfAbsent(prefix, k -> new long[2]);
                agg[0]++;
                agg[1] += item.size();
            }
        } catch (IOException | RuntimeException e) {
            available = false;
        }
        List<Map<String, Object>> prefixes = new ArrayList<>();
        groups.entrySet().stream()
                .sorted((a, b) -> Long.compare(b.getValue()[1], a.getValue()[1]))
                .forEach(entry -> {
                    Map<String, Object> row = new LinkedHashMap<>();
                    row.put("prefix", entry.getKey());
                    row.put("count", entry.getValue()[0]);
                    row.put("bytes", entry.getValue()[1]);
                    prefixes.add(row);
                });
        minio.put("available", available);
        minio.put("objectCount", objectCount);
        minio.put("totalBytes", totalBytes);
        minio.put("prefixes", prefixes);
        result.put("minio", minio);
        result.put("collectedAt", java.time.OffsetDateTime.now().toString());
        return result;
    }

    // ── 入库快照（分页，避免全量查询与逐条 MinIO HEAD 导致页面卡死） ──────────────

    public Map<String, Object> snapshotSummary() {
        Map<String, Object> result = new LinkedHashMap<>();
        Map<String, Object> counts = new LinkedHashMap<>();
        counts.put("captures", count("SELECT count(*) FROM policy_corpus.t_source_capture"));
        counts.put("batches", count("SELECT count(DISTINCT source_id || '|' || batch_id) FROM policy_corpus.t_source_capture"));
        counts.put("sources", count("SELECT count(DISTINCT source_id) FROM policy_corpus.t_source_capture"));
        counts.put("attachments", count("SELECT count(*) FROM policy_corpus.t_policy_attachment"));
        Map<String, Long> status = new LinkedHashMap<>();
        try {
            jdbc.query("SELECT status, count(*) AS c FROM policy_corpus.t_source_capture GROUP BY status ORDER BY c DESC", rs -> {
                status.put(rs.getString("status"), rs.getLong("c"));
            });
        } catch (RuntimeException ignored) { }
        counts.put("byStatus", status);
        Map<String, Long> attachmentStatus = new LinkedHashMap<>();
        try {
            jdbc.query("SELECT status, count(*) AS c FROM policy_corpus.t_policy_attachment GROUP BY status ORDER BY c DESC", rs -> {
                attachmentStatus.put(rs.getString("status"), rs.getLong("c"));
            });
        } catch (RuntimeException ignored) { }
        counts.put("attachmentStatus", attachmentStatus);
        result.put("counts", counts);
        try {
            result.put("latestObservedAt", jdbc.queryForObject(
                    "SELECT max(observed_at)::text FROM policy_corpus.t_source_capture", String.class));
        } catch (RuntimeException e) { result.put("latestObservedAt", null); }
        return result;
    }

    public Map<String, Object> snapshots(String q, String status, int limit, int offset) {
        int safeLimit = Math.max(1, Math.min(limit, 100));
        int safeOffset = Math.max(0, offset);
        StringBuilder where = new StringBuilder(" WHERE 1=1");
        List<Object> args = new ArrayList<>();
        if (q != null && !q.isBlank()) {
            where.append(" AND (COALESCE(s.manifest_entry->>'title', v.title, '') ILIKE ? OR s.batch_id ILIKE ? OR s.url ILIKE ? OR s.source_id ILIKE ?)");
            String like = "%" + q.trim() + "%";
            args.add(like); args.add(like); args.add(like); args.add(like);
        }
        if (status != null && !status.isBlank()) {
            where.append(" AND s.status = ?");
            args.add(status.trim());
        }
        long total = 0;
        try {
            Long value = jdbc.queryForObject("SELECT count(*) FROM policy_corpus.t_source_capture s LEFT JOIN policy_corpus.t_policy_version v ON v.id=s.version_id" + where,
                    Long.class, args.toArray());
            total = value == null ? 0 : value;
        } catch (RuntimeException ignored) { }
        List<Map<String, Object>> items = new ArrayList<>();
        try {
            Object[] pageArgs = new Object[args.size() + 2];
            for (int i = 0; i < args.size(); i++) pageArgs[i] = args.get(i);
            pageArgs[args.size()] = safeLimit;
            pageArgs[args.size() + 1] = safeOffset;
            items = jdbc.query("""
                    SELECT s.id, s.source_id, s.batch_id, s.url, s.status, s.observed_at, s.dataset_root, s.error_message,
                           COALESCE(NULLIF(s.manifest_entry->>'title', ''), v.title, '') AS title,
                           s.version_id,
                           (SELECT count(*) FROM policy_corpus.t_policy_attachment a
                            JOIN policy_corpus.t_policy_version pv ON pv.id = a.parent_version_id
                            WHERE pv.origin_capture_id = s.id) AS attachment_count
                    FROM policy_corpus.t_source_capture s
                    LEFT JOIN policy_corpus.t_policy_version v ON v.id = s.version_id
                    """ + where + " ORDER BY s.observed_at DESC, s.id LIMIT ? OFFSET ?", (rs, n) -> {
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("id", rs.getObject("id", UUID.class).toString());
                row.put("sourceId", rs.getString("source_id"));
                row.put("batchId", rs.getString("batch_id"));
                row.put("title", rs.getString("title"));
                row.put("pageUrl", rs.getString("url"));
                row.put("status", rs.getString("status"));
                row.put("datasetRoot", rs.getString("dataset_root"));
                row.put("errorMessage", rs.getString("error_message"));
                UUID versionId = rs.getObject("version_id", UUID.class);
                row.put("versionId", versionId == null ? null : versionId.toString());
                row.put("attachmentCount", rs.getInt("attachment_count"));
                Timestamp observed = rs.getTimestamp("observed_at");
                row.put("observedAt", observed == null ? null : observed.toInstant().toString());
                return row;
            }, pageArgs);
        } catch (RuntimeException ignored) { }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("items", items);
        result.put("total", total);
        result.put("limit", safeLimit);
        result.put("offset", safeOffset);
        return result;
    }

    /** 单条采集快照详情：原件与附件可选查看/下载（只对单条做对象存在性检查）。 */
    public Map<String, Object> snapshotDetail(String idRaw) {
        UUID id;
        try { id = UUID.fromString(idRaw); }
        catch (RuntimeException e) { throw new AuthFailure(400, "INVALID_CAPTURE_ID", "快照标识无效"); }
        List<Map<String, Object>> rows = jdbc.query("""
                SELECT s.id, s.source_id, s.batch_id, s.url, s.observed_at, s.dataset_root, s.manifest_entry::text AS manifest_entry,
                       s.status, s.error_message, COALESCE(NULLIF(s.manifest_entry->>'title', ''), v.title, '') AS title
                FROM policy_corpus.t_source_capture s
                LEFT JOIN policy_corpus.t_policy_version v ON v.id = s.version_id
                WHERE s.id = ?
                """, (rs, n) -> {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", rs.getObject("id", UUID.class).toString());
            row.put("sourceId", rs.getString("source_id"));
            row.put("batchId", rs.getString("batch_id"));
            row.put("title", rs.getString("title"));
            row.put("pageUrl", rs.getString("url"));
            row.put("status", rs.getString("status"));
            row.put("datasetRoot", rs.getString("dataset_root"));
            row.put("errorMessage", rs.getString("error_message"));
            Timestamp observed = rs.getTimestamp("observed_at");
            row.put("observedAt", observed == null ? null : observed.toInstant().toString());
            row.put("manifestEntry", rs.getString("manifest_entry"));
            return row;
        }, id);
        if (rows.isEmpty()) throw new AuthFailure(404, "NOT_FOUND", "采集快照不存在");
        Map<String, Object> row = rows.get(0);
        String manifestJson = (String) row.remove("manifestEntry");
        JsonNode entry = null;
        try { entry = manifestJson == null ? null : CorpusFiles.JSON.readTree(manifestJson); }
        catch (Exception ignored) { }
        String datasetRoot = (String) row.get("datasetRoot");
        Map<String, Map<String, Object>> realAttachments = new LinkedHashMap<>();
        try {
            jdbc.query("""
                    SELECT a.id, a.attachment_url, a.status, a.parser_recipe, a.mime_type, a.version_id, a.document_id,
                           a.error_message, a.raw_sha256, a.updated_at, a.metadata::text AS metadata
                    FROM policy_corpus.t_policy_attachment a
                    JOIN policy_corpus.t_policy_version pv ON pv.id = a.parent_version_id
                    WHERE pv.origin_capture_id = ?
                    """, rs -> {
                Map<String, Object> info = new LinkedHashMap<>();
                info.put("attachmentId", rs.getObject("id", UUID.class).toString());
                info.put("status", rs.getString("status"));
                info.put("parserRecipe", nonNull(rs.getString("parser_recipe")));
                info.put("mimeType", nonNull(rs.getString("mime_type")));
                info.put("errorMessage", nonNull(rs.getString("error_message")));
                Timestamp updated = rs.getTimestamp("updated_at");
                info.put("updatedAt", updated == null ? null : updated.toInstant().toString());
                info.put("metadata", rs.getString("metadata"));
                realAttachments.put(rs.getString("attachment_url"), info);
            }, id);
        } catch (RuntimeException ignored) { }
        if (entry != null) {
            Map<String, Object> origin = new LinkedHashMap<>();
            JsonNode rawPage = entry.path("raw_page");
            String rawPath = entry.path("raw_path").asText("");
            if (rawPath.isBlank() && rawPage.isObject()) rawPath = rawPage.path("raw_path").asText("");
            long rawBytes = entry.path("raw_bytes").asLong(0);
            if (rawBytes == 0 && rawPage.isObject()) rawBytes = rawPage.path("raw_bytes").asLong(0);
            String rawSha = entry.path("raw_sha256").asText("");
            if (rawSha.isBlank() && rawPage.isObject()) rawSha = rawPage.path("raw_sha256").asText("");
            boolean originAvailable = available(datasetRoot, rawPath);
            origin.put("key", rawPath);
            origin.put("contentType", entry.path("content_type").asText(""));
            origin.put("size", rawBytes);
            origin.put("sha256", rawSha);
            origin.put("available", originAvailable);
            origin.put("downloadUrl", originAvailable ? "/ai/admin/objects?key=" + encode(rawPath) : null);
            row.put("origin", origin);
            List<Map<String, Object>> attachments = new ArrayList<>();
            for (JsonNode link : entry.path("links")) {
                String linkPath = link.path("raw_path").asText("");
                String linkUrl = link.path("url").asText("");
                boolean linkAvailable = available(datasetRoot, linkPath);
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("url", linkUrl);
                item.put("contentType", link.path("content_type").asText(""));
                item.put("downloadStatus", link.path("download_status").asText(""));
                item.put("parseStatus", link.path("parse_status").asText(""));
                item.put("anchorText", link.path("anchor_text").asText(""));
                item.put("key", linkPath);
                item.put("size", link.path("raw_bytes").asLong(0));
                item.put("available", linkAvailable);
                item.put("downloadUrl", linkAvailable ? "/ai/admin/objects?key=" + encode(linkPath) : null);
                Map<String, Object> real = realAttachments.get(linkUrl);
                if (real != null) {
                    item.put("parseStatus", real.get("status"));
                    item.put("parseSource", "attachment");
                    item.put("attachmentId", real.get("attachmentId"));
                    item.put("parserRecipe", real.get("parserRecipe"));
                    item.put("mimeType", real.get("mimeType"));
                    item.put("errorMessage", real.get("errorMessage"));
                    item.put("updatedAt", real.get("updatedAt"));
                    String markdownKey = metadataString((String) real.get("metadata"), "markdownKey");
                    if (markdownKey != null && !markdownKey.isBlank() && available(datasetRoot, markdownKey)) {
                        item.put("markdownKey", markdownKey);
                        item.put("markdownUrl", "/ai/admin/objects?key=" + encode(markdownKey));
                    }
                }
                attachments.add(item);
            }
            row.put("attachments", attachments);
        } else {
            row.put("origin", null);
            row.put("attachments", List.of());
        }
        return row;
    }

    // ── 对象存储（缓存对象索引 + 分页查询） ───────────────────────────────────

    private record ObjectSnapshot(long atNanos, boolean available, List<ObjectStore.StoredObject> objects) { }
    private static final long OBJECT_CACHE_NANOS = 10_000_000_000L;
    private volatile ObjectSnapshot objectSnapshot;

    private synchronized ObjectSnapshot snapshotObjects() {
        long now = System.nanoTime();
        ObjectSnapshot current = objectSnapshot;
        if (current != null && now - current.atNanos() < OBJECT_CACHE_NANOS) return current;
        try {
            List<ObjectStore.StoredObject> list = new ArrayList<>(corpusStore.list(""));
            ObjectSnapshot fresh = new ObjectSnapshot(now, true, List.copyOf(list));
            objectSnapshot = fresh;
            return fresh;
        } catch (IOException | RuntimeException e) {
            ObjectSnapshot fresh = new ObjectSnapshot(now, false, List.of());
            objectSnapshot = fresh;
            return fresh;
        }
    }

    // ── 附件解析管理（独立附件解析服务的监控视图，支持按站点筛选） ─────────────

    /** 站点编码到语料 source_id 的映射：优先取抓取服务站点清单（含 sourceId），兼容已知站点。 */
    private String resolveSourceId(String siteCode) {
        if (siteCode == null || siteCode.isBlank() || "all".equals(siteCode)) return null;
        String code = siteCode.trim();
        if ("bjpolicy".equals(code)) return "beijing-gov-policy";
        try {
            JsonNode sites = collector.sites();
            if (sites != null && sites.isArray()) {
                for (JsonNode site : sites) {
                    if (code.equals(site.path("siteCode").asText())) {
                        String sourceId = site.path("sourceId").asText("");
                        if (!sourceId.isBlank()) return sourceId;
                    }
                }
            }
        } catch (RuntimeException ignored) { }
        return code.contains("-") ? code : "__unknown_site__";
    }

    public Map<String, Object> attachmentSummary(String siteCode) {
        String sourceId = resolveSourceId(siteCode);
        String join = """
                FROM policy_corpus.t_policy_attachment a
                JOIN policy_corpus.t_policy_version pv ON pv.id = a.parent_version_id
                JOIN policy_corpus.t_source_capture ps ON ps.id = pv.origin_capture_id
                """;
        String where = sourceId == null ? "" : " WHERE ps.source_id = ?";
        Object[] args = sourceId == null ? new Object[]{} : new Object[]{sourceId};
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("siteCode", siteCode == null || siteCode.isBlank() ? null : siteCode);
        result.put("sourceId", sourceId);
        Map<String, Object> counts = new LinkedHashMap<>();
        counts.put("total", count("SELECT count(*) " + join + where, args));
        long totalBytes = 0;
        try {
            Long bytes = jdbc.queryForObject("SELECT COALESCE(sum(a.size_bytes),0) " + join + where, Long.class, args);
            totalBytes = bytes == null ? 0L : bytes;
        } catch (RuntimeException ignored) { }
        counts.put("totalBytes", totalBytes);
        Map<String, Long> byStatus = new LinkedHashMap<>();
        try {
            jdbc.query("SELECT a.status, count(*) AS c " + join + where + " GROUP BY a.status ORDER BY c DESC", rs -> {
                byStatus.put(rs.getString("status"), rs.getLong("c"));
            }, args);
        } catch (RuntimeException ignored) { }
        counts.put("byStatus", byStatus);
        Map<String, Long> taskStatus = new LinkedHashMap<>();
        try {
            jdbc.query("""
                    SELECT status, count(*) AS c FROM policy_ingestion.t_policy_ingest_task
                    WHERE task_type = 'PARSE_ATTACHMENT' GROUP BY status ORDER BY c DESC
                    """, rs -> { taskStatus.put(rs.getString("status"), rs.getLong("c")); });
        } catch (RuntimeException ignored) { }
        counts.put("taskStatus", taskStatus);
        result.put("counts", counts);
        return result;
    }

    public Map<String, Object> attachments(String q, String status, String siteCode, int limit, int offset) {
        int safeLimit = Math.max(1, Math.min(limit, 100));
        int safeOffset = Math.max(0, offset);
        String sourceId = resolveSourceId(siteCode);
        StringBuilder where = new StringBuilder(" WHERE 1=1");
        List<Object> args = new ArrayList<>();
        if (sourceId != null) {
            where.append(" AND ps.source_id = ?");
            args.add(sourceId);
        }
        if (q != null && !q.isBlank()) {
            where.append(" AND (COALESCE(a.anchor_text, '') ILIKE ? OR COALESCE(a.attachment_url, '') ILIKE ? OR COALESCE(pv.title, '') ILIKE ? OR COALESCE(a.parser_recipe, '') ILIKE ?)");
            String like = "%" + q.trim() + "%";
            args.add(like); args.add(like); args.add(like); args.add(like);
        }
        if (status != null && !status.isBlank()) {
            where.append(" AND a.status = ?");
            args.add(status.trim());
        }
        String from = """
                FROM policy_corpus.t_policy_attachment a
                LEFT JOIN policy_corpus.t_policy_version pv ON pv.id = a.parent_version_id
                JOIN policy_corpus.t_source_capture ps ON ps.id = pv.origin_capture_id
                """;
        long total = 0;
        try {
            Long value = jdbc.queryForObject("SELECT count(*) " + from + where, Long.class, args.toArray());
            total = value == null ? 0 : value;
        } catch (RuntimeException ignored) { }
        List<Map<String, Object>> items = new ArrayList<>();
        try {
            Object[] pageArgs = new Object[args.size() + 2];
            for (int i = 0; i < args.size(); i++) pageArgs[i] = args.get(i);
            pageArgs[args.size()] = safeLimit;
            pageArgs[args.size() + 1] = safeOffset;
            items = jdbc.query("""
                    SELECT a.id, a.attachment_url, a.anchor_text, a.content_type, a.mime_type, a.size_bytes,
                           a.status, a.parser_recipe, a.error_message, a.raw_path, a.raw_sha256,
                           a.observed_at, a.updated_at, a.document_id, a.version_id,
                           COALESCE(pv.title, '') AS parent_title, ps.source_id, ps.batch_id
                    """ + from + where + " ORDER BY a.updated_at DESC NULLS LAST, a.id LIMIT ? OFFSET ?", (rs, n) -> {
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("id", rs.getObject("id", UUID.class).toString());
                row.put("parentTitle", rs.getString("parent_title"));
                row.put("anchorText", rs.getString("anchor_text"));
                row.put("url", rs.getString("attachment_url"));
                row.put("contentType", rs.getString("content_type"));
                row.put("mimeType", rs.getString("mime_type"));
                row.put("sizeBytes", rs.getLong("size_bytes"));
                row.put("status", rs.getString("status"));
                row.put("parserRecipe", rs.getString("parser_recipe"));
                row.put("errorMessage", rs.getString("error_message"));
                String rawPath = rs.getString("raw_path");
                row.put("rawPath", rawPath);
                row.put("downloadUrl", rawPath == null || rawPath.isBlank() ? null : "/ai/admin/objects?key=" + encode(rawPath));
                row.put("rawSha256", rs.getString("raw_sha256") == null ? null : rs.getString("raw_sha256").trim());
                UUID docId = rs.getObject("document_id", UUID.class);
                row.put("documentId", docId == null ? null : docId.toString());
                UUID verId = rs.getObject("version_id", UUID.class);
                row.put("versionId", verId == null ? null : verId.toString());
                row.put("sourceId", rs.getString("source_id"));
                row.put("batchId", rs.getString("batch_id"));
                Timestamp updated = rs.getTimestamp("updated_at");
                row.put("updatedAt", updated == null ? null : updated.toInstant().toString());
                Timestamp observed = rs.getTimestamp("observed_at");
                row.put("observedAt", observed == null ? null : observed.toInstant().toString());
                return row;
            }, pageArgs);
        } catch (RuntimeException ignored) { }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("items", items);
        result.put("total", total);
        result.put("limit", safeLimit);
        result.put("offset", safeOffset);
        result.put("siteCode", siteCode == null || siteCode.isBlank() ? null : siteCode);
        result.put("sourceId", sourceId);
        return result;
    }

    /** 允许清理的遗留前缀白名单（原始 raw/** 与可再生产物 parsed/** 不在其中）。 */
    private static final List<String> LEGACY_PREFIXES = List.of("normalized", "capture", "batches", "updates");

    /**
     * 清理旧链路遗留对象（normalized/capture/batches/updates）。默认 dry-run，仅 body.dryRun=false 时真正删除。
     * 不影响 raw 原件、parsed 派生 Markdown 与数据库中的 version/chunk/向量。
     */
    public Map<String, Object> cleanupLegacyStorage(boolean dryRun) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("dryRun", dryRun);
        result.put("allowedPrefixes", LEGACY_PREFIXES);
        List<Map<String, Object>> byPrefix = new ArrayList<>();
        long matchedObjects = 0;
        long matchedBytes = 0;
        long deletedObjects = 0;
        long deletedBytes = 0;
        List<String> failedKeys = new ArrayList<>();
        for (String prefix : LEGACY_PREFIXES) {
            int count = 0;
            long bytes = 0;
            int deleted = 0;
            try {
                List<ObjectStore.StoredObject> objects = corpusStore.list(prefix + "/");
                for (ObjectStore.StoredObject item : objects) {
                    if (item.key() == null || !item.key().startsWith(prefix + "/")) continue;
                    count++;
                    bytes += item.size();
                    if (!dryRun) {
                        try {
                            corpusStore.delete(item.key());
                            deleted++;
                            deletedObjects++;
                            deletedBytes += item.size();
                        } catch (IOException | RuntimeException e) {
                            if (failedKeys.size() < 20) failedKeys.add(item.key());
                        }
                    }
                }
            } catch (IOException | RuntimeException e) {
                /* 前缀不存在或 MinIO 异常时跳过该前缀 */
            }
            matchedObjects += count;
            matchedBytes += bytes;
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("prefix", prefix);
            row.put("matchedObjects", count);
            row.put("matchedBytes", bytes);
            row.put("deletedObjects", deleted);
            byPrefix.add(row);
        }
        result.put("byPrefix", byPrefix);
        result.put("matchedObjects", matchedObjects);
        result.put("matchedBytes", matchedBytes);
        result.put("deletedObjects", deletedObjects);
        result.put("deletedBytes", deletedBytes);
        result.put("failedKeys", failedKeys);
        if (!dryRun) objectSnapshot = null;
        return result;
    }

    public Map<String, Object> storageSummary() {
        ObjectSnapshot snapshot = snapshotObjects();
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("endpoint", endpoint);
        result.put("consoleUrl", consoleUrl);
        result.put("bucket", bucket);
        result.put("corpusPrefix", corpusPrefix);
        result.put("objectPrefix", "minio://" + bucket + "/" + corpusPrefix);
        result.put("available", snapshot.available());
        result.put("error", snapshot.available() ? null : "MinIO 不可用或桶不存在");
        result.put("objectCount", snapshot.objects().size());
        long total = 0;
        Map<String, long[]> groups = new LinkedHashMap<>();
        for (ObjectStore.StoredObject item : snapshot.objects()) {
            total += item.size();
            String key = item.key() == null ? "" : item.key();
            int slash = key.indexOf('/');
            String prefix = slash > 0 ? key.substring(0, slash) : "other";
            long[] agg = groups.computeIfAbsent(prefix, k -> new long[2]);
            agg[0]++;
            agg[1] += item.size();
        }
        result.put("totalBytes", total);
        List<Map<String, Object>> prefixes = new ArrayList<>();
        groups.entrySet().stream().sorted((a, b) -> Long.compare(b.getValue()[1], a.getValue()[1])).forEach(entry -> {
            Map<String, Object> p = new LinkedHashMap<>();
            p.put("prefix", entry.getKey());
            p.put("count", entry.getValue()[0]);
            p.put("bytes", entry.getValue()[1]);
            prefixes.add(p);
        });
        result.put("prefixes", prefixes);
        return result;
    }

    public Map<String, Object> storageObjects(String prefix, String q, int limit, int offset) {
        int safeLimit = Math.max(1, Math.min(limit, 100));
        int safeOffset = Math.max(0, offset);
        ObjectSnapshot snapshot = snapshotObjects();
        String prefixFilter = prefix == null || prefix.isBlank() || "all".equals(prefix) ? "" : prefix.trim();
        String keyword = q == null ? "" : q.trim().toLowerCase(Locale.ROOT);
        List<Map<String, Object>> filtered = new ArrayList<>();
        for (ObjectStore.StoredObject item : snapshot.objects()) {
            String key = item.key() == null ? "" : item.key();
            if (!prefixFilter.isEmpty()) {
                boolean match = prefixFilter.endsWith("/") ? key.startsWith(prefixFilter) : key.startsWith(prefixFilter + "/");
                if (!match) continue;
            }
            if (!keyword.isEmpty() && !key.toLowerCase(Locale.ROOT).contains(keyword)) continue;
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("key", key);
            row.put("size", item.size());
            row.put("downloadUrl", "/ai/admin/objects?key=" + encode(key));
            filtered.add(row);
        }
        filtered.sort((a, b) -> String.valueOf(a.get("key")).compareTo(String.valueOf(b.get("key"))));
        int from = Math.min(safeOffset, filtered.size());
        int to = Math.min(from + safeLimit, filtered.size());
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("items", filtered.subList(from, to));
        result.put("total", filtered.size());
        result.put("limit", safeLimit);
        result.put("offset", safeOffset);
        result.put("available", snapshot.available());
        return result;
    }

    private Map<String, Object> storageInfo() {
        Map<String, Object> info = new LinkedHashMap<>();
        info.put("endpoint", endpoint);
        info.put("consoleUrl", consoleUrl);
        info.put("bucket", bucket);
        info.put("corpusPrefix", corpusPrefix);
        info.put("objectPrefix", "minio://" + bucket + "/" + corpusPrefix);
        List<Map<String, Object>> objects = new ArrayList<>();
        long totalBytes = 0;
        boolean available = true;
        String error = null;
        try {
            for (ObjectStore.StoredObject item : corpusStore.list("")) {
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("key", item.key());
                row.put("size", item.size());
                row.put("downloadUrl", "/ai/admin/objects?key=" + encode(item.key()));
                objects.add(row);
                totalBytes += item.size();
            }
        } catch (IOException | RuntimeException e) {
            available = false;
            error = "MinIO 不可用或桶不存在";
        }
        info.put("available", available);
        info.put("error", error);
        info.put("objectCount", objects.size());
        info.put("totalBytes", totalBytes);
        info.put("objects", objects);
        return info;
    }

    public List<Map<String, Object>> documents() {
        try {
            return jdbc.query("""
                    SELECT v.id AS version_id, v.title, d.source_id, COALESCE(s.manifest_entry->>'final_url', s.url) AS url,
                           s.status, s.batch_id, s.dataset_root,
                           COALESCE(s.manifest_entry->>'published_at_raw', s.manifest_entry->>'publish_time', '') AS published_at,
                           (SELECT count(*) FROM policy_corpus.t_policy_chunk c WHERE c.version_id=v.id) AS chunks
                    FROM policy_corpus.t_document_index i
                    JOIN policy_corpus.t_policy_version v ON v.id=i.version_id
                    JOIN policy_corpus.t_policy_document d ON d.id=v.document_id
                    JOIN policy_corpus.t_source_capture s ON s.id=i.capture_id
                    ORDER BY d.source_id, v.title
                    """, (rs, rowNum) -> {
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("versionId", rs.getObject("version_id", UUID.class).toString());
                row.put("title", rs.getString("title"));
                row.put("sourceId", rs.getString("source_id"));
                row.put("url", rs.getString("url"));
                row.put("status", rs.getString("status"));
                row.put("publishedAt", rs.getString("published_at"));
                row.put("chunks", rs.getInt("chunks"));
                row.put("batchId", rs.getString("batch_id"));
                row.put("datasetRoot", rs.getString("dataset_root"));
                return row;
            });
        } catch (RuntimeException e) {
            return List.of();
        }
    }

    private List<Map<String, Object>> captures() {
        List<Map<String, Object>> result = new ArrayList<>();
        Map<String, Map<String, Object>> realAttachments = new LinkedHashMap<>();
        try {
            jdbc.query("""
                    SELECT a.id, v.origin_capture_id, a.attachment_url, a.status, a.parser_recipe, a.mime_type,
                           a.version_id, a.document_id, a.error_message, a.metadata::text AS metadata,
                           a.updated_at, a.raw_sha256
                    FROM policy_corpus.t_policy_attachment a
                    JOIN policy_corpus.t_policy_version v ON v.id = a.parent_version_id
                    ORDER BY a.updated_at DESC
                    """, rs -> {
                Map<String, Object> info = new LinkedHashMap<>();
                info.put("attachmentId", rs.getObject("id", UUID.class).toString());
                info.put("status", rs.getString("status"));
                info.put("parserRecipe", nonNull(rs.getString("parser_recipe")));
                info.put("mimeType", nonNull(rs.getString("mime_type")));
                UUID versionId = rs.getObject("version_id", UUID.class);
                info.put("versionId", versionId == null ? null : versionId.toString());
                UUID documentId = rs.getObject("document_id", UUID.class);
                info.put("documentId", documentId == null ? null : documentId.toString());
                info.put("errorMessage", nonNull(rs.getString("error_message")));
                info.put("rawSha256", rs.getString("raw_sha256"));
                Timestamp updated = rs.getTimestamp("updated_at");
                info.put("updatedAt", updated == null ? null : updated.toInstant().toString());
                String metadata = rs.getString("metadata");
                info.put("metadata", metadata);
                realAttachments.putIfAbsent(rs.getObject("origin_capture_id", UUID.class) + "|"
                        + rs.getString("attachment_url"), info);
            });
        } catch (RuntimeException ignored) {
            // 旧库未迁移 V002 时保持只展示清单状态。
        }
        try {
            jdbc.query("""
                    SELECT id, source_id, batch_id, url, observed_at, dataset_root, manifest_entry, status, error_message
                    FROM policy_corpus.t_source_capture ORDER BY observed_at DESC
                    """, rs -> {
                Map<String, Object> row = new LinkedHashMap<>();
                String datasetRoot = rs.getString("dataset_root");
                UUID captureId = rs.getObject("id", UUID.class);
                String datasetRootForLinks = datasetRoot;
                row.put("sourceId", rs.getString("source_id"));
                row.put("batchId", rs.getString("batch_id"));
                row.put("pageUrl", rs.getString("url"));
                row.put("status", rs.getString("status"));
                row.put("datasetRoot", datasetRoot);
                row.put("errorMessage", rs.getString("error_message"));
                java.sql.Timestamp observed = rs.getTimestamp("observed_at");
                row.put("observedAt", observed == null ? null : observed.toInstant().toString());
                JsonNode entry = null;
                try { entry = CorpusFiles.JSON.readTree(rs.getString("manifest_entry")); }
                catch (Exception ignored) { }
                String title = entry == null ? "" : entry.path("title_raw").asText("");
                if (title.isBlank() && entry != null) title = entry.path("title").asText("");
                row.put("title", title);
                if (entry != null) {
                    Map<String, Object> origin = new LinkedHashMap<>();
                    JsonNode rawPage = entry.path("raw_page");
                    String rawPath = entry.path("raw_path").asText("");
                    if (rawPath.isBlank() && rawPage.isObject()) rawPath = rawPage.path("raw_path").asText("");
                    long rawBytes = entry.path("raw_bytes").asLong(0);
                    if (rawBytes == 0 && rawPage.isObject()) rawBytes = rawPage.path("raw_bytes").asLong(0);
                    String rawSha = entry.path("raw_sha256").asText("");
                    if (rawSha.isBlank() && rawPage.isObject()) rawSha = rawPage.path("raw_sha256").asText("");
                    boolean originAvailable = available(datasetRoot, rawPath);
                    origin.put("key", rawPath);
                    origin.put("contentType", entry.path("content_type").asText(""));
                    origin.put("size", rawBytes);
                    origin.put("sha256", rawSha);
                    origin.put("available", originAvailable);
                    origin.put("downloadUrl", originAvailable ? "/ai/admin/objects?key=" + encode(rawPath) : null);
                    row.put("origin", origin);
                    List<Map<String, Object>> attachments = new ArrayList<>();
                    for (JsonNode link : entry.path("links")) {
                        String linkPath = link.path("raw_path").asText("");
                        String linkUrl = link.path("url").asText("");
                        boolean linkAvailable = available(datasetRoot, linkPath);
                        Map<String, Object> item = new LinkedHashMap<>();
                        item.put("url", linkUrl);
                        item.put("contentType", link.path("content_type").asText(""));
                        item.put("downloadStatus", link.path("download_status").asText(""));
                        item.put("parseStatus", link.path("parse_status").asText(""));
                        item.put("parseSource", "manifest");
                        item.put("anchorText", link.path("anchor_text").asText(""));
                        item.put("key", linkPath);
                        item.put("size", link.path("raw_bytes").asLong(0));
                        item.put("available", linkAvailable);
                        item.put("downloadUrl", linkAvailable ? "/ai/admin/objects?key=" + encode(linkPath) : null);
                        if (!linkAvailable && !linkPath.isBlank()) item.put("missingReason", "本地路径未迁移或文件缺失");
                        Map<String, Object> real = captureId == null ? null : realAttachments.get(captureId + "|" + linkUrl);
                        if (real != null) {
                            item.put("parseStatus", real.get("status"));
                            item.put("parseSource", "attachment");
                            item.put("attachmentId", real.get("attachmentId"));
                            item.put("parserRecipe", real.get("parserRecipe"));
                            item.put("mimeType", real.get("mimeType"));
                            item.put("versionId", real.get("versionId"));
                            item.put("documentId", real.get("documentId"));
                            item.put("errorMessage", real.get("errorMessage"));
                            item.put("updatedAt", real.get("updatedAt"));
                            String metadataJson = (String) real.get("metadata");
                            String markdownKey = metadataString(metadataJson, "markdownKey");
                            if (markdownKey != null && !markdownKey.isBlank() && available(datasetRootForLinks, markdownKey)) {
                                item.put("markdownKey", markdownKey);
                                item.put("markdownUrl", "/ai/admin/objects?key=" + encode(markdownKey));
                            }
                        }
                        attachments.add(item);
                    }
                    row.put("attachments", attachments);
                } else {
                    row.put("origin", null);
                    row.put("attachments", List.of());
                }
                result.add(row);
            });
        } catch (RuntimeException e) {
            return List.of();
        }
        return result;
    }

    private static String nonNull(String value) {
        return value == null ? "" : value;
    }

    private static String metadataString(String metadataJson, String field) {
        if (metadataJson == null || metadataJson.isBlank()) return null;
        try {
            JsonNode node = CorpusFiles.JSON.readTree(metadataJson).path(field);
            return node.isTextual() ? node.asText() : null;
        } catch (Exception e) {
            return null;
        }
    }

    private boolean available(String datasetRoot, String key) {
        if (datasetRoot == null || !datasetRoot.startsWith("minio://") || key == null || key.isBlank()) return false;
        try { return corpusStore.exists(key); } catch (IOException | RuntimeException e) { return false; }
    }

    public ObjectRead readObject(String key, boolean download) {
        String safeKey;
        try { safeKey = CorpusFiles.normalizeKey(key); }
        catch (IllegalArgumentException e) { throw new AuthFailure(400, "INVALID_REQUEST", "对象键无效"); }
        byte[] bytes;
        try { bytes = corpusStore.get(safeKey); }
        catch (IOException | RuntimeException e) { throw new AuthFailure(404, "OBJECT_NOT_FOUND", "对象不存在或无法读取"); }
        ObjectMeta meta = findMeta(safeKey);
        String contentType = meta.contentType();
        String filename = meta.filename();
        boolean html = safeKey.toLowerCase(Locale.ROOT).endsWith(".html");
        String responseType = html ? "text/plain; charset=utf-8" : contentType;
        boolean inline = !download && (responseType.startsWith("image/") || html);
        return new ObjectRead(bytes, responseType, filename, inline);
    }

    public static String sanitizeDownloadName(String requested, String fallback) {
        if (requested == null || requested.isBlank()) return fallback;
        String name = requested.trim().replaceAll("[\\\\/\\r\\n\\t\\u0000-\\u001f\"]", "_");
        if (name.isBlank() || ".".equals(name) || "..".equals(name)) return fallback;
        if (name.length() > 120) {
            int dot = name.lastIndexOf('.');
            String ext = dot > 0 && name.length() - dot <= 10 ? name.substring(dot) : "";
            name = name.substring(0, 120 - ext.length()) + ext;
        }
        return name;
    }

    record ObjectMeta(String contentType, String filename) { }

    private ObjectMeta findMeta(String key) {
        try {
            List<ObjectMeta> found = jdbc.query("""
                    SELECT manifest_entry, url FROM policy_corpus.t_source_capture ORDER BY observed_at DESC
                    """, (rs, rowNum) -> {
                String pageUrl = rs.getString("url");
                JsonNode entry;
                try { entry = CorpusFiles.JSON.readTree(rs.getString("manifest_entry")); }
                catch (Exception ignored) { return null; }
                String rawPath = entry.path("raw_path").asText("");
                if (rawPath.isBlank()) rawPath = entry.path("raw_page").path("raw_path").asText("");
                if (key.equals(rawPath)) {
                    return new ObjectMeta(entry.path("content_type").asText("application/octet-stream"),
                            filenameFromUrl(entry.path("final_url").asText(pageUrl), "document.html"));
                }
                for (JsonNode link : entry.path("links")) {
                    if (key.equals(link.path("raw_path").asText(""))) {
                        return new ObjectMeta(link.path("content_type").asText("application/octet-stream"),
                                filenameFromUrl(link.path("url").asText(""), "attachment"));
                    }
                }
                return null;
            });
            for (ObjectMeta meta : found) if (meta != null) return meta;
        } catch (Exception ignored) { }
        return fallbackMeta(key);
    }

    static ObjectMeta fallbackMeta(String key) {
        String lower = key == null ? "" : key.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".html")) return new ObjectMeta("text/plain; charset=utf-8", "document.html");
        if (lower.endsWith(".md") || lower.endsWith(".markdown")) return new ObjectMeta("text/markdown; charset=utf-8", "document.md");
        if (lower.endsWith(".png")) return new ObjectMeta("image/png", "image.png");
        if (lower.endsWith(".jpg") || lower.endsWith(".jpeg")) return new ObjectMeta("image/jpeg", "image.jpg");
        if (lower.endsWith(".pdf")) return new ObjectMeta("application/pdf", "document.pdf");
        if (lower.endsWith(".doc")) return new ObjectMeta("application/msword", "document.doc");
        if (lower.endsWith(".docx")) return new ObjectMeta("application/vnd.openxmlformats-officedocument.wordprocessingml.document", "document.docx");
        return new ObjectMeta("application/octet-stream", "object.bin");
    }

    private static String filenameFromUrl(String url, String fallback) {
        if (url == null || url.isBlank()) return fallback;
        try {
            String path = URI.create(url).getPath();
            String name = path == null || path.isBlank() ? fallback : path.substring(path.lastIndexOf('/') + 1);
            name = URLDecoder.decode(name, StandardCharsets.UTF_8);
            return name.isBlank() ? fallback : name.replaceAll("[\\\\/\\r\\n\"]", "_");
        } catch (RuntimeException e) { return fallback; }
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }
}

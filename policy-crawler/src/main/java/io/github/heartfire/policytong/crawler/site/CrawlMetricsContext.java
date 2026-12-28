package io.github.heartfire.policytong.crawler.site;

import io.github.heartfire.policytong.crawler.domain.CrawlModels;
import io.github.heartfire.policytong.crawler.storage.CrawlKeys;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 单次抓取运行的请求级指标与对账上下文（线程内绑定）。
 * 适配器在每次 HTTP 请求后调用 record；CrawlPipeline 在运行结束统一落库并写入 report。
 */
public final class CrawlMetricsContext {
    private static final ThreadLocal<RunContext> CURRENT = new ThreadLocal<>();

    private static final class RunContext {
        final Long runId;
        final String siteCode;
        final List<CrawlModels.RequestMetric> metrics = new ArrayList<>();
        Map<String, Object> reconciliation = Map.of();

        RunContext(Long runId, String siteCode) {
            this.runId = runId;
            this.siteCode = siteCode;
        }
    }

    private CrawlMetricsContext() { }

    public static void start(Long runId, String siteCode) {
        CURRENT.set(new RunContext(runId, siteCode));
    }

    public static void stop() {
        CURRENT.remove();
    }

    public static void record(String stage, String url, String strategy, Integer httpStatus, long latencyMs,
                              int retryIndex, String errorType, long bytes) {
        RunContext ctx = CURRENT.get();
        if (ctx == null) return;
        String safeUrl = url == null ? "" : url;
        ctx.metrics.add(new CrawlModels.RequestMetric(null, ctx.runId, ctx.siteCode,
                stage == null ? "GUIDE" : stage, hostOf(safeUrl), CrawlKeys.sha256(safeUrl.getBytes(StandardCharsets.UTF_8)),
                strategy == null ? "http-get" : strategy, httpStatus, Math.max(0, latencyMs), retryIndex,
                errorType == null || errorType.isBlank() ? null : errorType, Math.max(0, bytes), OffsetDateTime.now()));
    }

    public static void setReconciliation(Map<String, Object> summary) {
        RunContext ctx = CURRENT.get();
        if (ctx != null && summary != null) ctx.reconciliation = new LinkedHashMap<>(summary);
    }

    public static Map<String, Object> reconciliation() {
        RunContext ctx = CURRENT.get();
        return ctx == null || ctx.reconciliation == null ? Map.of() : ctx.reconciliation;
    }

    /** 返回当前累计的请求指标摘要（不清理上下文）。 */
    public static Map<String, Object> summary() {
        RunContext ctx = CURRENT.get();
        return ctx == null ? emptySummary() : summarize(ctx.metrics);
    }

    /** 取走并清空当前运行的请求指标，供落库。 */
    public static List<CrawlModels.RequestMetric> drain() {
        RunContext ctx = CURRENT.get();
        if (ctx == null) return List.of();
        List<CrawlModels.RequestMetric> copy = List.copyOf(ctx.metrics);
        ctx.metrics.clear();
        return copy;
    }

    private static Map<String, Object> summarize(List<CrawlModels.RequestMetric> metrics) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("requests", metrics.size());
        int retries = 0;
        long bytesTotal = 0;
        Map<String, Integer> errors = new LinkedHashMap<>();
        Map<String, Integer> statuses = new LinkedHashMap<>();
        List<Long> latencies = new ArrayList<>();
        Map<String, HostStat> hosts = new LinkedHashMap<>();
        for (var m : metrics) {
            if (m.retryIndex() > 0) retries++;
            bytesTotal += m.bytes();
            if (m.errorType() != null) errors.merge(m.errorType(), 1, Integer::sum);
            if (m.httpStatus() != null) statuses.merge(String.valueOf(m.httpStatus()), 1, Integer::sum);
            latencies.add(m.latencyMs());
            HostStat hs = hosts.computeIfAbsent(m.host() == null || m.host().isBlank() ? "unknown" : m.host(),
                    k -> new HostStat());
            hs.requests++;
            hs.latencySum += m.latencyMs();
            if (m.errorType() != null || (m.httpStatus() != null && m.httpStatus() >= 400)) hs.errors++;
        }
        result.put("retries", retries);
        result.put("bytesTotal", bytesTotal);
        result.put("errorBreakdown", errors);
        result.put("statusBreakdown", statuses);
        result.put("latencyMs", latencyStats(latencies));
        Map<String, Object> hostView = new LinkedHashMap<>();
        for (var e : hosts.entrySet()) {
            Map<String, Object> hv = new LinkedHashMap<>();
            hv.put("requests", e.getValue().requests);
            hv.put("errors", e.getValue().errors);
            hv.put("avgLatencyMs", e.getValue().requests == 0 ? 0 : e.getValue().latencySum / e.getValue().requests);
            hostView.put(e.getKey(), hv);
        }
        result.put("perHost", hostView);
        return result;
    }

    private static Map<String, Object> latencyStats(List<Long> values) {
        Map<String, Object> stats = new LinkedHashMap<>();
        if (values.isEmpty()) {
            stats.put("avg", 0); stats.put("p50", 0); stats.put("p95", 0); stats.put("max", 0);
            return stats;
        }
        List<Long> sorted = new ArrayList<>(values);
        sorted.sort(Long::compareTo);
        long sum = 0;
        for (long v : sorted) sum += v;
        stats.put("avg", sum / sorted.size());
        stats.put("p50", percentile(sorted, 50));
        stats.put("p95", percentile(sorted, 95));
        stats.put("max", sorted.get(sorted.size() - 1));
        return stats;
    }

    private static long percentile(List<Long> sorted, int p) {
        int index = (int) Math.ceil(p / 100.0 * sorted.size()) - 1;
        return sorted.get(Math.max(0, Math.min(index, sorted.size() - 1)));
    }

    private static Map<String, Object> emptySummary() {
        return summarize(List.of());
    }

    private static String hostOf(String url) {
        try {
            String host = URI.create(url).getHost();
            return host == null ? "" : host;
        } catch (Exception e) {
            return "";
        }
    }

    private static final class HostStat {
        int requests;
        int errors;
        long latencySum;
    }
}

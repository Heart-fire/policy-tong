package io.github.heartfire.policytong.crawler.service.query;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.heartfire.policytong.crawler.domain.CrawlModels;
import io.github.heartfire.policytong.crawler.manifest.CaptureManifestRepository;
import io.github.heartfire.policytong.crawler.service.CrawlRunService;
import io.github.heartfire.policytong.crawler.service.ScheduleConfigService;
import io.github.heartfire.policytong.crawler.site.SiteAdapterRegistry;
import io.github.heartfire.policytong.crawler.storage.CrawlObjectStore;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 读取采集任务、站点、错误、清单和产物。 */
@Service
public class CollectorQueryService {
    public record SiteInfo(String siteCode, String sourceId, String siteType, String name,
                           String homeUrl, String listUrl, boolean supported) { }

    private final CrawlRunService runs;
    private final CrawlObjectStore store;
    private final ObjectMapper mapper;
    private final ScheduleConfigService schedule;
    private final CaptureManifestRepository manifests;
    private final SiteAdapterRegistry adapters;
    private final JdbcTemplate jdbc;

    public CollectorQueryService(CrawlRunService runs, CrawlObjectStore store, ObjectMapper mapper,
                                 ScheduleConfigService schedule, CaptureManifestRepository manifests,
                                 SiteAdapterRegistry adapters, JdbcTemplate jdbc) {
        this.runs = runs;
        this.store = store;
        this.mapper = mapper;
        this.schedule = schedule;
        this.manifests = manifests;
        this.adapters = adapters;
        this.jdbc = jdbc;
    }

    /** 批次清单（数据库表 t_capture_manifest_entry）：供主应用解析任务读取。 */
    public Map<String, Object> manifest(Long runId) {
        var run = runs.findRun(runId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "抓取批次不存在"));
        SiteInfo site = requireSite(run.siteCode());
        var entries = manifests.entries(site.sourceId(), run.batchId());
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("runId", run.id());
        result.put("batchId", run.batchId());
        result.put("siteCode", run.siteCode());
        result.put("sourceId", site.sourceId());
        result.put("total", entries.size());
        result.put("entries", entries);
        return result;
    }

    /** 首页政策分类站点表：站点基本信息 + 政策总数。 */
    public List<Map<String, Object>> listSites() {
        List<Map<String, Object>> result = new ArrayList<>();
        for (SiteInfo site : allSites()) {
            result.add(siteView(site));
        }
        return result;
    }

    private List<SiteInfo> allSites() {
        try {
            return jdbc.query("""
                    SELECT site_code, source_id, site_type, name, home_url, list_url
                    FROM policy_crawl.crawl_site ORDER BY created_at, site_code
                    """, (rs, n) -> new SiteInfo(rs.getString("site_code"), rs.getString("source_id"),
                    rs.getString("site_type"), rs.getString("name"), rs.getString("home_url"),
                    rs.getString("list_url"), adapters.supports(rs.getString("site_code"))));
        } catch (RuntimeException e) {
            return List.of();
        }
    }

    public Map<String, Object> siteDetail(String siteCode) {
        return siteView(requireSite(siteCode));
    }

    private Map<String, Object> siteView(SiteInfo site) {
        var stats = runs.siteRunStats(site.siteCode());
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("siteCode", site.siteCode());
        view.put("sourceId", site.sourceId());
        view.put("siteType", site.siteType());
        view.put("name", site.name());
        view.put("homeUrl", site.homeUrl());
        view.put("supported", site.supported());
        view.put("policyCount", runs.countPolicies(site.siteCode()));
        view.put("batchCount", stats.total());
        view.put("attachmentCount", runs.countDownloadedFiles(site.siteCode()));
        view.put("lastCrawledAt", stats.lastCrawledAt());
        try {
            java.sql.Timestamp earliest = jdbc.queryForObject(
                    "SELECT min(created_at) FROM policy_crawl.crawl_run WHERE site_code=?", java.sql.Timestamp.class,
                    site.siteCode());
            view.put("createdAt", earliest == null ? null : earliest.toInstant().toString());
        } catch (RuntimeException e) { view.put("createdAt", null); }
        var latest = runs.listRuns(site.siteCode(), null, 1, 0);
        if (!latest.isEmpty()) {
            view.put("latestBatchId", latest.get(0).batchId());
            view.put("latestRunStatus", latest.get(0).status());
            view.put("latestRunAt", latest.get(0).createdAt());
        } else {
            view.put("latestBatchId", null);
            view.put("latestRunStatus", null);
            view.put("latestRunAt", null);
        }
        return view;
    }

    public Map<String, Object> siteBatches(String siteCode, int limit, int offset) {
        var site = siteView(requireSite(siteCode));
        site.put("attachmentCount", runs.countDownloadedFiles(siteCode));
        var items = runs.listRuns(siteCode, null, limit, offset).stream()
                .map(this::batchView).toList();
        return Map.of("site", site, "items", items, "total", site.get("batchCount"));
    }

    public Map<String, Object> batchDetail(String siteCode, Long id) {
        var site = requireSite(siteCode);
        var run = runs.findRun(id).filter(item -> siteCode.equals(item.siteCode()))
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "抓取批次不存在"));
        var view = batchView(run);
        view.put("siteName", site.name());
        view.put("errorMessage", run.errorMessage());
        attachCompare(view, run);
        view.put("stats", statsView(run));
        return view;
    }

    private Map<String, Object> batchView(CrawlModels.Run run) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("id", run.id());
        view.put("batchId", run.batchId());
        view.put("triggerType", run.triggerType());
        view.put("stage", run.stage());
        view.put("status", run.status());
        view.put("indexCount", run.indexCount());
        view.put("successCount", run.successCount());
        view.put("failedCount", run.failedCount());
        view.put("createdAt", run.createdAt());
        view.put("startedAt", run.startedAt());
        view.put("finishedAt", run.finishedAt());
        view.put("vectorStatus", run.vectorStatus());
        view.put("vectorError", run.vectorError());
        view.put("vectorTriggeredAt", run.vectorTriggeredAt());
        view.put("vectorResult", parseJson(run.vectorResult()));
        return view;
    }

    /** 站点页：基本信息 + 抓取报告列表 + 政策台账。 */
    public Map<String, Object> siteOverview(String siteCode, int policyLimit, int policyOffset) {
        SiteInfo site = requireSite(siteCode);
        int safeLimit = Math.max(1, Math.min(policyLimit, 200));
        int safeOffset = Math.max(0, policyOffset);

        Map<String, Object> basic = siteView(site);

        List<Map<String, Object>> reports = new ArrayList<>();
        for (var run : runs.listRuns(siteCode, null, 100, 0)) {
            reports.add(reportSummary(run));
        }

        List<Map<String, Object>> policyItems = new ArrayList<>();
        for (var policy : runs.listPolicies(siteCode, safeLimit, safeOffset)) {
            policyItems.add(policyView(policy));
        }
        Map<String, Object> policies = new LinkedHashMap<>();
        policies.put("items", policyItems);
        policies.put("total", runs.countPolicies(siteCode));
        policies.put("limit", safeLimit);
        policies.put("offset", safeOffset);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("site", basic);
        result.put("reports", reports);
        result.put("policies", policies);
        return result;
    }

    public List<Map<String, Object>> listRuns(String siteCode, String status, int limit, int offset) {
        List<Map<String, Object>> result = new ArrayList<>();
        for (var run : runs.listRuns(siteCode, status, limit, offset)) result.add(runView(run));
        return result;
    }

    public Map<String, Object> runDetail(Long id) {
        var run = runs.findRun(id).orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "抓取任务不存在"));
        Map<String, Object> view = runView(run);
        List<Map<String, Object>> roots = new ArrayList<>();
        for (var root : runs.listRoots(id)) roots.add(rootView(root));
        view.put("roots", roots);
        attachCompare(view, run);
        view.put("stats", statsView(run));
        return view;
    }

    public Map<String, Object> scheduleConfig() {
        return schedule.toView(schedule.current());
    }

    public Map<String, Object> guidesPage(String siteCode, Long runId, String changeType, String keyword,
                                          int limit, int offset) {
        int safeLimit = Math.max(1, Math.min(limit, 200));
        int safeOffset = Math.max(0, offset);
        List<Map<String, Object>> items = new ArrayList<>();
        String term = keyword == null ? null : keyword.strip();
        for (var guide : runs.listGuidesPage(siteCode, runId, changeType, term, safeLimit, safeOffset)) {
            items.add(guideSummary(guide));
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("items", items);
        result.put("total", runs.countGuides(siteCode, runId, changeType, term));
        result.put("limit", safeLimit);
        result.put("offset", safeOffset);
        return result;
    }

    public Map<String, Object> guideDetail(Long id) {
        var guide = runs.findGuide(id).orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "抓取内容不存在"));
        Map<String, Object> view = guideView(guide);
        List<Map<String, Object>> attachments = new ArrayList<>();
        for (var attachment : runs.listAttachments(id)) attachments.add(attachmentView(attachment));
        view.put("attachments", attachments);
        try {
            if (guide.markdownKey() != null && store.exists(guide.markdownKey())) {
                String markdown = new String(store.get(guide.markdownKey()), StandardCharsets.UTF_8);
                view.put("markdown", markdown.length() > 200_000 ? markdown.substring(0, 200_000) : markdown);
            }
        } catch (IOException e) {
            view.put("markdownError", "Markdown 读取失败");
        }
        return view;
    }

    public List<Map<String, Object>> listErrors(Long runId, String stage, int limit, int offset) {
        List<Map<String, Object>> result = new ArrayList<>();
        for (var error : runs.listErrors(runId, stage, limit, offset)) result.add(errorView(error));
        return result;
    }

    public byte[] object(String key) {
        String safeKey;
        try {
            safeKey = io.github.heartfire.policytong.crawler.storage.CrawlKeys.normalizeKey(key);
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "对象键无效");
        }
        if (!(safeKey.startsWith("raw/") || safeKey.startsWith("normalized/") || safeKey.startsWith("capture/"))) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "仅允许读取抓取产物对象");
        }
        try {
            return store.get(safeKey);
        } catch (IOException e) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "对象不存在");
        }
    }

    public SiteInfo requireSite(String siteCode) {
        return allSites().stream().filter(s -> s.siteCode().equals(siteCode)).findFirst()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "站点不存在：" + siteCode));
    }

    private void attachCompare(Map<String, Object> view, CrawlModels.Run run) {
        var previous = runs.findPreviousValidRun(run.siteCode(), run.id());
        view.put("compareRunId", previous.map(CrawlModels.Run::id).orElse(null));
        view.put("compareBatchId", previous.map(CrawlModels.Run::batchId).orElse(null));
    }

    /** 报告列表行：批次 + 对比批次 + 分组统计。 */
    private Map<String, Object> reportSummary(CrawlModels.Run run) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("id", run.id());
        view.put("siteCode", run.siteCode());
        view.put("batchId", run.batchId());
        view.put("triggerType", run.triggerType());
        view.put("stage", run.stage());
        view.put("status", run.status());
        view.put("startedAt", run.startedAt());
        view.put("finishedAt", run.finishedAt());
        view.put("vectorStatus", run.vectorStatus());
        view.put("vectorError", run.vectorError());
        view.put("vectorTriggeredAt", run.vectorTriggeredAt());
        view.put("vectorResult", parseJson(run.vectorResult()));
        attachCompare(view, run);
        view.put("stats", statsView(run));
        return view;
    }

    /** 按数据库当前状态汇总 root/index/guide/attachment 分组计数（历史批次也适用）。 */
    private Map<String, Object> statsView(CrawlModels.Run run) {
        Map<String, Long> indexCounts = new HashMap<>();
        for (var sc : runs.countIndexStatuses(run.id())) indexCounts.put(sc.status(), sc.count());
        long indexTotal = indexCounts.values().stream().mapToLong(Long::longValue).sum();
        if (indexTotal == 0) indexTotal = run.indexCount();
        long indexFailed = indexCounts.getOrDefault("FAILED", 0L);
        long indexIgnored = indexCounts.getOrDefault("IGNORED", 0L) + indexCounts.getOrDefault("SKIPPED", 0L);
        long indexProcessed = indexCounts.getOrDefault("GUIDE_DONE", 0L);

        long guideTotal = runs.countGuidesByRun(run.id());
        Map<String, Long> changeCounts = new HashMap<>();
        for (var cc : runs.countGuideChanges(run.id())) changeCounts.put(cc.changeType(), cc.count());
        var att = runs.attachmentStats(run.id());

        Map<String, Object> stats = new LinkedHashMap<>();
        stats.put("root", Map.of("total", runs.listRoots(run.id()).size()));

        Map<String, Object> index = new LinkedHashMap<>();
        index.put("total", indexTotal);
        index.put("failed", indexFailed);
        index.put("ignored", indexIgnored);
        index.put("processed", indexProcessed);
        stats.put("index", index);

        Map<String, Object> guide = new LinkedHashMap<>();
        guide.put("total", guideTotal);
        guide.put("success", indexProcessed);
        guide.put("failed", indexFailed);
        guide.put("new", changeCounts.getOrDefault("NEW", 0L));
        guide.put("changed", changeCounts.getOrDefault("CHANGED", 0L));
        guide.put("unchanged", changeCounts.getOrDefault("UNCHANGED", 0L));
        stats.put("guide", guide);

        Map<String, Object> attachment = new LinkedHashMap<>();
        attachment.put("total", att.total());
        attachment.put("distinct", att.distinctCount());
        attachment.put("success", att.success());
        attachment.put("failed", att.failed());
        stats.put("attachment", attachment);
        return stats;
    }

    private Map<String, Object> policyView(CrawlModels.Policy p) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("id", p.id());
        view.put("siteCode", p.siteCode());
        view.put("externalId", p.externalId());
        view.put("title", p.title());
        view.put("documentNo", p.documentNo());
        view.put("publishTime", p.publishTime());
        view.put("validityStatus", p.validityStatus());
        view.put("latestChangeType", p.latestChangeType());
        view.put("latestRunId", p.latestRunId());
        view.put("latestGuideId", p.latestGuideId());
        view.put("firstSeenAt", p.firstSeenAt());
        view.put("lastSeenAt", p.lastSeenAt());
        view.put("lastChangedAt", p.lastChangedAt());
        return view;
    }

    private Map<String, Object> runView(CrawlModels.Run run) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("id", run.id());
        view.put("siteCode", run.siteCode());
        view.put("batchId", run.batchId());
        view.put("triggerType", run.triggerType());
        view.put("stage", run.stage());
        view.put("status", run.status());
        view.put("targetLimit", run.targetLimit());
        view.put("rootCount", run.rootCount());
        view.put("indexCount", run.indexCount());
        view.put("guideCount", run.guideCount());
        view.put("successCount", run.successCount());
        view.put("failedCount", run.failedCount());
        view.put("skippedCount", run.skippedCount());
        view.put("attachmentCount", run.attachmentCount());
        view.put("stopRequested", run.stopRequested());
        view.put("startedAt", run.startedAt());
        view.put("finishedAt", run.finishedAt());
        view.put("heartbeatAt", run.heartbeatAt());
        view.put("errorCode", run.errorCode());
        view.put("errorMessage", run.errorMessage());
        view.put("createdBy", run.createdBy());
        view.put("createdAt", run.createdAt());
        view.put("updatedAt", run.updatedAt());
        view.put("vectorStatus", run.vectorStatus());
        view.put("vectorError", run.vectorError());
        view.put("vectorTriggeredAt", run.vectorTriggeredAt());
        view.put("vectorResult", parseJson(run.vectorResult()));
        view.put("report", parseJson(run.reportJson()));
        return view;
    }

    private Map<String, Object> rootView(CrawlModels.Root root) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("id", root.id());
        view.put("runId", root.runId());
        view.put("rootUrl", root.rootUrl());
        view.put("channelId", root.channelId());
        view.put("channelName", root.channelName());
        view.put("status", root.status());
        view.put("createdAt", root.createdAt());
        return view;
    }

    private Map<String, Object> guideSummary(CrawlModels.Guide g) {
        Map<String, Object> view = guideView(g);
        view.put("attachmentInfo", parseJson(g.attachmentInfoJson()));
        return view;
    }

    private Map<String, Object> guideView(CrawlModels.Guide g) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("id", g.id());
        view.put("runId", g.runId());
        view.put("siteCode", g.siteCode());
        view.put("sourceId", g.sourceId());
        view.put("externalId", g.externalId());
        view.put("itemId", g.itemId());
        view.put("url", g.url());
        view.put("finalUrl", g.finalUrl());
        view.put("title", g.title());
        view.put("documentNo", g.documentNo());
        view.put("issuingOrgans", parseJson(g.issuingOrgansJson()));
        view.put("subject", g.subject());
        view.put("writtenTime", g.writtenTime());
        view.put("publishTime", g.publishTime());
        view.put("implementationDate", g.implementationDate());
        view.put("abolitionDate", g.abolitionDate());
        view.put("validityRaw", g.validityRaw());
        view.put("validityStatus", g.validityStatus());
        view.put("region", g.region());
        view.put("categories", parseJson(g.categoriesJson()));
        view.put("source", g.source());
        view.put("documentSpecies", g.documentSpecies());
        view.put("parserRecipe", g.parserRecipe());
        view.put("contentMd5", g.contentMd5());
        view.put("rawPageKey", g.rawPageKey());
        view.put("rawPageSha256", g.rawPageSha256());
        view.put("normalizedHtmlKey", g.normalizedHtmlKey());
        view.put("normalizedHtmlSha256", g.normalizedHtmlSha256());
        view.put("markdownKey", g.markdownKey());
        view.put("markdownSha256", g.markdownSha256());
        view.put("attachmentInfo", parseJson(g.attachmentInfoJson()));
        view.put("status", g.status());
        view.put("errorMessage", g.errorMessage());
        view.put("changeType", g.changeType());
        view.put("changeDetail", parseJson(g.changeDetailJson()));
        view.put("createdAt", g.createdAt());
        view.put("updatedAt", g.updatedAt());
        return view;
    }

    private Map<String, Object> attachmentView(CrawlModels.Attachment a) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("id", a.id());
        view.put("runId", a.runId());
        view.put("guideId", a.guideId());
        view.put("attachmentId", a.attachmentId());
        view.put("placeholder", a.placeholder());
        view.put("anchorText", a.anchorText());
        view.put("originalUrl", a.originalUrl());
        view.put("finalUrl", a.finalUrl());
        view.put("relationHint", a.relationHint());
        view.put("rawKey", a.rawKey());
        view.put("rawSha256", a.rawSha256());
        view.put("sizeBytes", a.sizeBytes());
        view.put("contentType", a.contentType());
        view.put("downloadStatus", a.downloadStatus());
        view.put("retryCount", a.retryCount());
        view.put("errorMessage", a.errorMessage());
        view.put("downloadedAt", a.downloadedAt());
        return view;
    }

    private Map<String, Object> errorView(CrawlModels.Error e) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("id", e.id());
        view.put("runId", e.runId());
        view.put("siteCode", e.siteCode());
        view.put("stage", e.stage());
        view.put("itemMd5", e.itemMd5());
        view.put("itemUrl", e.itemUrl());
        view.put("errorCode", e.errorCode());
        view.put("errorType", e.errorType());
        view.put("message", e.message());
        view.put("detail", parseJson(e.detailJson()));
        view.put("createdAt", e.createdAt());
        return view;
    }

    private JsonNode parseJson(String json) {
        if (json == null || json.isBlank()) return mapper.nullNode();
        try {
            return mapper.readTree(json);
        } catch (Exception e) {
            return mapper.nullNode();
        }
    }
}

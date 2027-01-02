package io.github.heartfire.policytong.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.heartfire.policytong.policy.admin.AdminService;
import io.github.heartfire.policytong.policy.admin.CollectorAdminClient;
import io.github.heartfire.policytong.policy.auth.AuthFailure;
import io.github.heartfire.policytong.policy.ingestion.CorpusPipelineService;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.ModelAttribute;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

@RestController
@RequestMapping("/ai/admin")
public class AdminController {
    private final AdminService adminService;

    private final CollectorAdminClient collector;

    private final CorpusPipelineService pipelineService;

    public AdminController(AdminService adminService, CollectorAdminClient collector,
                           CorpusPipelineService pipelineService) {
        this.adminService = adminService;
        this.collector = collector;
        this.pipelineService = pipelineService;
    }

    @GetMapping("/overview")
    public Map<String, Object> overview() { return adminService.overview(); }

    @GetMapping("/dashboard")
    public Map<String, Object> dashboard(@RequestParam(defaultValue = "7") int days) {
        return adminService.dashboard(days);
    }

    @GetMapping("/capacity")
    public Map<String, Object> capacity() { return adminService.capacity(); }

    @GetMapping("/sources")
    public JsonNode sources() { return collector.sites(); }

    @PostMapping("/sources")
    public JsonNode createSource(@RequestBody JsonNode request) {
        return collector.createSite(request);
    }

    @PutMapping("/sources/{siteCode}")
    public JsonNode updateSource(@PathVariable("siteCode") String siteCode, @RequestBody JsonNode request) {
        return collector.updateSite(siteCode, request);
    }

    /** 站点语料管道汇总：下载/解析/向量计数 + 后台任务状态 + 抓取批次概况。 */
    @GetMapping("/sources/{siteCode}/pipeline")
    public Map<String, Object> sitePipeline(@PathVariable("siteCode") String siteCode) {
        JsonNode batches;
        try {
            batches = collector.batches(siteCode, 5, 0);
        } catch (RuntimeException e) {
            String fallbackSource = "bjpolicy".equals(siteCode) ? "beijing-gov-policy" : "";
            var result = pipelineService.sitePipeline(siteCode, fallbackSource);
            result.put("crawlerAvailable", false);
            result.put("crawling", false);
            result.put("crawlerMessage", "暂时无法读取抓取服务，请稍后重试");
            return result;
        }
        var site = batches.path("site");
        var items = batches.path("items");
        var result = pipelineService.sitePipeline(siteCode, site.path("sourceId").asText(""));
        result.put("crawlerAvailable", true);
        result.put("site", site);
        result.put("batches", items);
        var latest = items.get(0);
        result.put("latestBatch", latest);
        String status = latest == null ? "" : latest.path("status").asText();
        result.put("crawling", "RUNNING".equals(status) || "PENDING".equals(status));
        return result;
    }

    /** 开始解析（下载完成后手动触发）：解析批次清单，完成后自动链式向量导入。 */
    @PostMapping("/sources/{siteCode}/parse")
    public Map<String, Object> startParse(@PathVariable("siteCode") String siteCode,
                                          @RequestBody(required = false) Map<String, Object> body) {
        return pipelineService.startParse(siteCode, batchIdOf(body));
    }

    /** 单独开始向量导入：只处理已解析但未索引的文档/附件。 */
    @PostMapping("/sources/{siteCode}/vector-index")
    public Map<String, Object> startVectorIndex(@PathVariable("siteCode") String siteCode,
                                                @RequestBody(required = false) Map<String, Object> body) {
        return pipelineService.startVector(siteCode, batchIdOf(body));
    }

    @PostMapping("/pipeline/jobs/{id}/stop")
    public Map<String, Object> stopPipelineJob(@PathVariable("id") String id) {
        UUID jobId;
        try { jobId = UUID.fromString(id); }
        catch (RuntimeException e) { throw new AuthFailure(400, "INVALID_JOB_ID", "任务标识无效"); }
        return pipelineService.stopJob(jobId);
    }

    private static String batchIdOf(Map<String, Object> body) {
        if (body == null) return null;
        Object value = body.get("batchId");
        if (value == null) return null;
        String text = value.toString().trim();
        return text.isEmpty() ? null : text;
    }

    @GetMapping("/sources/{siteCode}/batches")
    public JsonNode sourceBatches(@PathVariable("siteCode") String siteCode,
                                  @RequestParam(defaultValue = "15") int limit,
                                  @RequestParam(defaultValue = "0") int offset) {
        var result = collector.batches(siteCode, limit, offset);
        var batchIds = new ArrayList<String>();
        for (JsonNode item : result.path("items")) {
            batchIds.add(item.path("batchId").asText());
        }
        var statuses = pipelineService.batchStatuses(siteCode, batchIds);
        for (JsonNode item : result.path("items")) {
            if (item instanceof ObjectNode row) {
                var status = statuses.getOrDefault(row.path("batchId").asText(), Map.of());
                row.put("parseStatus", status.get("PARSE"));
                row.put("vectorJobStatus", status.get("VECTOR"));
            }
        }
        return result;
    }

    @GetMapping("/sources/{siteCode}/batches/{id}")
    public JsonNode sourceBatch(@PathVariable("siteCode") String siteCode, @PathVariable("id") long id) {
        return collector.batch(siteCode, id);
    }

    @GetMapping("/sources/{siteCode}/batches/{id}/pipeline")
    public Map<String, Object> sourceBatchPipeline(@PathVariable("siteCode") String siteCode,
                                                   @PathVariable("id") long id) {
        JsonNode batch = collector.batch(siteCode, id);
        String batchId = batch.path("batchId").asText("");
        Map<String, Object> result = new LinkedHashMap<>(pipelineService.batchPipeline(siteCode, batchId));
        result.put("batch", batch);
        return result;
    }

    @PostMapping("/sources/{siteCode}/batches/{id}/parse")
    public Map<String, Object> startBatchParse(@PathVariable("siteCode") String siteCode,
                                                @PathVariable("id") long id) {
        return pipelineService.startBatchStage(siteCode, id, true);
    }

    @PostMapping("/sources/{siteCode}/batches/{id}/vector-index")
    public Map<String, Object> startBatchVector(@PathVariable("siteCode") String siteCode,
                                                 @PathVariable("id") long id) {
        return pipelineService.startBatchStage(siteCode, id, false);
    }

    @GetMapping("/sources/{siteCode}/overview")
    public JsonNode sourceOverview(@PathVariable("siteCode") String siteCode,
                                   @RequestParam(defaultValue = "20") int policyLimit,
                                   @RequestParam(defaultValue = "0") int policyOffset) {
        return collector.overview(siteCode, policyLimit, policyOffset);
    }

    @PostMapping("/runs")
    public JsonNode startRun(@RequestBody JsonNode request) {
        return collector.startRun(request);
    }

    @PostMapping("/runs/{id}/stop")
    public JsonNode stopRun(@PathVariable("id") long id) {
        return collector.stopRun(id);
    }

    @PostMapping("/runs/{id}/resume")
    public JsonNode resumeRun(@PathVariable("id") long id) {
        return collector.resumeRun(id);
    }

    @GetMapping("/guides")
    public JsonNode guides(@RequestParam("site") String siteCode,
                           @RequestParam(required = false) Long runId,
                           @RequestParam(required = false) String changeType,
                           @RequestParam(required = false) String keyword,
                           @RequestParam(defaultValue = "20") int limit,
                           @RequestParam(defaultValue = "0") int offset) {
        return collector.guides(siteCode, runId, changeType, keyword, limit, offset);
    }

    @GetMapping("/guides/{id}")
    public JsonNode guide(@PathVariable("id") long id) {
        return collector.guide(id);
    }

    @GetMapping("/errors")
    public JsonNode errors(@RequestParam("runId") long runId,
                           @RequestParam(defaultValue = "50") int limit,
                           @RequestParam(defaultValue = "0") int offset) {
        return collector.errors(runId, limit, offset);
    }

    @GetMapping("/schedule")
    public JsonNode schedule() {
        return collector.schedule();
    }

    @PutMapping("/schedule")
    public JsonNode updateSchedule(@RequestBody JsonNode request) {
        return collector.updateSchedule(request);
    }

    @PostMapping("/sources/{siteCode}/batches/{id}/vector-trigger")
    public JsonNode triggerVector(@PathVariable("siteCode") String siteCode, @PathVariable("id") long id) {
        return collector.triggerVector(siteCode, id);
    }

    @GetMapping("/attachments/summary")
    public Map<String, Object> attachmentSummary(@RequestParam(required = false) String site) {
        return adminService.attachmentSummary(site);
    }

    @GetMapping("/attachments")
    public Map<String, Object> attachments(@RequestParam(required = false) String q,
                                           @RequestParam(required = false) String status,
                                           @RequestParam(required = false) String site,
                                           @RequestParam(defaultValue = "15") int limit,
                                           @RequestParam(defaultValue = "0") int offset) {
        return adminService.attachments(q, status, site, limit, offset);
    }

    @GetMapping("/snapshots/summary")
    public Map<String, Object> snapshotSummary() { return adminService.snapshotSummary(); }

    @GetMapping("/snapshots")
    public Map<String, Object> snapshots(@RequestParam(required = false) String q,
                                         @RequestParam(required = false) String status,
                                         @RequestParam(defaultValue = "20") int limit,
                                         @RequestParam(defaultValue = "0") int offset) {
        return adminService.snapshots(q, status, limit, offset);
    }

    @GetMapping("/snapshots/{id}")
    public Map<String, Object> snapshotDetail(@PathVariable("id") String id) {
        return adminService.snapshotDetail(id);
    }

    @GetMapping("/storage/summary")
    public Map<String, Object> storageSummary() { return adminService.storageSummary(); }

    /** 清理旧链路遗留对象（normalized/capture/batches/updates）；默认 dry-run，body.dryRun=false 才真正删除。 */
    @PostMapping("/storage/cleanup-legacy")
    public Map<String, Object> cleanupLegacyStorage(@RequestBody(required = false) Map<String, Object> body) {
        boolean dryRun = true;
        if (body != null && Boolean.FALSE.equals(body.get("dryRun"))) dryRun = false;
        return adminService.cleanupLegacyStorage(dryRun);
    }

    @GetMapping("/storage/objects")
    public Map<String, Object> storageObjects(@RequestParam(required = false) String prefix,
                                              @RequestParam(required = false) String q,
                                              @RequestParam(defaultValue = "20") int limit,
                                              @RequestParam(defaultValue = "0") int offset) {
        return adminService.storageObjects(prefix, q, limit, offset);
    }

    @GetMapping("/documents")
    public Map<String, Object> documents() {
        return Map.of("documents", adminService.documents());
    }

    @GetMapping("/documents/{versionId}/chunks")
    public Map<String, Object> documentChunks(@PathVariable("versionId") String versionId) {
        return adminService.documentChunks(versionId);
    }

    @GetMapping("/users")
    public Map<String, Object> users() {
        return Map.of("users", adminService.users());
    }

    @GetMapping("/auth-events")
    public Map<String, Object> authEvents(@RequestParam(defaultValue = "100") int limit) {
        return Map.of("events", adminService.authEvents(limit));
    }

    @GetMapping("/runs")
    public Map<String, Object> runs() { return adminService.runs(); }

    @GetMapping("/policy-updates")
    public Map<String, Object> policyUpdates() { return adminService.policyUpdates(); }

    @GetMapping("/objects")
    public ResponseEntity<byte[]> object(@RequestParam String key,
                                         @RequestParam(defaultValue = "false") boolean download,
                                         @RequestParam(required = false) String name) {
        var read = adminService.readObject(key, download);
        String filename = AdminService.sanitizeDownloadName(name, read.filename());
        String encoded = URLEncoder.encode(filename, StandardCharsets.UTF_8).replace("+", "%20");
        String disposition = (read.inline() ? "inline" : "attachment") + "; filename=\"download\"; filename*=UTF-8''" + encoded;
        MediaType type;
        try { type = MediaType.parseMediaType(read.contentType()); }
        catch (RuntimeException e) { type = MediaType.APPLICATION_OCTET_STREAM; }
        return ResponseEntity.ok().contentType(type).cacheControl(CacheControl.noStore())
                .header(HttpHeaders.CONTENT_DISPOSITION, disposition)
                .header("X-Content-Type-Options", "nosniff")
                .body(read.bytes());
    }

    @ModelAttribute
    public void noCache(jakarta.servlet.http.HttpServletResponse response) {
        response.setHeader("Cache-Control", "no-store");
    }

    @ExceptionHandler(AuthFailure.class)
    ResponseEntity<?> failure(AuthFailure failure) {
        return ResponseEntity.status(failure.status()).cacheControl(CacheControl.noStore())
                .body(Map.of("code", failure.code(), "message", failure.getMessage()));
    }
}

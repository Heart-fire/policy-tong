package io.github.heartfire.policytong.crawler.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.heartfire.policytong.crawler.domain.CrawlModels;
import io.github.heartfire.policytong.crawler.manifest.CaptureManifestRepository;
import io.github.heartfire.policytong.crawler.manifest.CaptureManifestV2;
import io.github.heartfire.policytong.crawler.manifest.CrawlManifestWriter;
import io.github.heartfire.policytong.crawler.site.CrawlMetricsContext;
import io.github.heartfire.policytong.crawler.site.SiteAdapter;
import io.github.heartfire.policytong.crawler.site.SiteFetchException;
import io.github.heartfire.policytong.crawler.site.SiteAdapterRegistry;
import io.github.heartfire.policytong.crawler.storage.CrawlKeys;
import io.github.heartfire.policytong.crawler.storage.CrawlObjectStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * 抓取编排：ROOT → INDEX → GUIDE → FINALIZE。
 * 状态与计数落在 policy_crawl；单条 GUIDE 失败只记录错误不终止整批；支持 stop 标记与 resume。
 */
@Service
public class CrawlPipeline {
    private static final Logger log = LoggerFactory.getLogger(CrawlPipeline.class);

    public record CrawlResult(Long runId, String status, int total, int success, int failed, int attachments,
                              String manifestKey, String message) { }

    private final CrawlRunService service;
    private final SiteAdapterRegistry registry;
    private final CrawlManifestWriter manifestWriter;
    private final CrawlObjectStore store;
    private final ObjectMapper mapper;
    private final ChangeDetector changeDetector;
    private final CaptureManifestRepository manifestRepository;
    private final GuideCaptureService guideCapture;
    private final TransactionTemplate transactions;

    public CrawlPipeline(CrawlRunService service, SiteAdapterRegistry registry, CrawlManifestWriter manifestWriter,
                         CrawlObjectStore store, ObjectMapper mapper,
                         CaptureManifestRepository manifestRepository,
                         GuideCaptureService guideCapture, TransactionTemplate transactions) {
        this.service = service;
        this.registry = registry;
        this.manifestWriter = manifestWriter;
        this.store = store;
        this.mapper = mapper;
        this.changeDetector = new ChangeDetector(mapper);
        this.manifestRepository = manifestRepository;
        this.guideCapture = guideCapture;
        this.transactions = transactions;
    }

    public CrawlResult run(CrawlRunService.StartRunRequest request) throws IOException {
        registry.require(request.siteCode());
        CrawlModels.Run run = service.start(request);
        log.info("【抓取开始】runId={} site={} batch={} limit={} trigger={}", run.id(), run.siteCode(), run.batchId(),
                run.targetLimit(), run.triggerType());
        return execute(run);
    }

    /** 对已创建的 run 执行编排（Web API 异步触发使用）。 */
    public CrawlResult executeRun(Long runId) throws IOException {
        CrawlModels.Run run = service.findRun(runId).orElseThrow(() -> new IllegalArgumentException("任务不存在：" + runId));
        log.info("【抓取开始】runId={} site={} batch={} limit={} trigger={}", run.id(), run.siteCode(), run.batchId(),
                run.targetLimit(), run.triggerType());
        return execute(run);
    }

    public CrawlResult resume(Long runId) throws IOException {
        var existing = service.findRun(runId).orElseThrow(() -> new IllegalArgumentException("任务不存在：" + runId));
        if ("SUCCESS".equals(existing.status()) && existing.stage() != null && existing.stage().equals("DONE")) {
            return result(existing, existing.reportJson(), null);
        }
        service.resetForResume(runId);
        log.info("【抓取续跑】runId={} 原阶段={} 原状态={}", runId, existing.stage(), existing.status());
        return execute(service.findRun(runId).orElseThrow());
    }

    private CrawlResult execute(CrawlModels.Run initial) throws IOException {
        long startedAt = System.currentTimeMillis();
        CrawlModels.Run run = initial;
        SiteAdapter adapter = registry.require(run.siteCode());
        CrawlMetricsContext.start(run.id(), adapter.siteCode());
        try {
            // ROOT：登记站点列表入口
            service.updateStage(run.id(), "ROOT", "RUNNING", null, null);
            log.info("【ROOT】runId={} 站点={} 列表入口={}", run.id(), adapter.siteCode(), adapter.rootUrl());
            List<CrawlModels.Root> roots = service.listRoots(run.id());
            CrawlModels.Root root;
            if (roots.isEmpty()) {
                root = service.addRoot(run.id(), adapter.rootUrl(), adapter.siteCode(), adapter.siteName(),
                        "SUCCESS", "{}");
            } else {
                root = roots.get(0);
            }
            if (checkStopped(run.id(), startedAt)) {
                return result(service.findRun(run.id()).orElseThrow(), null, null);
            }

            // INDEX：翻页取最新 N 条，item_md5 去重
            service.updateStage(run.id(), "INDEX", "RUNNING", null, null);
            log.info("【INDEX】runId={} 开始翻页抓取最新 {} 条", run.id(), run.targetLimit());
            List<SiteAdapter.IndexItem> latest;
            try {
                latest = adapter.fetchIndex(run.targetLimit());
            } catch (Exception e) {
                log.error("【INDEX失败】runId={} 错误={}", run.id(), message(e));
                service.addError(run.id(), adapter.siteCode(), "INDEX", null, adapter.rootUrl(),
                        "INDEX_FAILED", SiteFetchException.errorType(e), message(e), "{}");
                String report = buildReport(startedAt, run, null, "INDEX_FAILED");
                service.finish(run.id(), "FAILED", report, "INDEX_FAILED", message(e));
                return result(service.findRun(run.id()).orElseThrow(), report, message(e));
            }
            for (var item : latest) {
                service.addIndex(run.id(), root.id(), item.externalId(), item.itemId(), item.itemMd5(),
                        item.title(), item.url(), null, item.category());
            }
            service.markIgnoredDuplicates(run.id());
            List<CrawlModels.Index> indexes = service.listIndexes(run.id());
            int ignoredCount = (int) indexes.stream().filter(i -> "IGNORED".equals(i.status())).count();
            service.updateCounts(run.id(), 1, indexes.size(), 0, 0, 0, ignoredCount, 0);
            log.info("【INDEX完成】runId={} 列表条目={} 忽略重复={}", run.id(), indexes.size(), ignoredCount);
            if (checkStopped(run.id(), startedAt)) {
                return result(service.findRun(run.id()).orElseThrow(), null, null);
            }

            // GUIDE：逐条抓详情 + 附件上传 + 落库；单条失败记录错误后继续
            service.updateStage(run.id(), "GUIDE", "RUNNING", null, null);
            int success = 0, failed = 0, skipped = 0, attachments = 0;
            int processed = 0;
            log.info("【GUIDE】runId={} 待处理条目={}", run.id(), indexes.size());
            for (CrawlModels.Index index : indexes) {
                if (!"PENDING".equals(index.status())) {
                    if ("IGNORED".equals(index.status()) || "SKIPPED".equals(index.status())) skipped++;
                    continue;
                }
                if (checkStopped(run.id(), startedAt)) {
                    return result(service.findRun(run.id()).orElseThrow(), null, null);
                }
                processed++;
                log.info("【GUIDE】[{}/{}] item={} url={}", processed, indexes.size(), index.externalId(), index.url());
                try {
                    var item = new SiteAdapter.IndexItem(index.title(), index.url(), index.externalId(),
                            index.itemId(), index.itemMd5(), index.category());
                    int storedAttachments = captureGuide(run, index, item, adapter);
                    attachments += storedAttachments;
                    success++;
                    log.info("【GUIDE完成】item={} title={} 附件={} 成功={} 失败={}", index.externalId(),
                            index.title(), storedAttachments, success, failed);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    service.markIndexStatus(index.id(), "FAILED", "INTERRUPTED");
                    service.addError(run.id(), adapter.siteCode(), "GUIDE", index.itemMd5(), index.url(),
                            "INTERRUPTED", "InterruptedException", "抓取被中断", "{}");
                    failed++;
                    updateProgress(run.id(), adapter.siteCode(), rootCount(indexes), success, failed, skipped, attachments);
                    return result(service.findRun(run.id()).orElseThrow(), null, "抓取被中断");
                } catch (Exception e) {
                    log.warn("【GUIDE失败】item={} url={} 错误={}", index.externalId(), index.url(), message(e));
                    service.markIndexStatus(index.id(), "FAILED", "GUIDE_FAILED");
                    service.addError(run.id(), adapter.siteCode(), "GUIDE", index.itemMd5(), index.url(),
                            "GUIDE_FAILED", SiteFetchException.errorType(e), message(e), "{}");
                    failed++;
                }
                updateProgress(run.id(), adapter.siteCode(), rootCount(indexes), success, failed, skipped, attachments);
                service.updateStage(run.id(), "GUIDE", "RUNNING", null, null);
            }
            if (checkStopped(run.id(), startedAt)) {
                return result(service.findRun(run.id()).orElseThrow(), null, null);
            }

            // FINALIZE：从 crawl_guide 重建 Manifest v2 + batch.json
            service.updateStage(run.id(), "FINALIZE", "RUNNING", null, null);
            log.info("【FINALIZE】runId={} 成功={} 失败={} 附件={} 开始写 Manifest", run.id(), success, failed, attachments);
            List<CrawlModels.Guide> guides = service.listGuidesByRun(run.id());
            List<CaptureManifestV2.Entry> entries = new ArrayList<>();
            for (CrawlModels.Guide guide : guides) {
                entries.add(toManifestEntry(guide, run.batchId()));
            }
            String manifestKey = manifestWriter.manifestKey(adapter.sourceId(), run.batchId());
            String status = failed > 0 ? (success > 0 ? "PARTIAL" : "FAILED") : "SUCCESS";
            CaptureManifestV2.ChangeSummary changeSummary = buildChangeSummary(guides, run, manifestKey, adapter);
            // 清单与变更信息写入数据库（t_capture_manifest / t_capture_manifest_entry），不再写 MinIO 清单文件。
            List<CaptureManifestRepository.EntryRow> manifestRows = new ArrayList<>();
            for (int i = 0; i < entries.size(); i++) {
                CaptureManifestV2.Entry entry = entries.get(i);
                CrawlModels.Guide guide = i < guides.size() ? guides.get(i) : null;
                String changeType = guide == null || guide.changeType() == null ? "UNCHANGED" : guide.changeType();
                List<String> fields = "UNCHANGED".equals(changeType) || guide == null
                        ? List.of() : changedFields(guide.changeDetailJson());
                manifestRows.add(new CaptureManifestRepository.EntryRow(entry.external_id(), entry.url(),
                        entry.title(), entry.document_no(), parseDate(entry.publish_time()), entry.content_md5(),
                        changeType, fields, mapper.writeValueAsString(entry)));
            }
            manifestRepository.replaceManifest(new CaptureManifestRepository.BatchRow(
                    adapter.sourceId(), run.batchId(), adapter.siteCode(), run.targetLimit(),
                    indexes.size(), success, failed, skipped, attachments,
                    changeSummary.new_count(), changeSummary.changed_count(), changeSummary.unchanged_count(),
                    status, OffsetDateTime.now().toString()), manifestRows);
            log.info("【清单入库】runId={} entries={} new={} changed={} unchanged={}", run.id(), manifestRows.size(),
                    changeSummary.new_count(), changeSummary.changed_count(), changeSummary.unchanged_count());
            String report = buildReport(startedAt, run, manifestKey, null);
            service.finish(run.id(), status, report, null, null);
            log.info("【抓取结束】runId={} status={} success={} failed={} 下载完成，等待手动开始解析", run.id(), status, success, failed);
            // 与解析/向量解耦：抓取完成后不再自动触发任何解析或向量导入，需在管理后台手动开始。
            return result(service.findRun(run.id()).orElseThrow(), report, null);
        } catch (IOException e) {
            log.error("【抓取异常】runId={} 阶段IO异常={}", run.id(), message(e));
            String report = buildReport(startedAt, run, null, "IO_ERROR");
            service.finish(run.id(), "FAILED", report, "IO_ERROR", message(e));
            return result(service.findRun(run.id()).orElseThrow(), report, message(e));
        } catch (RuntimeException e) {
            log.error("【抓取异常】runId={} 阶段运行异常={}", run.id(), message(e));
            String report = buildReport(startedAt, run, null, "PIPELINE_ERROR");
            service.finish(run.id(), "FAILED", report, "PIPELINE_ERROR", message(e));
            return result(service.findRun(run.id()).orElseThrow(), report, message(e));
        } finally {
            flushMetrics();
            CrawlMetricsContext.stop();
        }
    }

    private void flushMetrics() {
        try {
            var metrics = CrawlMetricsContext.drain();
            if (!metrics.isEmpty()) service.addRequestMetrics(metrics);
        } catch (Exception e) {
            log.warn("【请求指标落库失败】{}", message(e));
        }
    }

    private CaptureManifestV2.ChangeSummary buildChangeSummary(List<CrawlModels.Guide> guides, CrawlModels.Run run,
                                                               String manifestKey, SiteAdapter adapter) {
        int newCount = 0, changedCount = 0, unchangedCount = 0;
        List<CaptureManifestV2.ChangedItem> items = new ArrayList<>();
        for (CrawlModels.Guide guide : guides) {
            String type = guide.changeType() == null ? "UNCHANGED" : guide.changeType();
            switch (type) {
                case "NEW" -> newCount++;
                case "CHANGED" -> changedCount++;
                default -> unchangedCount++;
            }
            if (!"UNCHANGED".equals(type)) {
                items.add(new CaptureManifestV2.ChangedItem(guide.externalId(), guide.url(), guide.title(),
                        guide.documentNo(), dateText(guide.publishTime()), type, guide.contentMd5(),
                        changedFields(guide.changeDetailJson())));
            }
        }
        return new CaptureManifestV2.ChangeSummary(CaptureManifestV2.CHANGE_SCHEMA_VERSION,
                adapter.sourceId(), run.batchId(), adapter.siteCode(), manifestKey,
                OffsetDateTime.now().toString(), newCount, changedCount, unchangedCount, List.copyOf(items));
    }

    private List<String> changedFields(String detailJson) {
        if (detailJson == null || detailJson.isBlank()) return List.of();
        try {
            var node = mapper.readTree(detailJson).path("changedFields");
            if (!node.isArray()) return List.of();
            List<String> fields = new ArrayList<>();
            for (var field : node) if (field.isTextual() && !field.asText().isBlank()) fields.add(field.asText());
            return List.copyOf(fields);
        } catch (IOException e) {
            return List.of();
        }
    }

    private int captureGuide(CrawlModels.Run run, CrawlModels.Index index, SiteAdapter.IndexItem item,
                             SiteAdapter adapter) throws IOException, InterruptedException {
        var existing = service.findGuideByRunAndItemMd5(run.id(), index.itemMd5()).orElse(null);
        var captured = existing == null ? guideCapture.capture(adapter, item, run.batchId()) : null;
        try {
            return transactions.execute(status -> {
                try {
                    var guide = existing == null ? persistGuide(run, index, captured.entry(), adapter) : existing;
                    var links = readLinks(guide.attachmentInfoJson());
                    var errors = captured == null ? Map.<String, String>of() : captured.attachmentErrors();
                    persistAttachments(run, guide, links, errors, index);
                    classifyChange(run, guide);
                    service.markIndexStatus(index.id(), "GUIDE_DONE", null);
                    return links.size();
                } catch (IOException error) {
                    throw new UncheckedIOException(error);
                }
            });
        } catch (UncheckedIOException error) {
            throw error.getCause();
        }
    }

    private CrawlModels.Guide persistGuide(CrawlModels.Run run, CrawlModels.Index index,
                                           CaptureManifestV2.Entry entry, SiteAdapter adapter) throws IOException {
        OffsetDateTime now = OffsetDateTime.now();
        var guide = new CrawlModels.Guide(null, run.id(), adapter.siteCode(),
                adapter.sourceId(), index.itemId(), index.itemMd5(), index.externalId(),
                entry.url(), entry.final_url(), entry.title(), entry.document_no(),
                mapper.writeValueAsString(entry.issuing_organs() == null ? List.of() : entry.issuing_organs()),
                entry.category(), parseDate(entry.written_time()), parseDate(entry.publish_time()),
                parseDate(entry.implementation_date()), parseDate(entry.abolition_date()), entry.validity_raw(),
                entry.validity_status() == null ? "UNKNOWN" : entry.validity_status(), entry.region(),
                mapper.writeValueAsString(entry.category() == null ? List.of() : List.of(entry.category())),
                entry.source(), entry.document_species(), parserRecipe(entry), entry.content_md5(),
                entry.raw_page() == null ? null : entry.raw_page().raw_path(),
                entry.raw_page() == null ? null : entry.raw_page().raw_sha256(),
                entry.normalized_html() == null ? null : entry.normalized_html().path(),
                entry.normalized_html() == null ? null : entry.normalized_html().sha256(),
                entry.markdown() == null ? null : entry.markdown().path(),
                entry.markdown() == null ? null : entry.markdown().sha256(),
                mapper.writeValueAsString(entry.links() == null ? List.of() : entry.links()),
                "CAPTURED", null, null, "{}", now, now);
        return service.addGuide(guide);
    }

    private static String parserRecipe(CaptureManifestV2.Entry entry) {
        if (entry.extra() == null) return null;
        Object value = entry.extra().get("parserRecipe");
        return value == null || value.toString().isBlank() ? null : value.toString();
    }

    private String classifyChange(CrawlModels.Run run, CrawlModels.Guide guide) throws IOException {
        var fresh = service.findGuide(guide.id()).orElseThrow();
        if (fresh.changeType() != null) return fresh.changeType();
        List<CrawlModels.Attachment> atts = service.listAttachments(fresh.id());
        String snapshotJson = changeDetector.snapshotJson(fresh, atts);
        String fingerprint = CrawlKeys.sha256(snapshotJson.getBytes(StandardCharsets.UTF_8));
        String policyKey = fresh.externalId() == null || fresh.externalId().isBlank()
                ? fresh.url() : fresh.externalId();
        String changeType = service.classifyPolicyChange(fresh.id(), run.id(), fresh.siteCode(), policyKey,
                fresh.title(), fresh.documentNo(), fresh.publishTime(), fresh.validityStatus(), fresh.contentMd5(),
                fingerprint, snapshotJson);
        log.info("【变更判定】runId={} item={} changeType={}", run.id(), policyKey, changeType);
        return changeType;
    }

    private void persistAttachments(CrawlModels.Run run, CrawlModels.Guide guide, List<CaptureManifestV2.Link> links,
                                    Map<String, String> errors, CrawlModels.Index index) throws IOException {
        Map<String, CrawlModels.Attachment> savedById = new LinkedHashMap<>();
        for (var saved : service.listAttachments(guide.id())) {
            savedById.put(saved.attachmentId(), saved);
        }
        for (var link : links) {
            if (!"success".equals(link.download_status()) && !"failed".equals(link.download_status())) continue;
            var saved = savedById.get(link.attachment_id());
            if (saved != null && !"PENDING".equals(saved.downloadStatus())) continue;
            if (saved == null) {
                saved = service.addAttachment(run.id(), guide.id(), guide.siteCode(), link.attachment_id(),
                        link.placeholder(), link.anchor_text(), link.url(), link.final_url(), link.relation_hint());
                savedById.put(link.attachment_id(), saved);
            }
            if ("success".equals(link.download_status())) {
                service.markAttachmentSuccess(saved.id(), link.raw_path(), link.raw_sha256(),
                        link.raw_bytes() == null ? 0 : link.raw_bytes(), link.content_type(),
                        link.downloaded_at() == null ? null : OffsetDateTime.parse(link.downloaded_at()));
            } else {
                service.markAttachmentFailed(saved.id(), 3, link.error_message());
                service.addError(run.id(), guide.siteCode(), "ATTACHMENT", index.itemMd5(),
                        link.url(), "ATTACHMENT_FAILED", errors.getOrDefault(link.attachment_id(), "NETWORK"),
                        link.error_message() == null ? "附件下载失败" : link.error_message(),
                        mapper.writeValueAsString(Map.of("attachmentId", link.attachment_id())));
            }
        }
    }

    private CaptureManifestV2.Entry toManifestEntry(CrawlModels.Guide g, String batchId) throws IOException {
        List<String> organs = readList(g.issuingOrgansJson());
        List<CaptureManifestV2.Link> links = readLinks(g.attachmentInfoJson());
        long rawBytes = 0;
        if (g.rawPageKey() != null && !g.rawPageKey().isBlank() && store.exists(g.rawPageKey())) {
            rawBytes = store.size(g.rawPageKey());
        }
        Map<String, Object> extra = new LinkedHashMap<>();
        extra.put("guideId", g.id().toString());
        if (g.parserRecipe() != null && !g.parserRecipe().isBlank()) extra.put("parserRecipe", g.parserRecipe());
        return new CaptureManifestV2.Entry(CaptureManifestV2.SCHEMA_VERSION, g.sourceId(), batchId, g.externalId(),
                g.url(), g.finalUrl(), g.createdAt() == null ? null : g.createdAt().toString(), 200,
                "text/html; charset=utf-8", g.title(), g.documentNo(), organs, g.subject(), g.source(),
                dateText(g.writtenTime()), dateText(g.publishTime()), dateText(g.implementationDate()),
                dateText(g.abolitionDate()), g.validityRaw(), g.validityStatus(), g.region(), g.documentSpecies(),
                g.contentMd5(), new CaptureManifestV2.RawPage(g.rawPageKey(), g.rawPageSha256(), rawBytes),
                new CaptureManifestV2.StoredRef(g.normalizedHtmlKey(), g.normalizedHtmlSha256()),
                new CaptureManifestV2.StoredRef(g.markdownKey(), g.markdownSha256()), links, extra);
    }

    private List<String> readList(String json) throws IOException {
        if (json == null || json.isBlank()) return List.of();
        return mapper.readValue(json, new TypeReference<List<String>>() { });
    }

    private List<CaptureManifestV2.Link> readLinks(String json) throws IOException {
        if (json == null || json.isBlank()) return List.of();
        return mapper.readValue(json, new TypeReference<List<CaptureManifestV2.Link>>() { });
    }


    private boolean checkStopped(Long runId, long startedAt) throws IOException {
        var run = service.findRun(runId).orElseThrow();
        if (!run.stopRequested()) return false;
        String status = "STOPPED";
        String report = buildReport(startedAt, run, null, "STOP_REQUESTED");
        service.finish(runId, status, report, "STOP_REQUESTED", "收到停止请求");
        return true;
    }

    private void updateProgress(Long runId, String siteCode, int rootCount, int success, int failed, int skipped,
                                int attachments) {
        var run = service.findRun(runId).orElseThrow();
        int guides = service.countGuides(siteCode, runId, null, null);
        service.updateCounts(runId, rootCount, run.indexCount(), guides, success, failed, skipped, attachments);
    }

    private static int rootCount(List<CrawlModels.Index> indexes) {
        return 1;
    }

    private static LocalDate parseDate(String value) {
        if (value == null || value.isBlank()) return null;
        try {
            return LocalDate.parse(value.strip());
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static String dateText(LocalDate date) {
        return date == null ? "" : date.toString();
    }

    /** 报告以数据库当前状态为准统计 root/index/guide/attachment 分组计数，续跑后也准确。 */
    private String buildReport(long startedAt, CrawlModels.Run run, String manifestKey, String errorCode) {
        Map<String, Integer> indexCounts = new LinkedHashMap<>();
        for (var sc : service.countIndexStatuses(run.id())) {
            indexCounts.put(sc.status(), (int) sc.count());
        }
        int indexTotalFromDb = indexCounts.values().stream().mapToInt(Integer::intValue).sum();
        int indexTotal = indexTotalFromDb > 0 ? indexTotalFromDb : run.indexCount();
        int indexFailed = indexCounts.getOrDefault("FAILED", 0);
        int indexIgnored = indexCounts.getOrDefault("IGNORED", 0) + indexCounts.getOrDefault("SKIPPED", 0);
        int indexProcessed = indexCounts.getOrDefault("GUIDE_DONE", 0);

        Map<String, Integer> changeCounts = new LinkedHashMap<>();
        for (var cc : service.countGuideChanges(run.id())) {
            changeCounts.put(cc.changeType(), (int) cc.count());
        }
        int guideTotal = service.countGuidesByRun(run.id());
        var attStats = service.attachmentStats(run.id());

        Map<String, Object> report = new LinkedHashMap<>();
        report.put("durationMs", System.currentTimeMillis() - startedAt);
        report.put("rootCount", service.listRoots(run.id()).size());
        report.put("success", indexProcessed);
        report.put("failed", indexFailed);
        report.put("skipped", indexIgnored);
        report.put("guides", guideTotal);
        report.put("attachments", attStats.total());
        report.put("indexTotal", indexTotal);
        report.put("indexFailed", indexFailed);
        report.put("indexIgnored", indexIgnored);
        report.put("indexProcessed", indexProcessed);
        report.put("guideTotal", guideTotal);
        report.put("guideSuccess", indexProcessed);
        report.put("guideFailed", indexFailed);
        report.put("newCount", changeCounts.getOrDefault("NEW", 0));
        report.put("changedCount", changeCounts.getOrDefault("CHANGED", 0));
        report.put("unchangedCount", changeCounts.getOrDefault("UNCHANGED", 0));
        report.put("attachmentTotal", attStats.total());
        report.put("uniqueAttachments", attStats.distinctCount());
        report.put("attachmentSuccess", attStats.success());
        report.put("attachmentFailed", attStats.failed());
        report.put("requestMetrics", CrawlMetricsContext.summary());
        Map<String, Object> reconcile = CrawlMetricsContext.reconciliation();
        if (!reconcile.isEmpty()) report.put("reconciliation", reconcile);
        service.findPreviousValidRun(run.siteCode(), run.id())
                .ifPresent(prev -> report.put("compareRunId", prev.id()));
        if (manifestKey != null) report.put("manifestKey", manifestKey);
        if (errorCode != null) report.put("errorCode", errorCode);
        try {
            return mapper.writeValueAsString(report);
        } catch (IOException e) {
            return "{}";
        }
    }

    private CrawlResult result(CrawlModels.Run run, String reportJson, String message) {
        String manifestKey = null;
        if (reportJson != null) {
            try {
                manifestKey = mapper.readTree(reportJson).path("manifestKey").asText(null);
            } catch (Exception ignored) { }
        }
        return new CrawlResult(run.id(), run.status(), run.indexCount(), run.successCount(), run.failedCount(),
                run.attachmentCount(), manifestKey, message == null ? run.errorMessage() : message);
    }

    private static String message(Throwable e) {
        String m = e.getMessage();
        String text = e.getClass().getSimpleName() + (m == null ? "" : ": " + m);
        return text.length() > 500 ? text.substring(0, 500) : text;
    }
}

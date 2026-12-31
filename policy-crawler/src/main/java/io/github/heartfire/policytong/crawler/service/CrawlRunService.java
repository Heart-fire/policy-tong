package io.github.heartfire.policytong.crawler.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.heartfire.policytong.crawler.dao.mapper.CrawlAttachmentMapper;
import io.github.heartfire.policytong.crawler.dao.mapper.CrawlErrorMapper;
import io.github.heartfire.policytong.crawler.dao.mapper.CrawlGuideMapper;
import io.github.heartfire.policytong.crawler.dao.mapper.CrawlIndexMapper;
import io.github.heartfire.policytong.crawler.dao.mapper.CrawlPolicyMapper;
import io.github.heartfire.policytong.crawler.dao.mapper.CrawlRequestMetricMapper;
import io.github.heartfire.policytong.crawler.dao.mapper.CrawlRootMapper;
import io.github.heartfire.policytong.crawler.dao.mapper.CrawlRunMapper;
import io.github.heartfire.policytong.crawler.domain.CrawlModels;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;

/**
 * 抓取业务服务：CLI、管理页面、定时任务统一的入口与事务边界。
 * 所有 SQL 位于 mapper XML，此层不出现 SQL 字符串。
 */
@Service
public class CrawlRunService {
    private static final DateTimeFormatter BATCH_TIME = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss");

    private final CrawlRunMapper runs;
    private final CrawlRootMapper roots;
    private final CrawlIndexMapper indexes;
    private final CrawlGuideMapper guides;
    private final CrawlErrorMapper errors;
    private final CrawlAttachmentMapper attachments;
    private final CrawlPolicyMapper policies;
    private final CrawlRequestMetricMapper metrics;
    private final ObjectMapper mapper;
    private final ChangeDetector changeDetector;

    public CrawlRunService(CrawlRunMapper runs, CrawlRootMapper roots, CrawlIndexMapper indexes,
                           CrawlGuideMapper guides, CrawlErrorMapper errors, CrawlAttachmentMapper attachments,
                           CrawlPolicyMapper policies, ObjectMapper mapper, CrawlRequestMetricMapper metrics) {
        this.runs = runs;
        this.roots = roots;
        this.indexes = indexes;
        this.guides = guides;
        this.errors = errors;
        this.attachments = attachments;
        this.policies = policies;
        this.metrics = metrics;
        this.mapper = mapper;
        this.changeDetector = new ChangeDetector(mapper);
    }

    public record StartRunRequest(String siteCode, String batchId, String triggerType, int targetLimit,
                                  LocalDate dateFrom, LocalDate dateTo, String createdBy) { }

    @Transactional
    public CrawlModels.Run start(StartRunRequest request) {
        String siteCode = request.siteCode();
        String batchId = request.batchId() == null || request.batchId().isBlank()
                ? "crawl-" + BATCH_TIME.format(OffsetDateTime.now()) : request.batchId();
        if (siteCode == null || !siteCode.matches("[A-Za-z0-9_-]{1,64}")) {
            throw new IllegalArgumentException("站点标识不符合要求");
        }
        if (!batchId.matches("[A-Za-z0-9_-]{1,100}")) {
            throw new IllegalArgumentException("批次标识不符合要求");
        }
        if (request.targetLimit() < 1 || request.targetLimit() > 10_000) {
            throw new IllegalArgumentException("目标数量必须为 1 至 10000");
        }
        String trigger = request.triggerType() == null || request.triggerType().isBlank()
                ? "MANUAL" : request.triggerType().toUpperCase(java.util.Locale.ROOT);
        if (!List.of("MANUAL", "SCHEDULE", "API").contains(trigger)) {
            throw new IllegalArgumentException("触发类型无效");
        }
        var existing = runs.findBySiteAndBatch(siteCode, batchId);
        if (existing.isPresent()) {
            return existing.orElseThrow();
        }
        if (runs.countActiveBySite(siteCode) > 0) {
            throw new IllegalStateException("站点 " + siteCode + " 已有运行中的抓取任务，请等待结束或停止后再新建");
        }
        OffsetDateTime now = OffsetDateTime.now();
        var run = new CrawlModels.Run(null, siteCode, batchId, trigger, "INIT", "PENDING", request.targetLimit(),
                request.dateFrom(), request.dateTo(), false, 0, 0, 0, 0, 0, 0, 0,
                null, null, null, "{}", null, null, request.createdBy(), now, now, "NONE", null, null, null);
        Long id = runs.insert(run);
        return runs.findById(id).orElseThrow();
    }

    public Optional<CrawlModels.Run> findRun(Long id) {
        return runs.findById(id);
    }

    public Optional<CrawlModels.Run> findRunBySiteAndBatch(String siteCode, String batchId) {
        return runs.findBySiteAndBatch(siteCode, batchId);
    }

    public Optional<CrawlModels.Run> findPreviousValidRun(String siteCode, Long beforeRunId) {
        return runs.findPreviousValidRun(siteCode, beforeRunId);
    }

    public CrawlModels.SiteRunStats siteRunStats(String siteCode) {
        return runs.statsBySite(siteCode);
    }

    public long countDownloadedFiles(String siteCode) {
        return attachments.countDownloadedFilesBySite(siteCode);
    }

    public List<CrawlModels.Run> listRuns(String siteCode, String status, int limit, int offset) {
        int safeLimit = Math.max(1, Math.min(limit, 200));
        int safeOffset = Math.max(0, offset);
        return runs.list(siteCode, status, safeLimit, safeOffset);
    }

    @Transactional
    public boolean updateStage(Long runId, String stage, String status, String errorCode, String errorMessage) {
        return runs.updateStage(runId, stage, status, errorCode, errorMessage) == 1;
    }

    @Transactional
    public boolean updateCounts(Long runId, int rootCount, int indexCount, int guideCount, int successCount,
                                int failedCount, int skippedCount, int attachmentCount) {
        return runs.updateCounts(runId, rootCount, indexCount, guideCount, successCount, failedCount,
                skippedCount, attachmentCount) == 1;
    }

    @Transactional
    public boolean finish(Long runId, String status, String reportJson, String errorCode, String errorMessage) {
        return runs.finish(runId, status, reportJson, errorCode, errorMessage) == 1;
    }

    /** 停止请求只写标记，pipeline 在每条/每页边界检查后收敛为 STOPPED。 */
    @Transactional
    public boolean requestStop(Long runId) {
        return runs.requestStop(runId) == 1;
    }

    @Transactional
    public boolean updateVectorStatus(Long runId, String vectorStatus, String vectorError, String vectorResult,
                                      OffsetDateTime triggeredAt) {
        return runs.updateVectorStatus(runId, vectorStatus, vectorError, vectorResult, triggeredAt) == 1;
    }

    /** 服务启动恢复：清理上一次进程遗留的执行中任务与向量触发中状态。 */
    @Transactional
    public int recoverInterrupted() {
        return runs.markInterruptedRuns() + runs.markInterruptedVectorTriggers();
    }

    @Transactional
    public boolean resetForResume(Long runId) {
        return runs.resetForResume(runId) == 1;
    }

    @Transactional
    public CrawlModels.Root addRoot(Long runId, String rootUrl, String channelId, String channelName,
                                    String status, String metaJson) {
        var root = new CrawlModels.Root(null, runId, rootUrl, channelId, channelName,
                status == null ? "PENDING" : status, metaJson == null ? "{}" : metaJson, OffsetDateTime.now());
        Long id = roots.insert(root);
        return new CrawlModels.Root(id, root.runId(), root.rootUrl(), root.channelId(), root.channelName(),
                root.status(), root.metaJson(), root.createdAt());
    }

    public List<CrawlModels.Root> listRoots(Long runId) {
        return roots.listByRun(runId);
    }

    @Transactional
    public CrawlModels.Index addIndex(Long runId, Long rootId, String externalId, String itemId, String itemMd5,
                                      String title, String url, LocalDate publishTime, String category) {
        if (itemMd5 == null || !itemMd5.matches("[0-9a-f]{64}")) throw new IllegalArgumentException("itemMd5 无效");
        var index = new CrawlModels.Index(null, runId, rootId, externalId == null ? "" : externalId,
                itemId, itemMd5, title == null ? "" : title, url, publishTime, category, "PENDING", null,
                OffsetDateTime.now(), OffsetDateTime.now());
        Long id = indexes.insert(index);
        if (id == null) return indexes.findByRunAndItemMd5(runId, itemMd5).orElse(index);
        return new CrawlModels.Index(id, index.runId(), index.rootId(), index.externalId(), index.itemId(),
                index.itemMd5(), index.title(), index.url(), index.publishTime(), index.category(), index.status(),
                index.errorCode(), index.createdAt(), index.updatedAt());
    }

    public List<CrawlModels.Index> listIndexes(Long runId) {
        return indexes.listByRun(runId);
    }

    public List<CrawlModels.Index> listPendingIndexes(Long runId, int limit) {
        return indexes.listPendingByRun(runId, Math.max(1, Math.min(limit, 500)));
    }

    public List<CrawlModels.StatusCount> countIndexStatuses(Long runId) {
        return indexes.countByStatus(runId);
    }

    @Transactional
    public int markIndexStatus(Long indexId, String status, String errorCode) {
        return indexes.updateStatus(indexId, status, errorCode);
    }

    @Transactional
    public int markIgnoredDuplicates(Long runId) {
        return indexes.markIgnoredDuplicates(runId);
    }

    @Transactional
    public CrawlModels.Guide addGuide(CrawlModels.Guide guide) {
        if (guide.id() != null) {
            guides.insert(guide);
            return guide;
        }
        Long id = guides.insert(guide);
        if (id == null) return guides.findByRunAndItemMd5(guide.runId(), guide.itemMd5()).orElseThrow();
        return withId(guide, id);
    }

    public Optional<CrawlModels.Guide> findGuide(Long id) {
        return guides.findById(id);
    }

    public Optional<CrawlModels.Guide> findGuideByRunAndItemMd5(Long runId, String itemMd5) {
        return guides.findByRunAndItemMd5(runId, itemMd5);
    }

    public List<CrawlModels.Guide> listGuidesByRun(Long runId) {
        return guides.listByRun(runId);
    }

    public int countGuidesByRun(Long runId) {
        return guides.countByRun(runId);
    }

    public List<CrawlModels.ChangeCount> countGuideChanges(Long runId) {
        return guides.countByChangeType(runId);
    }

    public List<CrawlModels.Guide> listGuidesPage(String siteCode, Long runId, String changeType, String keyword,
                                                  int limit, int offset) {
        int safeLimit = Math.max(1, Math.min(limit, 200));
        int safeOffset = Math.max(0, offset);
        return guides.listPage(siteCode, runId, changeType, keyword, safeLimit, safeOffset);
    }

    public int countGuides(String siteCode, Long runId, String changeType, String keyword) {
        return guides.countPage(siteCode, runId, changeType, keyword);
    }

    /**
     * 变更判定 + 台账 upsert：与 guide.change_type 更新在同一事务内。
     * 同一 guide 只判定一次（续跑不重复判定）；同站点同 external_id 通过 FOR UPDATE 串行化。
     */
    @Transactional
    public String classifyPolicyChange(Long guideId, Long runId, String siteCode, String policyKey,
                                       String title, String documentNo, LocalDate publishTime,
                                       String validityStatus, String contentMd5, String fingerprint,
                                       String snapshotJson) {
        var guide = guides.findById(guideId).orElseThrow(() -> new IllegalArgumentException("GUIDE 不存在：" + guideId));
        if (guide.changeType() != null) return guide.changeType();
        var existing = policies.findBySiteAndExternalForUpdate(siteCode, policyKey);
        String changeType;
        String detailJson = "{}";
        if (existing.isEmpty()) {
            changeType = "NEW";
        } else {
            var prev = existing.get();
            boolean same = fingerprint.equals(prev.fingerprint()) || changeDetector.sameSnapshot(prev.snapshotJson(), snapshotJson);
            if (same) {
                changeType = "UNCHANGED";
            } else {
                changeType = "CHANGED";
                detailJson = changeDetector.diffFields(prev.snapshotJson(), snapshotJson);
            }
        }
        guides.updateChange(guideId, changeType, detailJson);
        String safeTitle = title == null ? "" : title;
        String safeValidity = validityStatus == null ? "UNKNOWN" : validityStatus;
        if (existing.isEmpty()) {
            OffsetDateTime now = OffsetDateTime.now();
            policies.insert(new CrawlModels.Policy(null, siteCode, policyKey, safeTitle, documentNo, publishTime,
                    safeValidity, contentMd5, fingerprint, snapshotJson, changeType, runId, guideId,
                    now, now, now, now, now));
        } else {
            policies.update(existing.get().id(), safeTitle, documentNo, publishTime, safeValidity, contentMd5,
                    fingerprint, snapshotJson, changeType, runId, guideId);
        }
        return changeType;
    }

    public int countPolicies(String siteCode) {
        return policies.countBySite(siteCode);
    }

    public List<CrawlModels.Policy> listPolicies(String siteCode, int limit, int offset) {
        return policies.listBySite(siteCode, Math.max(1, Math.min(limit, 200)), Math.max(0, offset));
    }

    @Transactional
    public CrawlModels.Error addError(Long runId, String siteCode, String stage, String itemMd5, String itemUrl,
                                      String errorCode, String errorType, String message, String detailJson) {
        var error = new CrawlModels.Error(null, runId, siteCode, stage, itemMd5, itemUrl,
                errorCode, errorType, message == null ? "" : message, detailJson == null ? "{}" : detailJson,
                OffsetDateTime.now());
        Long id = errors.insert(error);
        return new CrawlModels.Error(id, error.runId(), error.siteCode(), error.stage(), error.itemMd5(),
                error.itemUrl(), error.errorCode(), error.errorType(), error.message(), error.detailJson(),
                error.createdAt());
    }

    public List<CrawlModels.Error> listErrors(Long runId, String stage, int limit, int offset) {
        return errors.listByRun(runId, stage, Math.max(1, Math.min(limit, 200)), Math.max(0, offset));
    }

    @Transactional
    public CrawlModels.Attachment addAttachment(Long runId, Long guideId, String siteCode, String attachmentId,
                                                String placeholder, String anchorText, String originalUrl,
                                                String finalUrl, String relationHint) {
        var attachment = new CrawlModels.Attachment(null, runId, guideId, siteCode, attachmentId,
                placeholder, anchorText, originalUrl, finalUrl, relationHint, null, null, null, null,
                "PENDING", 0, null, null, OffsetDateTime.now(), OffsetDateTime.now());
        Long id = attachments.insert(attachment);
        return new CrawlModels.Attachment(id, attachment.runId(), attachment.guideId(), attachment.siteCode(),
                attachment.attachmentId(), attachment.placeholder(), attachment.anchorText(), attachment.originalUrl(),
                attachment.finalUrl(), attachment.relationHint(), attachment.rawKey(), attachment.rawSha256(),
                attachment.sizeBytes(), attachment.contentType(), attachment.downloadStatus(), attachment.retryCount(),
                attachment.errorMessage(), attachment.downloadedAt(), attachment.createdAt(), attachment.updatedAt());
    }

    @Transactional
    public boolean markAttachmentSuccess(Long id, String rawKey, String rawSha256, long sizeBytes,
                                         String contentType, OffsetDateTime downloadedAt) {
        return attachments.markSuccess(id, rawKey, rawSha256, sizeBytes, contentType, downloadedAt) == 1;
    }

    @Transactional
    public boolean markAttachmentFailed(Long id, int retryCount, String errorMessage) {
        return attachments.markFailed(id, retryCount, errorMessage) == 1;
    }

    public List<CrawlModels.Attachment> listAttachments(Long guideId) {
        return attachments.listByGuide(guideId);
    }

    public CrawlModels.AttachmentStats attachmentStats(Long runId) {
        CrawlModels.AttachmentStats stats = attachments.statsByRun(runId);
        return stats == null ? new CrawlModels.AttachmentStats(0, 0, 0, 0) : stats;
    }

    @Transactional
    public void addRequestMetrics(List<CrawlModels.RequestMetric> list) {
        if (list == null || list.isEmpty()) return;
        final int batch = 200;
        for (int i = 0; i < list.size(); i += batch) {
            metrics.insertBatch(list.subList(i, Math.min(i + batch, list.size())));
        }
    }

    private static CrawlModels.Guide withId(CrawlModels.Guide g, Long id) {
        return new CrawlModels.Guide(id, g.runId(), g.siteCode(), g.sourceId(), g.itemId(), g.itemMd5(),
                g.externalId(), g.url(), g.finalUrl(), g.title(), g.documentNo(), g.issuingOrgansJson(), g.subject(),
                g.writtenTime(), g.publishTime(), g.implementationDate(), g.abolitionDate(), g.validityRaw(),
                g.validityStatus(), g.region(), g.categoriesJson(), g.source(), g.documentSpecies(), g.parserRecipe(),
                g.contentMd5(),
                g.rawPageKey(), g.rawPageSha256(), g.normalizedHtmlKey(), g.normalizedHtmlSha256(), g.markdownKey(),
                g.markdownSha256(), g.attachmentInfoJson(), g.status(), g.errorMessage(), g.changeType(),
                g.changeDetailJson(), g.createdAt(), g.updatedAt());
    }
}

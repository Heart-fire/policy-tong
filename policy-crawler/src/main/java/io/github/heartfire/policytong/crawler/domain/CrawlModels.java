package io.github.heartfire.policytong.crawler.domain;

import java.time.LocalDate;
import java.time.OffsetDateTime;

/** 抓取库 policy_crawl 的实体模型；时间字段与数据库列一致。 */
public final class CrawlModels {
    private CrawlModels() { }

    public record Run(Long id, String siteCode, String batchId, String triggerType, String stage, String status,
                      int targetLimit, LocalDate dateFrom, LocalDate dateTo, boolean stopRequested, int rootCount, int indexCount,
                      int guideCount, int successCount, int failedCount, int skippedCount, int attachmentCount,
                      OffsetDateTime startedAt, OffsetDateTime finishedAt, OffsetDateTime heartbeatAt,
                      String reportJson, String errorCode, String errorMessage, String createdBy,
                      OffsetDateTime createdAt, OffsetDateTime updatedAt,
                      String vectorStatus, String vectorError, OffsetDateTime vectorTriggeredAt,
                      String vectorResult) { }

    public record ScheduleConfig(Integer id, boolean scheduledEnabled, String scheduleTime, int fullCrawlPages,
                                 boolean vectorAutoTrigger, int maxConcurrentRuns, int requestIntervalMs,
                                 LocalDate lastScheduledDate, Long lastScheduledRunId, OffsetDateTime updatedAt) { }

    public record SiteRunStats(long total, OffsetDateTime lastCrawledAt) { }

    public record Root(Long id, Long runId, String rootUrl, String channelId, String channelName,
                       String status, String metaJson, OffsetDateTime createdAt) { }

    public record Index(Long id, Long runId, Long rootId, String externalId, String itemId, String itemMd5,
                        String title, String url, LocalDate publishTime, String category, String status,
                        String errorCode, OffsetDateTime createdAt, OffsetDateTime updatedAt) { }

    public record Guide(Long id, Long runId, String siteCode, String sourceId, String itemId, String itemMd5,
                        String externalId, String url, String finalUrl, String title, String documentNo,
                        String issuingOrgansJson, String subject, LocalDate writtenTime, LocalDate publishTime,
                        LocalDate implementationDate, LocalDate abolitionDate, String validityRaw,
                        String validityStatus, String region, String categoriesJson, String source,
                        String documentSpecies, String parserRecipe, String contentMd5, String rawPageKey, String rawPageSha256,
                        String normalizedHtmlKey, String normalizedHtmlSha256, String markdownKey,
                        String markdownSha256, String attachmentInfoJson, String status, String errorMessage,
                        String changeType, String changeDetailJson,
                        OffsetDateTime createdAt, OffsetDateTime updatedAt) { }

    public record Error(Long id, Long runId, String siteCode, String stage, String itemMd5, String itemUrl,
                        String errorCode, String errorType, String message, String detailJson,
                        OffsetDateTime createdAt) { }

    public record Attachment(Long id, Long runId, Long guideId, String siteCode, String attachmentId,
                             String placeholder, String anchorText, String originalUrl, String finalUrl,
                             String relationHint, String rawKey, String rawSha256, Long sizeBytes,
                             String contentType, String downloadStatus, int retryCount, String errorMessage,
                             OffsetDateTime downloadedAt, OffsetDateTime createdAt, OffsetDateTime updatedAt) { }

    public record Policy(Long id, String siteCode, String externalId, String title, String documentNo,
                         LocalDate publishTime, String validityStatus, String contentMd5, String fingerprint,
                         String snapshotJson, String latestChangeType, Long latestRunId, Long latestGuideId,
                         OffsetDateTime firstSeenAt, OffsetDateTime lastSeenAt, OffsetDateTime lastChangedAt,
                         OffsetDateTime createdAt, OffsetDateTime updatedAt) { }

    public record RequestMetric(Long id, Long runId, String siteCode, String stage, String host, String urlHash,
                                 String strategy, Integer httpStatus, long latencyMs, int retryIndex, String errorType,
                                 long bytes, OffsetDateTime createdAt) { }

    public record StatusCount(String status, long count) { }

    public record ChangeCount(String changeType, long count) { }

    public record AttachmentStats(long total, long distinctCount, long success, long failed) { }
}

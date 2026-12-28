package io.github.heartfire.policytong.crawler.site.bjpolicy;

import io.github.heartfire.policytong.crawler.manifest.CaptureManifestV2;
import io.github.heartfire.policytong.crawler.manifest.CrawlArtifacts;
import io.github.heartfire.policytong.crawler.site.CrawlMetricsContext;
import io.github.heartfire.policytong.crawler.site.SiteAdapter;
import io.github.heartfire.policytong.crawler.site.SiteFetchException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 北京站点适配器：列表翻页取最新 N 条、详情抓取+解析、附件/图片下载上传、
 * 正文规范化产物与 Capture Manifest v2 条目组装。只依赖 HttpTransport/CrawlArtifacts，不直接访问数据库。
 */
public final class BeijingPolicyAdapter implements SiteAdapter {
    private static final Logger log = LoggerFactory.getLogger(BeijingPolicyAdapter.class);
    public static final String SOURCE_ID = "beijing-gov-policy";
    public static final String SITE_CODE = "bjpolicy";
    public static final String PARSER_RECIPE = "bjpolicy-detail-v1";

    public record ProcessedAttachment(BeijingPolicyModels.AttachmentCandidate candidate, String status,
                                      String rawKey, String rawSha256, Long rawBytes, String contentType,
                                      String placeholder, String errorMessage, String errorType,
                                      OffsetDateTime downloadedAt) { }

    public record CrawledItem(BeijingPolicyModels.ListItem item, BeijingPolicyModels.ParsedDetail detail,
                              CaptureManifestV2.Entry entry, List<ProcessedAttachment> attachments) { }

    private final BeijingConfig config;
    private final HttpTransport transport;
    private final CrawlArtifacts artifacts;
    private final BeijingPolicyParser parser;
    private final java.util.function.LongSupplier intervalMsSupplier;

    public BeijingPolicyAdapter(BeijingConfig config, HttpTransport transport, CrawlArtifacts artifacts) {
        this(config, transport, artifacts, new BeijingPolicyParser());
    }

    public BeijingPolicyAdapter(BeijingConfig config, HttpTransport transport, CrawlArtifacts artifacts,
                                BeijingPolicyParser parser) {
        this(config, transport, artifacts, parser, config::intervalMinMs);
    }

    public BeijingPolicyAdapter(BeijingConfig config, HttpTransport transport, CrawlArtifacts artifacts,
                                BeijingPolicyParser parser, java.util.function.LongSupplier intervalMsSupplier) {
        this.config = config;
        this.transport = transport;
        this.artifacts = artifacts;
        this.intervalMsSupplier = intervalMsSupplier;
        this.parser = parser;
    }

    /** 循环翻页直到收集到 limit 条，处理 totalPage/空页/重复条目；返回顺序与列表接口一致。 */
    public List<BeijingPolicyModels.ListItem> fetchLatest(int limit) throws IOException, InterruptedException {
        if (limit < 1 || limit > 10_000) throw new IllegalArgumentException("目标数量必须为 1 至 10000");
        Map<String, BeijingPolicyModels.ListItem> collected = new LinkedHashMap<>();
        // 列表每页 15 条；上限 5000 页（75000 条）以支持 limit 最大 10000
        int maxPages = 5000;
        int totalPage = 0;
        int pagesFetched = 0;
        int duplicates = 0;
        for (int page = 1; page <= maxPages && collected.size() < limit; page++) {
            if (totalPage > 0 && page > totalPage) break;
            String url = listPageUrl(page);
            HttpTransport.Response response = getWithRetry(url, "INDEX");
            if (response.status() < 200 || response.status() >= 300) {
                throw SiteFetchException.forStatus("北京列表接口", response.status());
            }
            if (response.body() == null || response.body().length == 0) break;
            BeijingPolicyModels.ListPage listPage;
            try {
                listPage = parser.parseListPage(new String(response.body(), StandardCharsets.UTF_8));
            } catch (Exception e) {
                throw new SiteFetchException(SiteFetchException.ErrorType.PARSE,
                        "北京列表接口解析失败：" + e.getMessage(), e);
            }
            pagesFetched++;
            if (totalPage == 0 && listPage.totalPage() > 0) totalPage = listPage.totalPage();
            log.info("【北京列表】page={}/{} 本页条数={}", page, totalPage, listPage.items().size());
            if (listPage.items().isEmpty()) break;
            int before = collected.size();
            for (var item : listPage.items()) {
                if (collected.size() >= limit) break;
                if (collected.putIfAbsent(item.itemMd5(), item) != null) duplicates++;
            }
            if (collected.size() == before && page >= 2) {
                // 页面重复无新增时停止，避免接口异常导致死循环
                break;
            }
        }
        Map<String, Object> reconcile = new LinkedHashMap<>();
        reconcile.put("declaredPages", totalPage);
        reconcile.put("pagesFetched", pagesFetched);
        reconcile.put("uniqueItems", collected.size());
        reconcile.put("duplicates", duplicates);
        reconcile.put("limit", limit);
        CrawlMetricsContext.setReconciliation(reconcile);
        return new ArrayList<>(collected.values());
    }

    /** 抓取单条详情：保存原始页面、解析元数据、下载并上传附件、生成规范化产物与 manifest 条目。 */
    public CrawledItem crawlItem(BeijingPolicyModels.ListItem item, String sourceId, String batchId)
            throws IOException, InterruptedException {
        HttpTransport.Response response = getWithRetry(item.url(), "GUIDE");
        if (response.status() < 200 || response.status() >= 300) {
            throw SiteFetchException.forStatus("详情页", response.status());
        }
        byte[] rawPageBytes = response.body() == null ? new byte[0] : response.body();
        if (rawPageBytes.length == 0) throw new SiteFetchException(SiteFetchException.ErrorType.EMPTY, "详情页内容为空");
        String html = new String(rawPageBytes, StandardCharsets.UTF_8);
        BeijingPolicyModels.ParsedDetail detail;
        try {
            detail = parser.parseDetail(html, item.url(), item.title());
        } catch (RuntimeException e) {
            throw new SiteFetchException(SiteFetchException.ErrorType.PARSE, "详情页解析失败：" + e.getMessage(), e);
        }
        log.info("【北京详情】item={} 标题={} 文号={} 附件候选={}", item.externalId(), detail.title(),
                detail.documentNo(), detail.attachments().size());
        String fileStem = item.externalId().isBlank() ? item.itemMd5() : item.externalId();

        var rawPage = artifacts.putRawPage(rawPageBytes);

        List<ProcessedAttachment> processed = new ArrayList<>();
        Map<String, String> placeholderByUrl = new LinkedHashMap<>();
        List<CaptureManifestV2.Link> links = new ArrayList<>();
        int count = 0;
        for (var candidate : detail.attachments()) {
            if (count >= config.maxAttachmentsPerPage()) break;
            count++;
            ProcessedAttachment result = processAttachment(candidate);
            if ("success".equals(result.status())) {
                log.info("【附件上传】item={} type={} anchor={} bytes={} key={}", item.externalId(),
                        candidate.relationHint(), candidate.anchorText(), result.rawBytes(), result.rawKey());
            } else {
                log.warn("【附件失败】item={} type={} url={} error={}", item.externalId(), candidate.relationHint(),
                        candidate.url(), result.errorMessage());
            }
            processed.add(result);
            if ("success".equals(result.status())) {
                placeholderByUrl.put(candidate.url(), result.placeholder());
                links.add(new CaptureManifestV2.Link(candidate.attachmentId(), result.placeholder(),
                        candidate.anchorText(), candidate.url(), candidate.finalUrl(), candidate.relationHint(),
                        result.contentType(), "success", result.rawKey(), result.rawSha256(), result.rawBytes(),
                        result.downloadedAt().toString(), null));
            } else {
                links.add(new CaptureManifestV2.Link(candidate.attachmentId(), null, candidate.anchorText(),
                        candidate.url(), candidate.finalUrl(), candidate.relationHint(), null, "failed",
                        null, null, null, null, result.errorMessage()));
            }
        }
        if (detail.bodyHtml() == null || detail.bodyHtml().isBlank()) {
            throw new IOException("详情页正文为空，无法生成规范化 HTML");
        }
        String normalizedHtml = buildNormalizedHtml(detail.title(), detail.bodyHtml());
        var normalized = artifacts.putNormalizedHtml(sourceId, batchId, fileStem,
                normalizedHtml.getBytes(StandardCharsets.UTF_8));
        String markdown = BeijingHtmlMarkdown.render(detail.bodyHtml(), item.url(), placeholderByUrl);
        var markdownRef = artifacts.putMarkdown(sourceId, batchId, fileStem,
                markdown.getBytes(StandardCharsets.UTF_8));
        Map<String, Object> extra = new LinkedHashMap<>();
        extra.put("parserRecipe", PARSER_RECIPE);
        if (!item.related().isEmpty()) {
            extra.put("related_pages", item.related());
        }
        var entry = new CaptureManifestV2.Entry(CaptureManifestV2.SCHEMA_VERSION, sourceId, batchId,
                item.externalId(), item.url(), item.url(), OffsetDateTime.now().toString(), response.status(),
                response.contentType(), detail.title(), detail.documentNo(), detail.issuingOrgans(), detail.subject(),
                detail.source(), dateText(detail.writtenTime()), dateText(detail.publishTime()),
                dateText(detail.implementationDate()), dateText(detail.abolitionDate()), detail.validityRaw(),
                detail.validityStatus(), detail.region(), detail.documentSpecies(), detail.contentMd5(),
                new CaptureManifestV2.RawPage(rawPage.key(), rawPage.sha256(), rawPage.size()),
                new CaptureManifestV2.StoredRef(normalized.key(), normalized.sha256()),
                new CaptureManifestV2.StoredRef(markdownRef.key(), markdownRef.sha256()),
                List.copyOf(links), extra);
        return new CrawledItem(item, detail, entry, List.copyOf(processed));
    }

    private static String buildNormalizedHtml(String title, String bodyHtml) {
        String safeTitle = title == null ? "" : title.replace("&", "&amp;").replace("<", "&lt;")
                .replace(">", "&gt;").replace("\"", "&quot;");
        return "<!DOCTYPE html><html><head><meta charset=\"utf-8\"><meta name=\"ArticleTitle\" content=\""
                + safeTitle + "\"><title>" + safeTitle + "</title></head><body><article>"
                + bodyHtml + "</article></body></html>";
    }

    private ProcessedAttachment processAttachment(BeijingPolicyModels.AttachmentCandidate candidate) {
        SiteFetchException lastError = null;
        for (int attempt = 1; attempt <= 3; attempt++) {
            long start = System.nanoTime();
            HttpTransport.Response response = null;
            SiteFetchException error = null;
            try {
                response = transport.get(candidate.url());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return new ProcessedAttachment(candidate, "failed", null, null, null, null,
                        null, "下载被中断", "NETWORK", null);
            } catch (IOException e) {
                error = SiteFetchException.wrap("附件下载", e);
            }
            long elapsedMs = (System.nanoTime() - start) / 1_000_000L;
            if (error == null) {
                byte[] bytes = response.body() == null ? new byte[0] : response.body();
                if (response.status() < 200 || response.status() >= 300) {
                    error = SiteFetchException.forStatus("附件", response.status());
                } else if (bytes.length == 0) {
                    error = new SiteFetchException(SiteFetchException.ErrorType.EMPTY, "附件内容为空");
                } else if (bytes.length > config.maxAttachmentBytes()) {
                    error = new SiteFetchException(SiteFetchException.ErrorType.PARSE, "附件超过大小限制");
                } else {
                    CrawlMetricsContext.record("ATTACHMENT", candidate.url(), "http-get", response.status(), elapsedMs,
                            attempt - 1, null, bytes.length);
                    try {
                        var raw = artifacts.putRawFile(bytes);
                        String placeholder = "{{attachment:" + raw.sha256() + "}}";
                        String contentType = response.contentType() == null || response.contentType().isBlank()
                                ? guessContentType(candidate.url()) : response.contentType();
                        return new ProcessedAttachment(candidate, "success", raw.key(), raw.sha256(), raw.size(),
                                contentType, placeholder, null, null, OffsetDateTime.now());
                    } catch (IOException e) {
                        error = new SiteFetchException(SiteFetchException.ErrorType.NETWORK,
                                "附件保存失败：" + e.getMessage(), e);
                    }
                }
            }
            if (error == null) error = new SiteFetchException(SiteFetchException.ErrorType.NETWORK, "附件下载失败");
            CrawlMetricsContext.record("ATTACHMENT", candidate.url(), "http-get",
                    response == null ? null : response.status(), elapsedMs, attempt - 1,
                    error.errorType().name(), 0);
            lastError = error;
            if (error.errorType() == SiteFetchException.ErrorType.HTTP_4XX || attempt >= 3) break;
            long retryIntervalMs = currentIntervalMs();
            if (retryIntervalMs > 0) {
                try {
                    Thread.sleep(retryIntervalMs);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return new ProcessedAttachment(candidate, "failed", null, null, null, null,
                            null, "下载被中断", "NETWORK", null);
                }
            }
        }
        String message = lastError == null ? "下载失败" : lastError.getClass().getSimpleName() + ": " + lastError.getMessage();
        if (message.length() > 500) message = message.substring(0, 500);
        String errorType = lastError == null ? "NETWORK" : lastError.errorType().name();
        return new ProcessedAttachment(candidate, "failed", null, null, null, null, null, message, errorType, null);
    }

    private HttpTransport.Response getWithRetry(String url, String stage) throws IOException, InterruptedException {
        SiteFetchException last = null;
        for (int attempt = 1; attempt <= 3; attempt++) {
            long start = System.nanoTime();
            HttpTransport.Response response = null;
            SiteFetchException error = null;
            try {
                response = transport.get(url);
            } catch (IOException e) {
                error = SiteFetchException.wrap("HTTP 请求", e);
            }
            long elapsedMs = (System.nanoTime() - start) / 1_000_000L;
            if (error == null) {
                int status = response.status();
                if (status >= 200 && status < 300) {
                    CrawlMetricsContext.record(stage, url, "http-get", status, elapsedMs, attempt - 1, null,
                            response.body() == null ? 0 : response.body().length);
                    return response;
                }
                error = SiteFetchException.forStatus("HTTP 请求", status);
                CrawlMetricsContext.record(stage, url, "http-get", status, elapsedMs, attempt - 1,
                        error.errorType().name(), response.body() == null ? 0 : response.body().length);
            } else {
                CrawlMetricsContext.record(stage, url, "http-get", null, elapsedMs, attempt - 1,
                        error.errorType().name(), 0);
            }
            last = error;
            if (error.errorType() == SiteFetchException.ErrorType.HTTP_4XX || attempt >= 3) throw error;
            throttle();
        }
        throw last == null ? new SiteFetchException(SiteFetchException.ErrorType.NETWORK, "请求失败") : last;
    }

    private void throttle() throws InterruptedException {
        long intervalMs = currentIntervalMs();
        if (intervalMs > 0) Thread.sleep(intervalMs);
    }

    private long currentIntervalMs() {
        return Math.max(0, intervalMsSupplier == null ? config.intervalMinMs() : intervalMsSupplier.getAsLong());
    }

    private String listPageUrl(int page) {
        String base = config.listUrl();
        return base + (base.contains("?") ? "&" : "?") + "page=" + page;
    }

    private static String dateText(LocalDate date) {
        return date == null ? "" : date.toString();
    }

    private static String guessContentType(String url) {
        String lower = url.toLowerCase(Locale.ROOT).replaceAll("[?#].*$", "");
        if (lower.endsWith(".pdf")) return "application/pdf";
        if (lower.endsWith(".doc")) return "application/msword";
        if (lower.endsWith(".docx")) return "application/vnd.openxmlformats-officedocument.wordprocessingml.document";
        if (lower.endsWith(".xls")) return "application/vnd.ms-excel";
        if (lower.endsWith(".xlsx")) return "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";
        if (lower.endsWith(".png")) return "image/png";
        if (lower.endsWith(".jpg") || lower.endsWith(".jpeg")) return "image/jpeg";
        if (lower.endsWith(".webp")) return "image/webp";
        return "application/octet-stream";
    }

    @Override
    public String siteCode() {
        return SITE_CODE;
    }

    @Override
    public String sourceId() {
        return SOURCE_ID;
    }

    @Override
    public String siteName() {
        return "北京市政策文件";
    }

    @Override
    public String rootUrl() {
        return config.listUrl();
    }

    @Override
    public List<SiteAdapter.IndexItem> fetchIndex(int limit) throws IOException, InterruptedException {
        List<SiteAdapter.IndexItem> items = new ArrayList<>();
        for (var item : fetchLatest(limit)) {
            items.add(new SiteAdapter.IndexItem(item.title(), item.url(), item.externalId(), item.itemId(),
                    item.itemMd5(), null));
        }
        return items;
    }

    @Override
    public SiteAdapter.CrawledGuide crawlGuide(SiteAdapter.IndexItem item, String batchId)
            throws IOException, InterruptedException {
        var legacy = new BeijingPolicyModels.ListItem(item.title(), item.url(), item.externalId(), item.itemId(),
                item.itemMd5(), List.of());
        CrawledItem crawled = crawlItem(legacy, SOURCE_ID, batchId);
        List<SiteAdapter.ProcessedAttachment> mapped = new ArrayList<>();
        for (var processed : crawled.attachments()) {
            var candidate = processed.candidate();
            mapped.add(new SiteAdapter.ProcessedAttachment(candidate.attachmentId(), processed.placeholder(),
                    candidate.anchorText(), candidate.url(), candidate.finalUrl(), candidate.relationHint(),
                    processed.status(), processed.rawKey(), processed.rawSha256(), processed.rawBytes(),
                    processed.contentType(), processed.errorMessage(), processed.errorType(), processed.downloadedAt()));
        }
        return new SiteAdapter.CrawledGuide(crawled.entry(), List.copyOf(mapped));
    }
}

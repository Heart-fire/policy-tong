package io.github.heartfire.policytong.crawler.site.bjpolicy;

import io.github.heartfire.policytong.crawler.http.HttpTransport;
import io.github.heartfire.policytong.crawler.site.CrawlMetricsContext;
import io.github.heartfire.policytong.crawler.site.RetryBackoff;
import io.github.heartfire.policytong.crawler.site.SiteAdapter;
import io.github.heartfire.policytong.crawler.site.SiteFetchException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 北京政策站点的列表发现、详情解析与附件识别。 */
public final class BeijingPolicyAdapter implements SiteAdapter {
    private static final Logger log = LoggerFactory.getLogger(BeijingPolicyAdapter.class);
    public static final String SOURCE_ID = "beijing-gov-policy";
    public static final String SITE_CODE = "bjpolicy";
    public static final String PARSER_RECIPE = "bjpolicy-detail-v1";

    private final BeijingConfig config;
    private final HttpTransport transport;
    private final BeijingPolicyParser parser = new BeijingPolicyParser();
    private final java.util.function.LongSupplier intervalMsSupplier;

    public BeijingPolicyAdapter(BeijingConfig config, HttpTransport transport,
                                java.util.function.LongSupplier intervalMsSupplier) {
        this.config = config;
        this.transport = transport;
        this.intervalMsSupplier = intervalMsSupplier;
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

    @Override
    public GuideCapture crawlGuide(IndexItem item) throws IOException, InterruptedException {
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

        if (detail.bodyHtml() == null || detail.bodyHtml().isBlank()) {
            throw new IOException("详情页正文为空，无法生成规范化 HTML");
        }
        String normalizedHtml = buildNormalizedHtml(detail.title(), detail.bodyHtml());
        var metadata = new GuideMetadata(detail.title(), detail.documentNo(), detail.issuingOrgans(), detail.subject(),
                detail.source(), dateText(detail.writtenTime()), dateText(detail.publishTime()),
                dateText(detail.implementationDate()), dateText(detail.abolitionDate()), detail.validityRaw(),
                detail.validityStatus(), detail.region(), detail.documentSpecies(), detail.contentMd5(),
                Map.of("parserRecipe", PARSER_RECIPE));
        List<AttachmentCandidate> candidates = detail.attachments().stream()
                .map(candidate -> new AttachmentCandidate(candidate.attachmentId(), candidate.anchorText(),
                        candidate.url(), candidate.finalUrl(), candidate.relationHint()))
                .toList();
        return new GuideCapture(fileStem, response, metadata, normalizedHtml,
                placeholders -> BeijingHtmlMarkdown.render(detail.bodyHtml(), item.url(), placeholders), candidates);
    }

    private static String buildNormalizedHtml(String title, String bodyHtml) {
        String safeTitle = title == null ? "" : title.replace("&", "&amp;").replace("<", "&lt;")
                .replace(">", "&gt;").replace("\"", "&quot;");
        return "<!DOCTYPE html><html><head><meta charset=\"utf-8\"><meta name=\"ArticleTitle\" content=\""
                + safeTitle + "\"><title>" + safeTitle + "</title></head><body><article>"
                + bodyHtml + "</article></body></html>";
    }

    @Override
    public AttachmentSettings attachmentSettings() {
        return new AttachmentSettings(transport, config.maxAttachmentsPerPage(), config.maxAttachmentBytes(),
                currentIntervalMs());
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
            RetryBackoff.sleep(attempt, error.errorType(), currentIntervalMs());
        }
        throw last == null ? new SiteFetchException(SiteFetchException.ErrorType.NETWORK, "请求失败") : last;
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

}

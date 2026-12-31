package io.github.heartfire.policytong.crawler.site;

import io.github.heartfire.policytong.crawler.http.HttpTransport;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/**
 * 站点适配器提供列表发现、详情解析和附件候选。
 */
public interface SiteAdapter {
    String siteCode();

    String sourceId();

    String siteName();

    /** 列表入口地址（ROOT 阶段登记）。 */
    String rootUrl();

    /** 发现待抓条目（INDEX 阶段），返回数量不超过 limit。 */
    List<IndexItem> fetchIndex(int limit) throws IOException, InterruptedException;

    /** 抓取并解析单条详情。 */
    GuideCapture crawlGuide(IndexItem item) throws IOException, InterruptedException;

    AttachmentSettings attachmentSettings();

    /** 列表条目（与 crawl_index 字段对应）。 */
    record IndexItem(String title, String url, String externalId, String itemId, String itemMd5, String category) { }

    record AttachmentCandidate(String id, String name, String url, String finalUrl, String relationHint) { }

    record AttachmentSettings(HttpTransport transport, int maxPerPage, long maxBytes, long retryIntervalMs) { }

    record GuideMetadata(String title, String documentNo, List<String> issuingOrgans, String category,
                         String source, String writtenTime, String publishTime, String implementationDate,
                         String abolitionDate, String validityRaw, String validityStatus, String region,
                         String documentSpecies, String contentMd5, Map<String, Object> extra) { }

    /** Markdown 渲染函数接收已校验附件的 URL 和占位符。 */
    record GuideCapture(String fileStem, HttpTransport.Response response, GuideMetadata metadata, String normalizedHtml,
                        Function<Map<String, String>, String> renderMarkdown, List<AttachmentCandidate> attachments) { }
}

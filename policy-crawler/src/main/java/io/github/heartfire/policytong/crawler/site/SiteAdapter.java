package io.github.heartfire.policytong.crawler.site;

import io.github.heartfire.policytong.crawler.manifest.CaptureManifestV2;

import java.io.IOException;
import java.time.OffsetDateTime;
import java.util.List;

/**
 * 站点适配器 SPI：公共抓取编排只依赖该接口，站点差异（列表发现、详情解析、附件处理）由各站点实现。
 */
public interface SiteAdapter {
    String siteCode();

    String sourceId();

    String siteName();

    /** 列表入口地址（ROOT 阶段登记）。 */
    String rootUrl();

    /** 发现待抓条目（INDEX 阶段），返回数量不超过 limit。 */
    List<IndexItem> fetchIndex(int limit) throws IOException, InterruptedException;

    /** 抓取单条详情并生成规范化产物与 Manifest 条目（GUIDE 阶段）。 */
    CrawledGuide crawlGuide(IndexItem item, String batchId) throws IOException, InterruptedException;

    /** 列表条目（与 crawl_index 字段对应）。 */
    record IndexItem(String title, String url, String externalId, String itemId, String itemMd5, String category) { }

    /** 已处理附件：成功时包含原件存储信息，失败时带错误说明。 */
    record ProcessedAttachment(String attachmentId, String placeholder, String anchorText, String url, String finalUrl,
                               String relationHint, String status, String rawKey, String rawSha256, Long rawBytes,
                               String contentType, String errorMessage, String errorType, OffsetDateTime downloadedAt) { }

    /** 详情抓取结果。 */
    record CrawledGuide(CaptureManifestV2.Entry entry, List<ProcessedAttachment> attachments) { }
}

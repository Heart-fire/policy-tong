package io.github.heartfire.policytong.crawler.site.bjpersonal;

import java.util.List;
import java.util.Set;

/** 北京个人服务站点配置：默认只抓「就业」栏目，可通过配置调整栏目、区划、限速与附件限制。 */
public record BjPersonalConfig(String listUrl, String apiBaseUrl, Set<String> allowedHosts, List<String> categories,
                               List<String> districtCodes,
                               long intervalMinMs, long intervalMaxMs, long timeoutMs,
                               int maxAttachmentsPerPage, long maxAttachmentBytes) {
    public static final int DEFAULT_MAX_ATTACHMENTS_PER_PAGE = 20;
    public static final long DEFAULT_MAX_ATTACHMENT_BYTES = 100_000_000L;
    /** 默认只抓海淀区。 */
    public static final List<String> DEFAULT_DISTRICT_CODES = List.of("110108000000");

    /** 兼容旧构造：不限制区划（抓全市）。 */
    public BjPersonalConfig(String listUrl, String apiBaseUrl, Set<String> allowedHosts, List<String> categories,
                            long intervalMinMs, long intervalMaxMs, long timeoutMs) {
        this(listUrl, apiBaseUrl, allowedHosts, categories, List.of(), intervalMinMs, intervalMaxMs, timeoutMs,
                DEFAULT_MAX_ATTACHMENTS_PER_PAGE, DEFAULT_MAX_ATTACHMENT_BYTES);
    }

    public static BjPersonalConfig defaults() {
        return new BjPersonalConfig(
                "https://banshi.beijing.gov.cn/subject/minshengfuwu/minshengfuwu.html",
                "https://www.beijing.gov.cn/so/bjzwfw_window/seek-app-api/",
                Set.of("banshi.beijing.gov.cn", "www.beijing.gov.cn"),
                List.of("就业"), DEFAULT_DISTRICT_CODES, 200, 500, 60_000,
                DEFAULT_MAX_ATTACHMENTS_PER_PAGE, DEFAULT_MAX_ATTACHMENT_BYTES);
    }

    public BjPersonalConfig {
        if (listUrl == null || listUrl.isBlank() || apiBaseUrl == null || apiBaseUrl.isBlank()) {
            throw new IllegalArgumentException("北京个人服务配置缺少列表地址或接口地址");
        }
        if (allowedHosts == null || allowedHosts.isEmpty()) {
            throw new IllegalArgumentException("北京个人服务配置缺少允许域名");
        }
        allowedHosts = Set.copyOf(allowedHosts);
        categories = categories == null ? List.of() : List.copyOf(categories);
        districtCodes = districtCodes == null ? List.of() : districtCodes.stream()
                .map(s -> s == null ? "" : s.trim()).filter(s -> !s.isEmpty()).toList();
        for (String code : districtCodes) {
            if (!code.matches("\\d{6}(\\d{6})?")) {
                throw new IllegalArgumentException("北京个人服务配置区划编码无效：" + code);
            }
        }
        if (intervalMinMs < 0 || intervalMaxMs < intervalMinMs || timeoutMs < 1
                || maxAttachmentsPerPage < 1 || maxAttachmentBytes < 1) {
            throw new IllegalArgumentException("北京个人服务配置参数无效");
        }
    }
}

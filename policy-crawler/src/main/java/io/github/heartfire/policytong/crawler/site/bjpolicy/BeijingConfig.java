package io.github.heartfire.policytong.crawler.site.bjpolicy;

/** 北京站点适配配置；默认值来自 bjpolicy 旧实现（域名/间隔/超时）。 */
public record BeijingConfig(String listUrl, String allowedHost, long intervalMinMs, long intervalMaxMs,
                            long timeoutMs, int maxAttachmentsPerPage, long maxAttachmentBytes) {
    public static BeijingConfig defaults() {
        return new BeijingConfig("https://www.beijing.gov.cn/zhengce/ztfl/list", "www.beijing.gov.cn",
                200, 500, 60_000, 20, 100_000_000L);
    }

    public BeijingConfig {
        if (listUrl == null || listUrl.isBlank() || allowedHost == null || allowedHost.isBlank()) {
            throw new IllegalArgumentException("北京站点配置缺少列表地址或允许域名");
        }
        if (intervalMinMs < 0 || intervalMaxMs < intervalMinMs || timeoutMs < 1
                || maxAttachmentsPerPage < 1 || maxAttachmentBytes < 1) {
            throw new IllegalArgumentException("北京站点配置参数无效");
        }
    }
}

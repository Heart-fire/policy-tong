package io.github.heartfire.policytong.crawler.site.bjpersonal;

import java.util.List;
import java.util.Set;

/** 北京个人服务站点配置：默认只抓「就业」栏目，可通过配置调整栏目与限速。 */
public record BjPersonalConfig(String listUrl, String apiBaseUrl, Set<String> allowedHosts, List<String> categories,
                               long intervalMinMs, long intervalMaxMs, long timeoutMs) {
    public static BjPersonalConfig defaults() {
        return new BjPersonalConfig(
                "https://banshi.beijing.gov.cn/subject/minshengfuwu/minshengfuwu.html",
                "https://www.beijing.gov.cn/so/bjzwfw_window/seek-app-api/",
                Set.of("banshi.beijing.gov.cn", "www.beijing.gov.cn"),
                List.of("就业"), 200, 500, 60_000);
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
        if (intervalMinMs < 0 || intervalMaxMs < intervalMinMs || timeoutMs < 1) {
            throw new IllegalArgumentException("北京个人服务配置参数无效");
        }
    }
}

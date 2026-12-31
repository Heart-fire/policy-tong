package io.github.heartfire.policytong.crawler.config;

import io.github.heartfire.policytong.crawler.http.HttpTransport;
import io.github.heartfire.policytong.crawler.http.JdkHttpTransport;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

import java.net.ProxySelector;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.Set;

/** 按站点装配 HTTP 传输，共用客户端配置和代理选择入口。 */
@Component
public class CrawlHttpTransportFactory {
    private final CrawlResourceSettings resourceSettings;
    private final ObjectProvider<ProxySelector> proxySelectors;

    public CrawlHttpTransportFactory(CrawlResourceSettings resourceSettings,
                                     ObjectProvider<ProxySelector> proxySelectors) {
        this.resourceSettings = resourceSettings;
        this.proxySelectors = proxySelectors;
    }

    public HttpTransport create(Set<String> allowedHosts, long timeoutMs) {
        HttpClient.Builder builder = HttpClient.newBuilder()
                .connectTimeout(Duration.ofMillis(timeoutMs))
                .followRedirects(HttpClient.Redirect.NORMAL);
        ProxySelector proxySelector = proxySelectors.getIfAvailable();
        if (proxySelector != null) {
            builder.proxy(proxySelector);
        }
        return new JdkHttpTransport(allowedHosts, timeoutMs, builder.build(),
                resourceSettings::requestIntervalMs, resourceSettings::requestIntervalMs);
    }
}

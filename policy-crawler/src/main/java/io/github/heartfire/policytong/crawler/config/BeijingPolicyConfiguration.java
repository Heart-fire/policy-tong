package io.github.heartfire.policytong.crawler.config;

import io.github.heartfire.policytong.crawler.http.HttpTransport;
import io.github.heartfire.policytong.crawler.site.bjpolicy.BeijingConfig;
import io.github.heartfire.policytong.crawler.site.bjpolicy.BeijingPolicyAdapter;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.Set;

@Configuration
public class BeijingPolicyConfiguration {
    @Bean
    BeijingConfig beijingConfig(
            @Value("${crawler.bjpolicy.list-url:https://www.beijing.gov.cn/zhengce/ztfl/list}") String listUrl,
            @Value("${crawler.bjpolicy.allowed-host:www.beijing.gov.cn}") String allowedHost,
            @Value("${crawler.bjpolicy.interval-min-ms:200}") long intervalMinMs,
            @Value("${crawler.bjpolicy.interval-max-ms:500}") long intervalMaxMs,
            @Value("${crawler.bjpolicy.timeout-ms:60000}") long timeoutMs,
            @Value("${crawler.bjpolicy.max-attachments-per-page:20}") int maxAttachmentsPerPage,
            @Value("${crawler.bjpolicy.max-attachment-bytes:100000000}") long maxAttachmentBytes) {
        return new BeijingConfig(listUrl, allowedHost, intervalMinMs, intervalMaxMs, timeoutMs,
                maxAttachmentsPerPage, maxAttachmentBytes);
    }

    @Bean
    HttpTransport beijingHttpTransport(BeijingConfig config, CrawlHttpTransportFactory transports) {
        return transports.create(Set.of(config.allowedHost()), config.timeoutMs());
    }

    @Bean
    BeijingPolicyAdapter beijingPolicyAdapter(BeijingConfig config, HttpTransport transport,
                                              CrawlResourceSettings resourceSettings) {
        return new BeijingPolicyAdapter(config, transport, resourceSettings::requestIntervalMs);
    }
}

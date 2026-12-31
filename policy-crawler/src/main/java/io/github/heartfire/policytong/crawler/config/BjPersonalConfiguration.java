package io.github.heartfire.policytong.crawler.config;

import io.github.heartfire.policytong.crawler.site.bjpersonal.BjPersonalAdapter;
import io.github.heartfire.policytong.crawler.site.bjpersonal.BjPersonalConfig;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;

/** 北京个人服务站点（bjpersonal）装配。 */
@Configuration
public class BjPersonalConfiguration {
    @Bean
    BjPersonalConfig bjPersonalConfig(
            @Value("${crawler.bjpersonal.list-url:https://banshi.beijing.gov.cn/subject/minshengfuwu/minshengfuwu.html}") String listUrl,
            @Value("${crawler.bjpersonal.api-base-url:https://www.beijing.gov.cn/so/bjzwfw_window/seek-app-api/}") String apiBaseUrl,
            @Value("${crawler.bjpersonal.allowed-hosts:banshi.beijing.gov.cn,www.beijing.gov.cn}") String allowedHosts,
            @Value("${crawler.bjpersonal.categories:就业}") String categories,
            @Value("${crawler.bjpersonal.district-codes:110108000000}") String districtCodes,
            @Value("${crawler.bjpersonal.interval-min-ms:200}") long intervalMinMs,
            @Value("${crawler.bjpersonal.interval-max-ms:500}") long intervalMaxMs,
            @Value("${crawler.bjpersonal.timeout-ms:60000}") long timeoutMs,
            @Value("${crawler.bjpersonal.max-attachments-per-page:20}") int maxAttachmentsPerPage,
            @Value("${crawler.bjpersonal.max-attachment-bytes:100000000}") long maxAttachmentBytes) {
        LinkedHashSet<String> hosts = new LinkedHashSet<>();
        for (String host : allowedHosts.split(",")) {
            if (!host.isBlank()) hosts.add(host.trim().toLowerCase(java.util.Locale.ROOT));
        }
        List<String> cats = Arrays.stream(categories.split("[,，]"))
                .map(String::trim).filter(s -> !s.isEmpty()).toList();
        List<String> districts = Arrays.stream(districtCodes.split("[,，]"))
                .map(String::trim).filter(s -> !s.isEmpty()).toList();
        return new BjPersonalConfig(listUrl, apiBaseUrl, hosts, cats, districts, intervalMinMs, intervalMaxMs, timeoutMs,
                maxAttachmentsPerPage, maxAttachmentBytes);
    }

    @Bean
    BjPersonalAdapter bjPersonalAdapter(BjPersonalConfig config, CrawlHttpTransportFactory transports) {
        var transport = transports.create(config.allowedHosts(), config.timeoutMs());
        return new BjPersonalAdapter(config, transport);
    }
}

package io.github.heartfire.policytong.crawler.config;

import io.github.heartfire.policytong.crawler.manifest.CrawlArtifacts;
import io.github.heartfire.policytong.crawler.manifest.CrawlManifestWriter;
import io.github.heartfire.policytong.crawler.storage.CrawlObjectStore;
import io.github.heartfire.policytong.crawler.storage.CrawlStores;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.io.IOException;

/** 对象存储配置：默认使用与原件存储相同的 MinIO 桶/前缀，可通过环境变量覆盖。 */
@Configuration
public class CrawlerStorageConfiguration {
    @Bean
    CrawlObjectStore crawlObjectStore(
            @Value("${crawler.storage.location:minio://policy-corpus/corpus}") String location,
            @Value("${crawler.storage.minio.endpoint:http://127.0.0.1:9000}") String endpoint,
            @Value("${crawler.storage.minio.access-key:policy_minio}") String accessKey,
            @Value("${crawler.storage.minio.secret-key:policy_minio_dev}") String secretKey) throws IOException {
        return CrawlStores.fromLocation(location, endpoint, accessKey, secretKey);
    }

    @Bean
    CrawlArtifacts crawlArtifacts(CrawlObjectStore store) {
        return new CrawlArtifacts(store);
    }

    @Bean
    CrawlManifestWriter crawlManifestWriter() {
        return new CrawlManifestWriter();
    }
}

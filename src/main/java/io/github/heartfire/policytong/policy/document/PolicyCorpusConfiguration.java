package io.github.heartfire.policytong.policy.document;

import io.github.heartfire.policytong.policy.ingestion.HtmlCorpusImporter;
import io.github.heartfire.policytong.policy.retrieval.CorpusVectorStore;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import javax.sql.DataSource;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

@Configuration
@ConditionalOnProperty(name = "policy.retrieval.store", havingValue = "pgvector")
public class PolicyCorpusConfiguration {
    @Bean
    PolicyCorpusRepository policyCorpusRepository(DataSource dataSource,
                                                  @Value("${policy.retrieval.query-timeout-seconds:15}") int queryTimeoutSeconds) {
        return new PolicyCorpusRepository(dataSource::getConnection, queryTimeoutSeconds);
    }

    @Bean
    PolicyCorpusRepository.Profile policyEmbeddingProfile(
            @Value("${policy.corpus.embedding.profile-id}") String id,
            @Value("${policy.corpus.embedding.provider}") String provider,
            @Value("${policy.corpus.embedding.model}") String model,
            @Value("${policy.corpus.embedding.revision}") String revision,
            @Value("${policy.corpus.embedding.dimensions}") int dimensions,
            @Value("${spring.ai.dashscope.embedding.options.model:}") String actualModel) {
        if (!model.equals(actualModel)) throw new IllegalArgumentException("资料库模型与DashScope实际配置不一致");
        return new PolicyCorpusRepository.Profile(id, provider, model, revision, dimensions, "title-text-v1");
    }

    @Bean("policyVectorStore")
    VectorStore corpusVectorStore(PolicyCorpusRepository repository, PolicyCorpusRepository.Profile profile,
                                  @Qualifier("dashscopeEmbeddingModel") EmbeddingModel model,
                                  @Value("${policy.retrieval.embedding-timeout-ms:6000}") long embeddingTimeoutMs) throws Exception {
        // 干净环境首次启动时自动建表与执行已登记迁移（幂等），避免未先运行 CLI init 导致启动失败。
        repository.initializeSchema();
        repository.ensureProfile(profile);
        return new CorpusVectorStore(repository, profile,
                CorpusVectorStore.timedEncoder(model::embed, embeddingTimeoutMs));
    }

    @Bean
    @ConditionalOnProperty(name = "policy.corpus.import.enabled", havingValue = "true")
    ApplicationRunner importCorpus(PolicyCorpusRepository repository, PolicyCorpusRepository.Profile profile,
                                  @Qualifier("dashscopeEmbeddingModel") EmbeddingModel model,
                                  @Value("${policy.corpus.import.dataset}") String dataset,
                                  @Value("${policy.corpus.import.manifest}") String manifest) {
        return args -> {
            var result = new HtmlCorpusImporter(repository).importManifest(Path.of(dataset), Path.of(manifest), profile, text -> {
                List<float[]> vectors = new ArrayList<>();
                for (int start = 0; start < text.size(); start += 8)
                    vectors.addAll(model.embed(text.subList(start, Math.min(start + 8, text.size()))));
                return vectors;
            });
            System.out.println(CorpusFiles.JSON.writeValueAsString(result));
        };
    }
}

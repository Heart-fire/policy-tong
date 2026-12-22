package io.github.heartfire.policytong.policy.kb;

import io.github.heartfire.policytong.policy.document.ObjectStore;
import io.github.heartfire.policytong.policy.document.PolicyCorpusRepository;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Configuration;

import javax.sql.DataSource;
import java.time.Duration;

/** 知识库仓储与授权服务的 Spring 装配；建表仍由 PolicyCorpusRepository.initializeSchema() 统一执行。 */
@Configuration
public class KnowledgeBaseConfiguration {
    @Bean
    KnowledgeBaseRepository knowledgeBaseRepository(DataSource dataSource) {
        return new KnowledgeBaseRepository(dataSource::getConnection);
    }

    @Bean
    KbAccessService kbAccessService(KnowledgeBaseRepository repository) {
        return new KbAccessService(repository);
    }

    @Bean
    DocumentTaskRepository documentTaskRepository(DataSource dataSource) {
        return new DocumentTaskRepository(dataSource::getConnection);
    }

    @Bean
    UserDocumentService userDocumentService(
            KbAccessService access,
            DocumentTaskRepository tasks,
            ObjectProvider<PolicyCorpusRepository> repositories,
            ObjectProvider<PolicyCorpusRepository.Profile> profiles,
            @Qualifier("dashscopeEmbeddingModel") ObjectProvider<EmbeddingModel> embeddingModels,
            @Qualifier("corpusObjectStore") ObjectProvider<ObjectStore> objectStores) {
        return new UserDocumentService(access, tasks, repositories.getIfAvailable(), profiles.getIfAvailable(),
                embeddingModels.getIfAvailable(), objectStores.getIfAvailable());
    }

    @Bean
    DocumentChunkRepository documentChunkRepository(DataSource dataSource) {
        return new DocumentChunkRepository(dataSource::getConnection);
    }

    @Bean
    QaMetricsRepository qaMetricsRepository(DataSource dataSource) {
        return new QaMetricsRepository(dataSource::getConnection);
    }

    @Bean
    AgentStepRepository agentStepRepository(DataSource dataSource) {
        return new AgentStepRepository(dataSource::getConnection);
    }

    @Bean
    ChunkManagementService chunkManagementService(
            KbAccessService access,
            DocumentChunkRepository chunks,
            ObjectProvider<PolicyCorpusRepository.Profile> profiles,
            @Qualifier("dashscopeEmbeddingModel") ObjectProvider<EmbeddingModel> embeddingModels) {
        return new ChunkManagementService(access, chunks, profiles.getIfAvailable(), embeddingModels.getIfAvailable());
    }

    @Bean(initMethod = "start", destroyMethod = "stop")
    DocumentUploadWorker documentUploadWorker(
            DocumentTaskRepository tasks,
            ObjectProvider<PolicyCorpusRepository> repositories,
            ObjectProvider<PolicyCorpusRepository.Profile> profiles,
            @Qualifier("dashscopeEmbeddingModel") ObjectProvider<EmbeddingModel> embeddingModels,
            @Qualifier("corpusObjectStore") ObjectProvider<ObjectStore> objectStores,
            @Value("${policy.upload.worker.enabled:true}") boolean enabled,
            @Value("${policy.upload.worker.interval-ms:3000}") long intervalMs,
            @Value("${policy.upload.worker.initial-delay-ms:3000}") long initialDelayMs,
            @Value("${policy.upload.worker.lease-seconds:300}") long leaseSeconds) {
        return new DocumentUploadWorker(tasks, repositories.getIfAvailable(), profiles.getIfAvailable(),
                embeddingModels.getIfAvailable(), objectStores.getIfAvailable(), enabled, intervalMs,
                initialDelayMs, Duration.ofSeconds(Math.max(30, leaseSeconds)));
    }
}

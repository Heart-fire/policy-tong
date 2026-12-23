package io.github.heartfire.policytong.policy.document;

import io.github.heartfire.policytong.app.PolicyApp;
import io.github.heartfire.policytong.policy.ingestion.HtmlCorpusImporter;
import io.github.heartfire.policytong.policy.ingestion.IngestTaskRepository;
import io.github.heartfire.policytong.policy.ingestion.OfficialCorpusFetcher;
import io.github.heartfire.policytong.policy.retrieval.CorpusVectorStore;
import io.github.heartfire.policytong.policy.retrieval.PolicyEvidenceService;
import io.github.heartfire.policytong.policy.retrieval.QuickAnswerQueryRewriter;
import io.github.heartfire.policytong.rag.QueryRewriter;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.ai.chat.memory.MessageWindowChatMemory;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.SearchRequest;
import reactor.core.publisher.Flux;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/** 真实PG配合合成政策和三维测试向量，不测语义效果。 */
@EnabledIfEnvironmentVariable(named = "POLICY_INGEST_TEST_DB", matches = "true")
class PolicyCorpusIntegrationTest {
    private static QuickAnswerQueryRewriter quickRewriter() {
        var rewriter = mock(QuickAnswerQueryRewriter.class);
        when(rewriter.rewrite(anyString(), anyList())).thenAnswer(invocation ->
                new QuickAnswerQueryRewriter.Result(invocation.getArgument(0), false, 0, "ok", "qwen3.7-flash"));
        return rewriter;
    }

    private static IngestTaskRepository.Connections connections;
    private static PolicyCorpusRepository repository;
    private static final PolicyCorpusRepository.Profile PROFILE = new PolicyCorpusRepository.Profile(
            "synthetic-3d-v1", "test", "fixed-vector", "test-v1", 3, "title-text-v1");
    private static final String URL = "https://rsj.beijing.gov.cn/__synthetic__/guide.html";
    @TempDir Path root;

    @BeforeAll static void initialize() throws Exception {
        String port = System.getenv().getOrDefault("POLICY_INGEST_DB_PORT", "55432");
        if (!port.matches("[0-9]{1,5}")) throw new IllegalArgumentException("本机测试端口无效");
        connections = () -> DriverManager.getConnection("jdbc:postgresql://127.0.0.1:" + port + "/policy_agent_local_test",
                "policy_dev", System.getenv().getOrDefault("POLICY_INGEST_DB_PASSWORD", "policy_local_dev"));
        repository = new PolicyCorpusRepository(connections);
        repository.initializeSchema();
    }

    @BeforeEach void clearDedicatedSchemaData() throws Exception {
        try (var connection = connections.open(); var statement = connection.createStatement()) {
            statement.execute("TRUNCATE policy_corpus.t_kb_document_task,policy_corpus.t_policy_chunk_revision,policy_corpus.t_policy_attachment,policy_corpus.t_document_index,policy_corpus.t_policy_embedding,policy_corpus.t_policy_chunk,"
                    + "policy_corpus.t_source_capture,policy_corpus.t_policy_version,policy_corpus.t_policy_document,policy_corpus.t_policy_metadata_snapshot,policy_corpus.t_embedding_profile");
        }
    }

    private Path manifest(String batch, String date, String body) throws Exception {
        Files.createDirectories(root);
        byte[] raw = ("<meta charset='utf-8'><title>合成办事指南</title><article><p>" + body + "</p></article>").getBytes(StandardCharsets.UTF_8);
        String key = CorpusFiles.saveRaw(root, raw, true);
        var entry = CorpusFiles.JSON.createObjectNode().put("schema_version", "1.0").put("source_id", "synthetic-source")
                .put("batch_id", batch).put("external_id", "guide-one").put("url", URL).put("content_type", "text/html")
                .put("fetched_at", date).put("http_status", 200).put("raw_path", key).put("raw_sha256", CorpusFiles.hash(raw))
                .put("raw_bytes", raw.length).put("content_selector", "article")
                .put("document_no", "京测〔2026〕1号").put("region", "北京市").put("category", "通知")
                .put("written_time", "2026-12-01").put("publish_time", "2026-12-02")
                .put("implementation_date", "2026-12-10").put("abolition_date", "2027-12-31")
                .put("validity_status", "VALID").put("validity_raw", "现行有效");
        entry.putArray("issuing_organs").add("合成市人力资源和社会保障局").add("合成市财政局");
        Path path = root.resolve(batch + ".jsonl");
        Files.writeString(path, entry.toString() + "\n");
        return path;
    }

    private void index(Path manifest) throws Exception {
        new HtmlCorpusImporter(repository).importManifest(root, manifest, PROFILE,
                text -> text.stream().map(t -> new float[]{1, 0, 0}).toList());
    }

    private List<Document> query() throws Exception { return repository.search(PROFILE, new float[]{1, 0, 0}, 5, 0.6); }
    private long count(String table) throws Exception {
        try (var connection = connections.open(); var statement = connection.createStatement();
             var result = statement.executeQuery("SELECT count(*) FROM policy_corpus." + table)) {
            result.next(); return result.getLong(1);
        }
    }

    @Test void repeatedImportsAndNewObservationsDoNotDuplicateDocumentsVersionsOrVectors() throws Exception {
        String body = "这是一份合成测试指南，不是真实政策。申请人需准备示例材料甲并核对正式来源。";
        Path first = manifest("first", "2026-11-28T10:00:00+08:00", body);
        index(first); index(first);
        index(manifest("again", "2026-11-29T10:00:00+08:00", body));
        assertEquals(1, count("t_policy_document")); assertEquals(1, count("t_policy_version"));
        assertEquals(2, count("t_source_capture")); assertEquals(1, count("t_policy_embedding"));
        assertEquals(1, count("t_policy_metadata_snapshot"));
        assertEquals(1, query().size());
        assertTrue(query().getFirst().getMetadata().containsKey("raw_sha256"));
        repository.initializeSchema();
    }

    @Test void changedContentPublishesNewVersionAndLateOldBatchCannotReplaceIt() throws Exception {
        index(manifest("new", "2026-11-29T10:00:00+08:00", "合成新版指南，不是真实政策。新增示例材料乙，材料要求应以正式办事指南为准。"));
        index(manifest("old", "2026-11-28T10:00:00+08:00", "合成旧版指南，不是真实政策。只要求示例材料甲，测试旧批次晚到时的发布保护。"));
        assertEquals(2, count("t_policy_version"));
        assertTrue(query().getFirst().getText().contains("材料乙"));
        assertEquals(1, count("t_document_index"));
    }

    @Test void modelFailureDoesNotPublishPartialDataOrHidePreviousVersion() throws Exception {
        index(manifest("old", "2026-11-28T10:00:00+08:00", "合成旧指南，不是真实政策。原有示例材料甲用于验证已发布索引不会被失败任务覆盖。"));
        Path next = manifest("next", "2026-11-29T10:00:00+08:00", "合成新指南，不是真实政策。新材料乙只用于测试模型故障与已发布数据的隔离。" );
        assertThrows(IllegalStateException.class, () -> new HtmlCorpusImporter(repository).importManifest(root, next, PROFILE,
                text -> { throw new IllegalStateException("合成模型故障"); }));
        assertEquals(2, count("t_policy_version"));
        assertTrue(query().getFirst().getText().contains("材料甲"));
    }

    @Test void wrongDimensionsAndChangedProfileAreRejectedWithoutPublishing() throws Exception {
        Path manifest = manifest("dimension", "2026-11-29T10:00:00+08:00", "合成测试资料，不是真实政策。用于验证模型维度变化不能进入旧向量空间并参与检索。" );
        assertThrows(IllegalArgumentException.class, () -> new HtmlCorpusImporter(repository).importManifest(root, manifest, PROFILE,
                text -> text.stream().map(t -> new float[]{1, 0}).toList()));
        assertEquals(1, count("t_policy_version"));
        assertEquals(0, count("t_document_index"));
        repository.ensureProfile(PROFILE);
        assertThrows(IllegalArgumentException.class, () -> repository.ensureProfile(new PolicyCorpusRepository.Profile(
                PROFILE.id(), "test", "another-model", "test-v1", 3, "title-text-v1")));
        assertThrows(IllegalArgumentException.class, () -> PolicyCorpusRepository.vectorLiteral(new float[]{0, 0, 0}, 3));
        assertThrows(IllegalArgumentException.class, () -> PolicyCorpusRepository.vectorLiteral(new float[]{1, Float.NaN, 0}, 3));
    }

    @Test void changedCaptureInputCannotSilentlyRewriteEvidence() throws Exception {
        Path manifest = manifest("same", "2026-11-29T10:00:00+08:00", "合成测试资料，不是真实政策。此处用于验证原始抓取记录不可被同键不同内容静默修改。" );
        index(manifest);
        var entry = CorpusFiles.JSON.readTree(Files.readString(manifest));
        ((com.fasterxml.jackson.databind.node.ObjectNode) entry).put("issuer_raw", "改写后的机关");
        Files.writeString(manifest, entry.toString() + "\n");
        assertThrows(IllegalArgumentException.class, () -> index(manifest));
        assertEquals(1, count("t_source_capture"));
    }

    @Test void pdfAndFetchFailuresAreRegisteredButNeverClaimedAsIndexed() throws Exception {
        var plan = new OfficialCorpusFetcher.Plan("synthetic-source", "mixed", List.of("rsj.beijing.gov.cn"),
                List.of(new OfficialCorpusFetcher.Target(URL, null, null),
                        new OfficialCorpusFetcher.Target("https://rsj.beijing.gov.cn/__synthetic__/missing", null, null)));
        Path manifest = new OfficialCorpusFetcher((uri, limit) -> uri.getPath().endsWith("missing")
                ? new OfficialCorpusFetcher.Response(404, "text/plain", null, "缺失".getBytes(StandardCharsets.UTF_8))
                : new OfficialCorpusFetcher.Response(200, "application/pdf", null, "%PDF-合成待解析文件".getBytes(StandardCharsets.UTF_8)), 0).fetch(plan, root);
        var result = new HtmlCorpusImporter(repository).importManifest(root, manifest, null, null);
        assertEquals(List.of("DEFERRED", "FETCH_FAILED"), result.stream().map(HtmlCorpusImporter.Outcome::state).toList());
        assertEquals(2, count("t_source_capture")); assertEquals(0, count("t_document_index"));
    }

    @Test void parseOnlyImportCanLaterBeIndexedAndReadByANewRepositoryInstance() throws Exception {
        Path manifest = manifest("parse", "2026-11-29T10:00:00+08:00", "合成测试指南，不是真实政策。先不调用模型保存正文，再使用同一清单完成向量化和发布。" );
        new HtmlCorpusImporter(repository).importManifest(root, manifest, null, null);
        assertEquals(1, count("t_policy_version")); assertEquals(0, count("t_document_index"));
        index(manifest);
        var restarted = new PolicyCorpusRepository(connections);
        assertEquals(1, restarted.search(PROFILE, new float[]{1, 0, 0}, 5, 0.6).size());
    }

    @Test void imageOnlyInterpretationIsDeferredWithoutCallingEmbedding() throws Exception {
        var plan = new OfficialCorpusFetcher.Plan("synthetic-source", "image-only", List.of("rsj.beijing.gov.cn"),
                List.of(new OfficialCorpusFetcher.Target(URL, null, "article")));
        Path manifest = new OfficialCorpusFetcher((uri, limit) -> uri.getPath().endsWith("picture.webp")
                ? new OfficialCorpusFetcher.Response(200, "image/webp", null, "合成图片".getBytes(StandardCharsets.UTF_8))
                : new OfficialCorpusFetcher.Response(200, "text/html", null,
                "<article><img src='picture.webp'></article>".getBytes(StandardCharsets.UTF_8)), 0).fetch(plan, root);
        var result = new HtmlCorpusImporter(repository).importManifest(root, manifest, PROFILE,
                text -> { fail("纯图片不应调用Embedding"); return List.of(); });
        assertEquals("DEFERRED", result.getFirst().state());
        assertEquals(1, count("t_source_capture"));
        assertEquals(0, count("t_policy_version"));
        assertEquals(0, count("t_document_index"));
    }

    @Test void persistentRetrievalFeedsTheRealQuestionAnswerChainWithSourceEvents() throws Exception {
        index(manifest("answer", "2026-11-29T10:00:00+08:00", "合成测试指南，不是真实政策。示例申请材料为甲表，此内容只用于验证证据传递链路。"));
        var store = new CorpusVectorStore(repository, PROFILE, text -> new float[]{1, 0, 0});
        var rewriter = mock(QueryRewriter.class); when(rewriter.doQueryRewrite("需要什么材料")).thenReturn("申请材料");
        ChatModel model = mock(ChatModel.class);
        when(model.stream(any(org.springframework.ai.chat.prompt.Prompt.class))).thenReturn(Flux.just(new ChatResponse(List.of(new Generation(new AssistantMessage("合成样本要求甲表 [E1]"))))));
        var app = new PolicyApp(model, MessageWindowChatMemory.builder().build(), new PolicyEvidenceService(store, rewriter, 5, 0.6), quickRewriter());
        var events = app.streamAnswer("北京市需要什么材料", "synthetic-answer", model).collectList().block();
        assertEquals("sources", events.getFirst().event());
        assertTrue(events.getLast().data().toString().contains("[E1]"));
        assertTrue(events.getFirst().data().toString().contains("rawSha256"));
        verify(model).stream(any(org.springframework.ai.chat.prompt.Prompt.class));
        assertThrows(IllegalArgumentException.class, () -> store.similaritySearch(SearchRequest.builder().query("材料").filterExpression("region == '110000'").build()));
    }

    @Test void pgConfigurationSelectsPersistentStoreWithoutLoadingLegacyDocumentsOrCallingModels() {
        var model = mock(org.springframework.ai.embedding.EmbeddingModel.class);
        var dataSource = new org.springframework.jdbc.datasource.DriverManagerDataSource();
        String port = System.getenv().getOrDefault("POLICY_INGEST_DB_PORT", "55432");
        dataSource.setUrl("jdbc:postgresql://127.0.0.1:" + port + "/policy_agent_local_test");
        dataSource.setUsername("policy_dev");
        dataSource.setPassword(System.getenv().getOrDefault("POLICY_INGEST_DB_PASSWORD", "policy_local_dev"));
        new org.springframework.boot.test.context.runner.ApplicationContextRunner()
                .withUserConfiguration(PolicyCorpusConfiguration.class)
                .withBean(javax.sql.DataSource.class, () -> dataSource)
                .withBean("dashscopeEmbeddingModel", org.springframework.ai.embedding.EmbeddingModel.class, () -> model)
                .withPropertyValues("policy.retrieval.store=pgvector", "policy.corpus.embedding.profile-id=synthetic-config",
                        "policy.corpus.embedding.provider=dashscope", "policy.corpus.embedding.model=synthetic-embedding",
                        "policy.corpus.embedding.revision=test-v1", "policy.corpus.embedding.dimensions=3",
                        "spring.ai.dashscope.embedding.options.model=synthetic-embedding")
                .run(context -> {
                    assertNull(context.getStartupFailure());
                    assertInstanceOf(CorpusVectorStore.class, context.getBean("policyVectorStore"));
                    assertTrue(context.getBeansOfType(org.springframework.boot.ApplicationRunner.class).isEmpty());
                    verifyNoInteractions(model);
                });
    }

    @Test void keywordRetrievalFindsTransitionBelowVectorThresholdAndExpandsOnlyItsPublishedArticle() throws Exception {
        Path manifest = manifest("hybrid", "2026-12-14T10:00:00+08:00",
                "第五条 线下申领：</p><p>应提交示例材料甲。</p><p>第十三条 旧办法废止，原享受期未满继续至期满。");
        index(manifest);
        var store = new CorpusVectorStore(repository, PROFILE, text -> new float[]{0, 1, 0});
        assertTrue(store.similaritySearch(SearchRequest.builder().query("旧办法").topK(3).similarityThreshold(0.6).build()).isEmpty());
        var documents = store.hybridSearch("旧办法还能继续领取吗", SearchRequest.builder().query("旧办法").topK(3).similarityThreshold(0.6).build());
        assertTrue(documents.stream().anyMatch(document -> document.getText().contains("原享受期未满")));
        var material = repository.searchKeywords(PROFILE, new String[]{"第五条"}, 1);
        var expanded = repository.expandSections(PROFILE, material, 12);
        assertTrue(expanded.stream().anyMatch(document -> document.getText().contains("示例材料甲")));
        assertFalse(expanded.stream().anyMatch(document -> document.getText().contains("第十三条")));
        index(manifest("hybrid-new", "2026-12-15T10:00:00+08:00", "新版本已替换旧内容，此处仅用于验证发布指针隔离。"));
        assertTrue(repository.searchKeywords(PROFILE, new String[]{"原享受期未满"}, 3).isEmpty());
    }

    @Test void keywordRankingWeightsRareTermsAndIsDeterministic() throws Exception {
        StringBuilder body = new StringBuilder();
        for (int i = 0; i < 6; i++) {
            if (i > 0) body.append("</p><p>");
            body.append("合成规则段落").append(i).append("：本条仅用于构造高频词。");
        }
        body.append("</p><p>合成特例：仅此短片段出现独有词。");
        index(manifest("rare", "2026-12-14T10:00:00+08:00", body.toString()));
        var first = repository.searchKeywords(PROFILE, new String[]{"规则", "特例"}, 5);
        var second = repository.searchKeywords(PROFILE, new String[]{"规则", "特例"}, 5);
        assertEquals(first.stream().map(Document::getId).toList(), second.stream().map(Document::getId).toList());
        assertFalse(first.isEmpty());
        assertTrue(first.getFirst().getText().contains("特例"));
    }

    @Test void documentBoundaryChunksAreAddedOnlyForBoundaryIntent() throws Exception {
        Path manifest = manifest("boundary", "2026-12-14T10:00:00+08:00",
                "第一条 合成规则说明甲。</p><p>第二条 合成规则说明乙，内容稍长。</p><p>海淀区人力资源和社会保障局办公室 2025年1月2日印发。");
        index(manifest);
        var store = new CorpusVectorStore(repository, PROFILE, text -> new float[]{0, 1, 0});
        var withoutIntent = store.hybridSearch("合成规则是什么", SearchRequest.builder().query("合成规则").topK(3).similarityThreshold(0.6).build());
        assertFalse(withoutIntent.stream().anyMatch(document -> document.getText().contains("2025年1月2日印发")));
        var withIntent = store.hybridSearch("合成规则的版记是什么", SearchRequest.builder().query("版记").topK(3).similarityThreshold(0.6).build());
        assertTrue(withIntent.stream().anyMatch(document -> document.getText().contains("2025年1月2日印发")));
        var clauseOnly = repository.searchKeywords(PROFILE, new String[]{"第一条"}, 3);
        var expandedClause = repository.expandSections(PROFILE, clauseOnly, 12);
        assertFalse(expandedClause.stream().anyMatch(document -> document.getText().contains("2025年1月2日印发")));
    }

    @Test void clauseReferencingPriorArticlePullsInTheDefiningArticle() throws Exception {
        index(manifest("reference", "2026-12-14T10:00:00+08:00",
                "第二条 合成对象为甲类人员。</p><p>第三条 上述人员符合下列条件的，可以申请补贴。</p><p>第四条 其他无关内容。"));
        var third = repository.searchKeywords(PROFILE, new String[]{"上述人员"}, 1);
        assertEquals(1, third.size());
        var expanded = repository.expandSections(PROFILE, third, 12);
        assertTrue(expanded.stream().anyMatch(document -> document.getText().contains("合成对象为甲类人员")));
        assertFalse(expanded.stream().anyMatch(document -> document.getText().contains("其他无关内容")));
    }

    @Test void metadataOnlyChangePublishesNewSnapshotWithoutNewVersionOrEmbeddingCall() throws Exception {
        String body = "合成测试指南，不是真实政策。用于验证正文不变仅元数据变更时的快照发布与旧快照追溯。";
        index(manifest("meta-v1", "2026-12-14T10:00:00+08:00", body));
        UUID oldVersionId = singleUuid("SELECT version_id FROM policy_corpus.t_document_index");
        UUID oldSnapshotId = singleUuid("SELECT metadata_id FROM policy_corpus.t_document_index");
        assertEquals(1, count("t_policy_version"));
        assertEquals(1, count("t_policy_metadata_snapshot"));
        assertEquals(1, count("t_policy_embedding"));

        Path changed = manifest("meta-v2", "2026-12-15T10:00:00+08:00", body);
        var entry = (com.fasterxml.jackson.databind.node.ObjectNode) CorpusFiles.JSON.readTree(Files.readString(changed));
        entry.put("abolition_date", "2026-12-31").put("validity_status", "INVALID").put("validity_raw", "已废止");
        Files.writeString(changed, entry.toString() + "\n");
        java.util.concurrent.atomic.AtomicInteger encoderCalls = new java.util.concurrent.atomic.AtomicInteger();
        new HtmlCorpusImporter(repository).importManifest(root, changed, PROFILE, text -> {
            encoderCalls.incrementAndGet();
            return text.stream().map(t -> new float[]{1, 0, 0}).toList();
        });
        assertEquals(0, encoderCalls.get());
        assertEquals(1, count("t_policy_version"));
        assertEquals(2, count("t_policy_metadata_snapshot"));
        assertEquals(oldVersionId, singleUuid("SELECT version_id FROM policy_corpus.t_document_index"));
        UUID newSnapshotId = singleUuid("SELECT metadata_id FROM policy_corpus.t_document_index");
        assertNotEquals(oldSnapshotId, newSnapshotId);

        var meta = query().getFirst().getMetadata();
        assertEquals("2026-12-31", meta.get("abolition_date"));
        assertEquals("INVALID", meta.get("validity_status"));
        assertEquals("已废止", meta.get("validity_raw"));
        var keywordDocs = repository.searchKeywords(PROFILE, new String[]{"合成测试指南"}, 3);
        assertFalse(keywordDocs.isEmpty());
        assertEquals("2026-12-31", keywordDocs.getFirst().getMetadata().get("abolition_date"));
        assertEquals("INVALID", keywordDocs.getFirst().getMetadata().get("validity_status"));
        var expanded = repository.expandSections(PROFILE, keywordDocs, 12);
        assertFalse(expanded.isEmpty());
        assertTrue(expanded.stream().allMatch(d -> "INVALID".equals(d.getMetadata().get("validity_status"))));
        var evidenceStore = new CorpusVectorStore(repository, PROFILE, text -> new float[]{1, 0, 0});
        var rewriter = mock(QueryRewriter.class);
        when(rewriter.doQueryRewrite(any())).thenAnswer(invocation -> invocation.getArgument(0));
        var bundle = new PolicyEvidenceService(evidenceStore, rewriter, 5, 0.6)
                .retrieve("合成测试指南", java.time.LocalDate.of(2027, 1, 1));
        assertFalse(bundle.evidence().isEmpty());
        assertEquals("2026-12-31", bundle.evidence().getFirst().abolitionDate());
        assertEquals("INVALID", bundle.evidence().getFirst().validityStatus());
        assertEquals("ABOLISHED", bundle.evidence().getFirst().effectiveStatus());

        try (var connection = connections.open();
             var snapshot = connection.prepareStatement(
                     "SELECT validity_status, abolition_date::text AS abolition FROM policy_corpus.t_policy_metadata_snapshot WHERE id=?");
             var version = connection.prepareStatement(
                     "SELECT validity_status, abolition_date::text AS abolition FROM policy_corpus.t_policy_version WHERE id=?")) {
            snapshot.setObject(1, oldSnapshotId);
            try (var result = snapshot.executeQuery()) {
                assertTrue(result.next());
                assertEquals("VALID", result.getString("validity_status"));
                assertEquals("2027-12-31", result.getString("abolition"));
            }
            version.setObject(1, oldVersionId);
            try (var result = version.executeQuery()) {
                assertTrue(result.next());
                assertEquals("VALID", result.getString("validity_status"));
                assertEquals("2027-12-31", result.getString("abolition"));
            }
        }

        // 同批重跑幂等：版本、快照、发布指针都不变。
        index(changed);
        assertEquals(1, count("t_policy_version"));
        assertEquals(2, count("t_policy_metadata_snapshot"));
        assertEquals(newSnapshotId, singleUuid("SELECT metadata_id FROM policy_corpus.t_document_index"));
        assertEquals(oldVersionId, singleUuid("SELECT version_id FROM policy_corpus.t_document_index"));

        // 旧批次晚到不能把发布指针回退到旧元数据。
        index(manifest("meta-v0", "2026-12-01T10:00:00+08:00", body));
        assertEquals(newSnapshotId, singleUuid("SELECT metadata_id FROM policy_corpus.t_document_index"));
        assertEquals("INVALID", query().getFirst().getMetadata().get("validity_status"));
        assertEquals("2026-12-31", query().getFirst().getMetadata().get("abolition_date"));

        var published = repository.verifyUpdatePublication("synthetic-source", "meta-v2", "guide-one");
        assertEquals(true, published.get("found"));
        assertEquals(true, published.get("indexed"));
        assertEquals(true, published.get("metadataMatches"));
        assertEquals("2026-12-31", published.get("abolitionDate"));
        assertEquals("INVALID", published.get("validityStatus"));
        var staleBatch = repository.verifyUpdatePublication("synthetic-source", "meta-v1", "guide-one");
        assertEquals(true, staleBatch.get("indexed"));
        assertEquals(false, staleBatch.get("metadataMatches"));
        var unknown = repository.verifyUpdatePublication("synthetic-source", "meta-v2", "missing-guide");
        assertEquals(false, unknown.get("found"));
        assertEquals(false, unknown.get("indexed"));
        assertEquals(false, unknown.get("metadataMatches"));
    }

    private UUID singleUuid(String sql) throws Exception {
        try (var connection = connections.open(); var statement = connection.createStatement();
             var result = statement.executeQuery(sql)) {
            assertTrue(result.next());
            return result.getObject(1, UUID.class);
        }
    }

    @Test void versionMetadataIsPersistedFromManifestEntry() throws Exception {
        index(manifest("metadata", "2026-12-14T10:00:00+08:00", "合成元数据测试正文，仅用于验证版本元数据落库。"));
        try (var connection = connections.open(); var statement = connection.prepareStatement("""
                SELECT document_no, issuing_organs::text AS organs, region, category,
                       written_date::text AS written, publish_date::text AS published,
                       implementation_date::text AS implementation, abolition_date::text AS abolition,
                       validity_status, validity_raw
                FROM policy_corpus.t_policy_version LIMIT 1
                """);
             var result = statement.executeQuery()) {
            assertTrue(result.next());
            assertEquals("京测〔2026〕1号", result.getString("document_no"));
            assertTrue(result.getString("organs").contains("合成市人力资源和社会保障局"));
            assertTrue(result.getString("organs").contains("合成市财政局"));
            assertEquals("北京市", result.getString("region"));
            assertEquals("通知", result.getString("category"));
            assertEquals("2026-12-01", result.getString("written"));
            assertEquals("2026-12-02", result.getString("published"));
            assertEquals("2026-12-10", result.getString("implementation"));
            assertEquals("2027-12-31", result.getString("abolition"));
            assertEquals("VALID", result.getString("validity_status"));
            assertEquals("现行有效", result.getString("validity_raw"));
        }
        var docs = query();
        assertFalse(docs.isEmpty());
        var meta = docs.getFirst().getMetadata();
        assertEquals("京测〔2026〕1号", meta.get("document_no"));
        assertEquals("VALID", meta.get("validity_status"));
        assertEquals("北京市", meta.get("region"));
        assertEquals("2026-12-10", meta.get("implementation_date"));
        assertTrue(String.valueOf(meta.get("issuing_organs")).contains("合成市人力资源和社会保障局"));
    }

    @Test void retrievalEvidenceMetadataFlowsIntoPromptContextAndSourceEvents() throws Exception {
        index(manifest("meta-flow", "2026-12-20T10:00:00+08:00", "合成元数据检索正文，用于验证元数据进入提示词与来源事件。"));
        var store = new CorpusVectorStore(repository, PROFILE, text -> new float[]{1, 0, 0});
        var rewriter = mock(QueryRewriter.class);
        when(rewriter.doQueryRewrite(any())).thenAnswer(invocation -> invocation.getArgument(0));
        var service = new PolicyEvidenceService(store, rewriter, 5, 0.6);
        var bundle = service.retrieve("合成元数据检索正文");
        assertFalse(bundle.evidence().isEmpty());
        var first = bundle.evidence().getFirst();
        assertEquals("京测〔2026〕1号", first.documentNo());
        assertEquals("合成市人力资源和社会保障局、合成市财政局", first.issuingOrgans());
        assertEquals("北京市", first.region());
        assertEquals("VALID", first.validityStatus());
        assertEquals("2026-12-10", first.implementationDate());
        String context = bundle.context();
        assertTrue(context.contains("文号 京测〔2026〕1号"));
        assertTrue(context.contains("发文机关 合成市人力资源和社会保障局、合成市财政局"));
        assertFalse(context.contains("来源清单标注的效力为"));
        assertFalse(context.contains("清单标注的效力"));

        ChatModel model = mock(ChatModel.class);
        when(model.stream(any(org.springframework.ai.chat.prompt.Prompt.class))).thenReturn(Flux.just(new ChatResponse(List.of(new Generation(new AssistantMessage("合成回答 [E1]"))))));
        var app = new PolicyApp(model, MessageWindowChatMemory.builder().build(), service, quickRewriter());
        var events = app.streamAnswer("北京市合成元数据检索正文", "meta-flow-chat", model).collectList().block();
        assertNotNull(events);
        String sourcesJson = String.valueOf(events.getFirst().data());
        assertTrue(sourcesJson.contains("documentNo=京测〔2026〕1号"));
        assertTrue(sourcesJson.contains("validityStatus=VALID"));
        verify(model).stream(any(org.springframework.ai.chat.prompt.Prompt.class));
    }

    @Test void neighborClauseExpansionAppliesOnlyToFundingOrConditionQuestions() throws Exception {
        String body = "第一条 合成资助条款甲。</p><p>第二条 相邻内容乙。</p><p>第三条 无关内容丙。";
        index(manifest("neighbor", "2026-12-14T10:00:00+08:00", body));
        var store = new CorpusVectorStore(repository, PROFILE, text -> new float[]{0, 1, 0});
        var withIntent = store.hybridSearch("第一条 合成资助条款",
                SearchRequest.builder().query("第一条 合成资助条款").topK(3).similarityThreshold(0.6).build());
        assertTrue(withIntent.stream().anyMatch(document -> document.getText().contains("相邻内容乙")));
        var withoutIntent = store.hybridSearch("第一条 合成条款",
                SearchRequest.builder().query("第一条 合成条款").topK(3).similarityThreshold(0.6).build());
        assertFalse(withoutIntent.stream().anyMatch(document -> document.getText().contains("相邻内容乙")));
    }
}

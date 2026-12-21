package io.github.heartfire.policytong.policy.kb;

import io.github.heartfire.policytong.policy.document.ObjectStore;
import io.github.heartfire.policytong.policy.document.ObjectStores;
import io.github.heartfire.policytong.policy.document.PolicyCorpusRepository;
import io.github.heartfire.policytong.policy.ingestion.IngestTaskRepository;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.ai.embedding.EmbeddingModel;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 真实 PostgreSQL 验证文档详情、分块编辑/禁用/回滚、乐观锁与检索同步。 */
@EnabledIfEnvironmentVariable(named = "POLICY_INGEST_TEST_DB", matches = "true")
class DocumentChunkIntegrationTest {
    private static final PolicyCorpusRepository.Profile PROFILE = new PolicyCorpusRepository.Profile(
            "chunk-synthetic-3d-v1", "test", "fixed-vector", "test-v1", 3, "title-text-v1");
    private static IngestTaskRepository.Connections connections;
    private static PolicyCorpusRepository corpus;
    private static KnowledgeBaseRepository kbRepository;
    private static KbAccessService access;
    private static DocumentTaskRepository tasks;
    private static UserDocumentService uploads;
    private static DocumentUploadWorker worker;
    private static ChunkManagementService chunkService;
    private static final UUID ALICE = UUID.fromString("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa");
    private static final UUID BOB = UUID.fromString("bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb");

    @TempDir
    static Path rawStoreDir;

    @BeforeAll
    static void initialize() throws Exception {
        String port = System.getenv().getOrDefault("POLICY_INGEST_DB_PORT", "55432");
        connections = () -> DriverManager.getConnection("jdbc:postgresql://127.0.0.1:" + port + "/policy_agent_local_test",
                "policy_dev", System.getenv().getOrDefault("POLICY_INGEST_DB_PASSWORD", "policy_local_dev"));
        corpus = new PolicyCorpusRepository(connections);
        corpus.initializeSchema();
        kbRepository = new KnowledgeBaseRepository(connections);
        access = new KbAccessService(kbRepository);
        tasks = new DocumentTaskRepository(connections);
        @SuppressWarnings("unchecked")
        EmbeddingModel model = mock(EmbeddingModel.class);
        when(model.embed(anyList())).thenAnswer(invocation -> {
            List<String> texts = invocation.getArgument(0);
            return texts.stream().map(text -> new float[]{1, 0, 0}).toList();
        });
        ObjectStore store = ObjectStores.fromLocation(rawStoreDir.toString());
        uploads = new UserDocumentService(access, tasks, corpus, PROFILE, model, store);
        worker = new DocumentUploadWorker(tasks, corpus, PROFILE, model, store, false, 1000, 0, Duration.ofSeconds(60));
        chunkService = new ChunkManagementService(access, new DocumentChunkRepository(connections), PROFILE, model);
    }

    @BeforeEach
    void reset() throws Exception {
        try (Connection connection = connections.open(); Statement statement = connection.createStatement()) {
            statement.execute("TRUNCATE policy_corpus.t_kb_document_task,policy_corpus.t_policy_chunk_revision,policy_corpus.t_policy_attachment,policy_corpus.t_document_index,"
                    + "policy_corpus.t_policy_embedding,policy_corpus.t_policy_chunk_revision,"
                    + "policy_corpus.t_policy_chunk,"
                    + "policy_corpus.t_source_capture,policy_corpus.t_policy_version,"
                    + "policy_corpus.t_kb_document_task,"
                    + "policy_corpus.t_policy_document,policy_corpus.t_policy_metadata_snapshot,"
                    + "policy_corpus.t_embedding_profile");
            statement.execute("DELETE FROM policy_corpus.t_knowledge_base_member");
            statement.execute("DELETE FROM policy_corpus.t_knowledge_base WHERE is_default=FALSE");
        }
        corpus.ensureProfile(PROFILE);
    }

    @Test
    void detailChunkEditDisableAndRevertStayInSyncWithRetrieval() throws Exception {
        var owner = KbAccessService.Caller.user(ALICE, false);
        KnowledgeBase kb = access.create(owner, "团队资料", "", KnowledgeBase.Visibility.PRIVATE);
        var uploaded = uploads.upload(owner, kb.id(), "制度.txt", "团队制度",
                "第一条 原始报销关键词内容。\n\n第二条 其他说明。".getBytes(StandardCharsets.UTF_8));
        assertTrue(worker.processOnce());
        UUID docId = UUID.fromString(uploaded.get("documentId").toString());

        Map<String, Object> detail = chunkService.documentDetail(owner, kb.id(), docId);
        assertEquals("COMPLETED", detail.get("status"));
        assertEquals(Boolean.TRUE, detail.get("editable"));
        assertEquals(1L, ((Number) detail.get("chunkCount")).longValue());

        Map<String, Object> page = chunkService.listChunks(owner, kb.id(), docId, 1, 50);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> chunks = (List<Map<String, Object>>) page.get("items");
        assertEquals(1, chunks.size());
        String chunkIdStr = chunks.getFirst().get("id").toString();
        UUID chunkId = UUID.fromString(chunkIdStr);
        assertEquals("READY", chunks.getFirst().get("indexStatus"));
        assertEquals(Boolean.TRUE, chunks.getFirst().get("isEnabled"));

        // 编辑内容：revision 0 -> 1，保存旧版本，关键词检索跟随更新
        Map<String, Object> edited = chunkService.updateChunk(owner, kb.id(), docId, chunkId,
                "第一条 更新后的补贴关键词内容。\n\n第二条 其他说明。", null, 0, "修改第一条");
        assertEquals(1, ((Number) edited.get("contentRevision")).intValue());
        assertEquals("READY", edited.get("indexStatus"));
        assertEquals(1, corpus.searchKeywords(PROFILE, new String[]{"补贴关键词"}, 10, new KbScope(List.of(kb.id()))).size());
        assertTrue(corpus.searchKeywords(PROFILE, new String[]{"原始报销"}, 10, new KbScope(List.of(kb.id()))).isEmpty());

        var revisions = chunkService.revisions(owner, kb.id(), docId, chunkId);
        assertEquals(1, revisions.size());
        assertEquals(0, revisions.getFirst().revision());
        assertTrue(revisions.getFirst().text().contains("原始报销"));

        // 乐观锁冲突
        KbException conflict = assertThrows(KbException.class, () -> chunkService.updateChunk(owner, kb.id(), docId,
                chunkId, "过期编辑", null, 0, null));
        assertEquals(409, conflict.status());

        // 禁用分块后不再参与检索
        Map<String, Object> disabled = chunkService.updateChunk(owner, kb.id(), docId, chunkId, null, false, 1, "暂时禁用");
        assertEquals(Boolean.FALSE, disabled.get("isEnabled"));
        assertEquals("READY", disabled.get("indexStatus"));
        assertTrue(corpus.searchKeywords(PROFILE, new String[]{"补贴关键词"}, 10, new KbScope(List.of(kb.id()))).isEmpty());
        assertEquals(0L, ((Number) chunkService.documentDetail(owner, kb.id(), docId).get("enabledChunkCount")).longValue());

        // 回滚到 r0（原始内容），产生新修订并重新可检索
        Map<String, Object> reverted = chunkService.revertChunk(owner, kb.id(), docId, chunkId, 0, 2);
        assertEquals(3, ((Number) reverted.get("contentRevision")).intValue());
        assertEquals(Boolean.TRUE, reverted.get("isEnabled"));
        assertEquals("READY", reverted.get("indexStatus"));
        assertTrue(corpus.searchKeywords(PROFILE, new String[]{"原始报销"}, 10, new KbScope(List.of(kb.id()))).size() == 1);
        assertEquals(3, chunkService.revisions(owner, kb.id(), docId, chunkId).size());

        KbException viewerDenied = assertThrows(KbException.class, () -> chunkService.updateChunk(
                KbAccessService.Caller.user(BOB, false), kb.id(), docId, chunkId, "无权限", null, 3, null));
        assertEquals(403, viewerDenied.status());
    }
}

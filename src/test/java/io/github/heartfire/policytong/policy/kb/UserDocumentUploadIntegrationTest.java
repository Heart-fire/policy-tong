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
import org.springframework.ai.document.Document;
import org.springframework.ai.embedding.EmbeddingModel;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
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

/** 真实 PostgreSQL 验证异步上传任务、状态机、重解析、取消、筛选与删除清理。 */
@EnabledIfEnvironmentVariable(named = "POLICY_INGEST_TEST_DB", matches = "true")
class UserDocumentUploadIntegrationTest {
    private static final PolicyCorpusRepository.Profile PROFILE = new PolicyCorpusRepository.Profile(
            "upload-synthetic-3d-v1", "test", "fixed-vector", "test-v1", 3, "title-text-v1");
    private static IngestTaskRepository.Connections connections;
    private static PolicyCorpusRepository corpus;
    private static KnowledgeBaseRepository kbRepository;
    private static KbAccessService access;
    private static DocumentTaskRepository tasks;
    private static UserDocumentService uploads;
    private static DocumentUploadWorker worker;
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
    }

    @BeforeEach
    void reset() throws Exception {
        try (Connection connection = connections.open(); Statement statement = connection.createStatement()) {
            statement.execute("TRUNCATE policy_corpus.t_kb_document_task,policy_corpus.t_policy_chunk_revision,policy_corpus.t_policy_attachment,policy_corpus.t_document_index,"
                    + "policy_corpus.t_policy_embedding,policy_corpus.t_policy_chunk,"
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
    void asyncUploadWorkerPublishesToTargetKnowledgeBaseAndIsIdempotent() throws Exception {
        var owner = KbAccessService.Caller.user(ALICE, false);
        KnowledgeBase kb = access.create(owner, "团队资料", "", KnowledgeBase.Visibility.PRIVATE);
        byte[] bytes = "第一条 团队报销需要发票原件。\n\n第二条 审批通过后十个工作日内到账。".getBytes(StandardCharsets.UTF_8);

        Map<String, Object> first = uploads.upload(owner, kb.id(), "报销制度.txt", "团队报销制度", bytes);
        assertEquals("PENDING", first.get("status"));
        assertEquals(Boolean.FALSE, first.get("duplicate"));
        assertNotNull(first.get("taskId"));
        var pendingList = kbRepository.documents(kb.id(), "", "updated", 1, 10, null, null, null, null, null, null);
        assertEquals(1L, pendingList.get("total"));
        @SuppressWarnings("unchecked")
        Map<String, Object> pendingItem = ((List<Map<String, Object>>) pendingList.get("items")).getFirst();
        assertEquals("PENDING", pendingItem.get("status"));
        assertEquals(Boolean.TRUE, pendingItem.get("editable"));
        assertNull(pendingItem.get("versionId"));

        assertTrue(worker.processOnce());
        var completedList = kbRepository.documents(kb.id(), "", "updated", 1, 10, "txt", "COMPLETED", "upload", "UNKNOWN", null, null);
        assertEquals(1L, completedList.get("total"));
        @SuppressWarnings("unchecked")
        Map<String, Object> completedItem = ((List<Map<String, Object>>) completedList.get("items")).getFirst();
        assertEquals("COMPLETED", completedItem.get("status"));
        assertEquals("团队报销制度", completedItem.get("title"));
        assertNotNull(completedItem.get("versionId"));

        @SuppressWarnings("unchecked")
        List<Document> scoped = corpus.search(PROFILE, new float[]{1, 0, 0}, 10, 0.0, new KbScope(List.of(kb.id())));
        assertEquals(1, scoped.size());
        assertEquals("团队报销制度", scoped.getFirst().getMetadata().get("title"));
        assertTrue(corpus.search(PROFILE, new float[]{1, 0, 0}, 10, 0.0, KbScope.defaultPolicy()).isEmpty());

        Map<String, Object> second = uploads.upload(owner, kb.id(), "报销制度-副本.txt", "重复上传", bytes);
        assertEquals(Boolean.TRUE, second.get("duplicate"));
        assertEquals("COMPLETED", second.get("status"));
        assertEquals(first.get("documentId"), second.get("documentId"));
        assertEquals(1L, kbRepository.documents(kb.id(), "", "updated", 1, 10, null, null, null, null, null, null).get("total"));

        // 重解析：同文档重新入队并重新发布
        var reparsed = uploads.reparse(owner, kb.id(), UUID.fromString(first.get("documentId").toString()));
        assertEquals("PENDING", reparsed.get("status"));
        assertEquals(1L, kbRepository.documents(kb.id(), "", "updated", 1, 10, null, "PENDING", null, null, null, null).get("total"));
        assertTrue(worker.processOnce());
        assertEquals(1L, kbRepository.documents(kb.id(), "", "updated", 1, 10, null, "COMPLETED", "upload", null, null, null).get("total"));

        KbException viewerDenied = assertThrows(KbException.class,
                () -> uploads.upload(KbAccessService.Caller.user(BOB, false), kb.id(), "x.txt", null, bytes));
        assertEquals(403, viewerDenied.status());
        KbException guestDenied = assertThrows(KbException.class,
                () -> uploads.upload(KbAccessService.Caller.guest(), kb.id(), "x.txt", null, bytes));
        assertEquals(401, guestDenied.status());
    }

    @Test
    void failedParseHonorsFailuresCancelAndDeleteLifecycle() throws Exception {
        var owner = KbAccessService.Caller.user(ALICE, false);
        KnowledgeBase kb = access.create(owner, "团队资料", "", KnowledgeBase.Visibility.PRIVATE);

        Map<String, Object> bad = uploads.upload(owner, kb.id(), "broken.pdf", null,
                "%PDF-1.4 this is not a valid pdf".getBytes(StandardCharsets.UTF_8));
        assertTrue(worker.processOnce());
        String badId = bad.get("documentId").toString();
        @SuppressWarnings("unchecked")
        Map<String, Object> failedItem = ((List<Map<String, Object>>) kbRepository
                .documents(kb.id(), "", "updated", 1, 10, null, "FAILED", null, null, null, null).get("items")).getFirst();
        assertEquals(badId, failedItem.get("documentId"));
        assertEquals("FAILED", failedItem.get("status"));
        assertFalse(String.valueOf(failedItem.get("errorMessage")).isBlank());

        Map<String, Object> good = uploads.upload(owner, kb.id(), "制度.txt", "团队制度",
                "第一条 团队制度正文。\n第二条 适用范围。".getBytes(StandardCharsets.UTF_8));
        String goodId = good.get("documentId").toString();
        var cancelled = uploads.cancel(owner, kb.id(), UUID.fromString(goodId));
        assertEquals("CANCELLED", cancelled.get("status"));
        assertFalse(worker.processOnce());
        var afterCancel = kbRepository.documents(kb.id(), "", "updated", 1, 10, null, "CANCELLED", null, null, null, null);
        assertEquals(1L, afterCancel.get("total"));

        var requeued = uploads.reparse(owner, kb.id(), UUID.fromString(goodId));
        assertEquals("PENDING", requeued.get("status"));
        assertTrue(worker.processOnce());
        assertEquals(1L, kbRepository.documents(kb.id(), "", "updated", 1, 10, null, "COMPLETED", "upload", null, null, null).get("total"));

        var deleted = uploads.deleteDocument(owner, kb.id(), UUID.fromString(goodId));
        assertEquals(Boolean.TRUE, deleted.get("deleted"));
        assertEquals(1L, kbRepository.documents(kb.id(), "", "updated", 1, 10, null, null, null, null, null, null).get("total"));

        var batch = uploads.batch(owner, kb.id(), "delete", List.of(UUID.fromString(badId)));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> succeeded = (List<Map<String, Object>>) batch.get("succeeded");
        assertEquals(1, succeeded.size());
        assertEquals(0L, kbRepository.documents(kb.id(), "", "updated", 1, 10, null, null, null, null, null, null).get("total"));
    }
}

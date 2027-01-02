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
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 真实 PostgreSQL 验证租约 fencing、原子发布/任务完成、取消保护、重试退避与历史补偿证据。 */
@EnabledIfEnvironmentVariable(named = "POLICY_INGEST_TEST_DB", matches = "true")
class DocumentUploadFencingIntegrationTest {
    private static final PolicyCorpusRepository.Profile PROFILE = new PolicyCorpusRepository.Profile(
            "fencing-synthetic-3d-v1", "test", "fixed-vector", "test-v1", 3, "title-text-v1");
    private static IngestTaskRepository.Connections connections;
    private static PolicyCorpusRepository corpus;
    private static DocumentTaskRepository tasks;
    private static UserDocumentService uploads;
    private static final UUID ALICE = UUID.fromString("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa");

    @TempDir
    static Path rawStoreDir;

    @BeforeAll
    static void initialize() throws Exception {
        String port = System.getenv().getOrDefault("POLICY_INGEST_DB_PORT", "55432");
        connections = () -> DriverManager.getConnection("jdbc:postgresql://127.0.0.1:" + port + "/policy_agent_local_test",
                "policy_dev", System.getenv().getOrDefault("POLICY_INGEST_DB_PASSWORD", "policy_local_dev"));
        corpus = new PolicyCorpusRepository(connections);
        corpus.initializeSchema();
        KnowledgeBaseRepository kbRepository = new KnowledgeBaseRepository(connections);
        KbAccessService access = new KbAccessService(kbRepository);
        tasks = new DocumentTaskRepository(connections);
        @SuppressWarnings("unchecked")
        EmbeddingModel model = mock(EmbeddingModel.class);
        when(model.embed(anyList())).thenAnswer(invocation -> {
            List<String> texts = invocation.getArgument(0);
            return texts.stream().map(text -> new float[]{1, 0, 0}).toList();
        });
        ObjectStore store = ObjectStores.fromLocation(rawStoreDir.toString());
        uploads = new UserDocumentService(access, tasks, corpus, PROFILE, model, store);
    }

    @BeforeEach
    void reset() throws Exception {
        try (Connection connection = connections.open(); Statement statement = connection.createStatement()) {
            statement.execute("TRUNCATE policy_corpus.t_kb_document_task,policy_corpus.t_policy_chunk_revision,"
                    + "policy_corpus.t_policy_attachment,policy_corpus.t_document_index,"
                    + "policy_corpus.t_policy_embedding,policy_corpus.t_policy_chunk,"
                    + "policy_corpus.t_source_capture,policy_corpus.t_policy_version,"
                    + "policy_corpus.t_policy_document,policy_corpus.t_policy_metadata_snapshot,"
                    + "policy_corpus.t_embedding_profile");
            statement.execute("DELETE FROM policy_corpus.t_knowledge_base_member");
            statement.execute("DELETE FROM policy_corpus.t_knowledge_base WHERE is_default=FALSE");
        }
        corpus.ensureProfile(PROFILE);
    }

    private KnowledgeBase newKb() throws Exception {
        return new KbAccessService(new KnowledgeBaseRepository(connections))
                .create(KbAccessService.Caller.user(ALICE, false), "fencing", "", KnowledgeBase.Visibility.PRIVATE);
    }

    private Map<String, Object> upload(KnowledgeBase kb, String name, String title, byte[] bytes) throws Exception {
        Map<String, Object> result = uploads.upload(KbAccessService.Caller.user(ALICE, false), kb.id(), name, title, bytes);
        assertEquals("PENDING", result.get("status"));
        return result;
    }

    private PolicyCorpusRepository.UploadedDocument publish(DocumentTaskRepository.Task task, String owner, int attempt,
                                                             KnowledgeBase kb, String fileName, String title, byte[] bytes)
            throws Exception {
        var parsed = UserDocumentService.parse(fileName, bytes, title);
        List<float[]> vectors = parsed.chunks().stream().map(block -> new float[]{1, 0, 0}).toList();
        var payload = task.payload();
        return corpus.saveUploadedDocument(task.id(), owner, attempt, kb.id(), fileName, payload.sha256(),
                parsed.title(), parsed.recipe(), parsed.chunks(), PROFILE, vectors, payload.datasetRoot(), payload.rawPath());
    }

    private static long scalar(String sql) throws Exception {
        try (Connection connection = connections.open(); Statement statement = connection.createStatement();
             ResultSet result = statement.executeQuery(sql)) {
            assertTrue(result.next());
            return result.getLong(1);
        }
    }

    private static String text(String sql) throws Exception {
        try (Connection connection = connections.open(); Statement statement = connection.createStatement();
             ResultSet result = statement.executeQuery(sql)) {
            return result.next() ? result.getString(1) : null;
        }
    }

    @Test
    void staleAttemptCannotPublishBeforeOrAfterTakeoverCompletes() throws Exception {
        KnowledgeBase kb = newKb();
        byte[] bytes = "第一条 租约接管测试正文。".getBytes(StandardCharsets.UTF_8);
        var uploaded = upload(kb, "lease.txt", "租约接管", bytes);
        UUID docId = UUID.fromString(uploaded.get("documentId").toString());
        var taskA = tasks.claimNext("owner-A", Duration.ofSeconds(30)).orElseThrow();
        assertEquals("READY", tasks.prepareExecution(taskA, "owner-A", PROFILE.id()));
        try (Connection connection = connections.open(); Statement statement = connection.createStatement()) {
            statement.executeUpdate("UPDATE policy_corpus.t_kb_document_task SET lease_until=clock_timestamp() - interval '1 second' WHERE id='" + taskA.id() + "'");
        }
        var taskB = tasks.claimNext("owner-B", Duration.ofSeconds(30)).orElseThrow();
        assertEquals(taskA.id(), taskB.id());
        assertEquals(2, taskB.attempts());
        assertEquals("READY", tasks.prepareExecution(taskB, "owner-B", PROFILE.id()));

        // B 仍持有租约执行中：A 的旧执行发布必须在事务内被 fencing 拒绝
        assertThrows(PolicyCorpusRepository.LeaseLostException.class,
                () -> publish(taskA, "owner-A", 1, kb, "lease.txt", "租约接管", bytes));
        assertEquals("RUNNING", text("SELECT status FROM policy_corpus.t_kb_document_task WHERE id='" + taskA.id() + "'"));
        assertEquals("owner-B", text("SELECT lease_owner FROM policy_corpus.t_kb_document_task WHERE id='" + taskA.id() + "'"));
        assertEquals(0L, scalar("SELECT count(*) FROM policy_corpus.t_document_index WHERE document_id='" + docId + "'"));
        assertNotEquals("COMPLETED", text("SELECT status FROM policy_corpus.t_policy_document WHERE id='" + docId + "'"));

        var publishedB = publish(taskB, "owner-B", 2, kb, "lease.txt", "租约接管", bytes);
        assertEquals("COMPLETED", text("SELECT status FROM policy_corpus.t_kb_document_task WHERE id='" + taskA.id() + "'"));
        assertEquals("COMPLETED", text("SELECT status FROM policy_corpus.t_policy_document WHERE id='" + docId + "'"));
        assertEquals(taskB.id().toString(), text("SELECT published_task_id::text FROM policy_corpus.t_document_index WHERE document_id='" + docId + "'"));
        String observedBefore = text("SELECT observed_at::text FROM policy_corpus.t_document_index WHERE document_id='" + docId + "'");

        // B 完成之后：A 迟到的旧执行仍必须被拒绝，不能改写索引时间或任务终态
        assertThrows(PolicyCorpusRepository.LeaseLostException.class,
                () -> publish(taskA, "owner-A", 1, kb, "lease.txt", "租约接管", bytes));
        assertEquals(observedBefore, text("SELECT observed_at::text FROM policy_corpus.t_document_index WHERE document_id='" + docId + "'"));
        assertEquals("COMPLETED", text("SELECT status FROM policy_corpus.t_kb_document_task WHERE id='" + taskA.id() + "'"));
        assertEquals(2, scalar("SELECT attempts FROM policy_corpus.t_kb_document_task WHERE id='" + taskA.id() + "'"));
        assertEquals(publishedB.versionId().toString(), text("SELECT version_id::text FROM policy_corpus.t_document_index WHERE document_id='" + docId + "'"));
        assertEquals(1L, scalar("SELECT count(*) FROM policy_corpus.t_policy_chunk WHERE version_id='" + publishedB.versionId() + "'"));
    }

    @Test
    void publishCommitsIndexDocumentAndTaskTogetherAndCompensationRequiresTaskProvenance() throws Exception {
        KnowledgeBase kb = newKb();
        byte[] bytes = "第一条 原子发布与补偿测试。".getBytes(StandardCharsets.UTF_8);
        var uploaded = upload(kb, "atomic.txt", "原子发布", bytes);
        UUID docId = UUID.fromString(uploaded.get("documentId").toString());
        var first = tasks.claimNext("owner-A", Duration.ofSeconds(30)).orElseThrow();
        assertEquals("READY", tasks.prepareExecution(first, "owner-A", PROFILE.id()));
        var published1 = publish(first, "owner-A", 1, kb, "atomic.txt", "原子发布", bytes);
        assertEquals("COMPLETED", text("SELECT status FROM policy_corpus.t_kb_document_task WHERE id='" + first.id() + "'"));
        assertEquals("COMPLETED", text("SELECT status FROM policy_corpus.t_policy_document WHERE id='" + docId + "'"));
        assertEquals(first.id().toString(), text("SELECT published_task_id::text FROM policy_corpus.t_document_index WHERE document_id='" + docId + "'"));
        assertEquals(published1.versionId().toString(), text("SELECT published_version_id::text FROM policy_corpus.t_kb_document_task WHERE id='" + first.id() + "'"));
        assertEquals(1L, scalar("SELECT published_attempt FROM policy_corpus.t_document_index WHERE document_id='" + docId + "'"));

        // 重解析开始前已有旧索引（published_task_id=first）：新任务不得把旧索引误判为自己的发布
        var reparsed = uploads.reparse(KbAccessService.Caller.user(ALICE, false), kb.id(), docId);
        UUID reparseId = UUID.fromString(reparsed.get("taskId").toString());
        var reparseTask = tasks.claimNext("owner-B", Duration.ofSeconds(30)).orElseThrow();
        assertEquals(reparseId, reparseTask.id());
        try (Connection connection = connections.open(); Statement statement = connection.createStatement()) {
            statement.executeUpdate("UPDATE policy_corpus.t_policy_document SET status='COMPLETED' WHERE id='" + docId + "'");
        }
        assertEquals("READY", tasks.prepareExecution(reparseTask, "owner-B", PROFILE.id()));
        assertEquals("PROCESSING", text("SELECT status FROM policy_corpus.t_policy_document WHERE id='" + docId + "'"));
        var published2 = publish(reparseTask, "owner-B", 1, kb, "atomic.txt", "原子发布", bytes);
        assertEquals(reparseId.toString(), text("SELECT published_task_id::text FROM policy_corpus.t_document_index WHERE document_id='" + docId + "'"));
        assertEquals("COMPLETED", text("SELECT status FROM policy_corpus.t_kb_document_task WHERE id='" + reparseId + "'"));
        assertEquals(1L, scalar("SELECT count(*) FROM policy_corpus.t_document_index WHERE document_id='" + docId + "'"));

        // 历史不完整记录：索引确由该任务（reparseId）发布但任务未收尾，重领取时允许凭 provenance 补偿完成
        try (Connection connection = connections.open(); Statement statement = connection.createStatement()) {
            statement.executeUpdate("UPDATE policy_corpus.t_kb_document_task SET status='RUNNING', lease_owner='owner-dead', "
                    + "attempts=2, lease_until=clock_timestamp() - interval '1 second', finished_at=NULL, "
                    + "published_version_id=NULL, published_attempt=NULL, published_at=NULL WHERE id='" + reparseId + "'");
        }
        var compensating = tasks.claimNext("owner-C", Duration.ofSeconds(30)).orElseThrow();
        assertEquals(reparseId, compensating.id());
        assertEquals(3, compensating.attempts());
        assertEquals("ALREADY_COMPLETED", tasks.prepareExecution(compensating, "owner-C", PROFILE.id()));
        assertEquals("COMPLETED", text("SELECT status FROM policy_corpus.t_kb_document_task WHERE id='" + reparseId + "'"));
        assertEquals(0L, scalar("SELECT count(*) FROM policy_corpus.t_kb_document_task WHERE status='RUNNING' AND id='" + reparseId + "'"));
        assertEquals(published2.versionId().toString(), text("SELECT version_id::text FROM policy_corpus.t_document_index WHERE document_id='" + docId + "'"));
        assertEquals(1L, scalar("SELECT count(*) FROM policy_corpus.t_policy_chunk WHERE version_id='" + published2.versionId() + "'"));
    }

    @Test
    void cancelIsNotOverwrittenByStaleFailureOrPublish() throws Exception {
        KnowledgeBase kb = newKb();
        byte[] bytes = "第一条 取消保护测试正文。".getBytes(StandardCharsets.UTF_8);
        var uploaded = upload(kb, "cancel.txt", "取消保护", bytes);
        UUID docId = UUID.fromString(uploaded.get("documentId").toString());
        var task = tasks.claimNext("owner-A", Duration.ofSeconds(30)).orElseThrow();
        assertEquals("READY", tasks.prepareExecution(task, "owner-A", PROFILE.id()));
        uploads.cancel(KbAccessService.Caller.user(ALICE, false), kb.id(), docId);
        assertEquals("CANCELLED", text("SELECT status FROM policy_corpus.t_kb_document_task WHERE id='" + task.id() + "'"));
        assertEquals("CANCELLED", text("SELECT status FROM policy_corpus.t_policy_document WHERE id='" + docId + "'"));

        assertFalse(tasks.failTask(task, "owner-A", "文档已取消或删除", false, Duration.ZERO));
        assertEquals("CANCELLED", text("SELECT status FROM policy_corpus.t_kb_document_task WHERE id='" + task.id() + "'"));
        assertEquals("CANCELLED", text("SELECT status FROM policy_corpus.t_policy_document WHERE id='" + docId + "'"));
        assertThrows(PolicyCorpusRepository.LeaseLostException.class,
                () -> publish(task, "owner-A", 1, kb, "cancel.txt", "取消保护", bytes));
        assertEquals("CANCELLED", text("SELECT status FROM policy_corpus.t_kb_document_task WHERE id='" + task.id() + "'"));
        assertEquals(0L, scalar("SELECT count(*) FROM policy_corpus.t_document_index WHERE document_id='" + docId + "'"));
        assertEquals(0L, scalar("SELECT count(*) FROM policy_corpus.t_policy_version WHERE document_id='" + docId + "'"));
    }

    @Test
    void retryBackoffSchedulesNextAttemptAndBlocksImmediateClaim() throws Exception {
        KnowledgeBase kb = newKb();
        byte[] bytes = "第一条 重试退避测试正文。".getBytes(StandardCharsets.UTF_8);
        upload(kb, "retry.txt", "重试退避", bytes);
        var task = tasks.claimNext("owner-A", Duration.ofSeconds(30)).orElseThrow();
        assertEquals("READY", tasks.prepareExecution(task, "owner-A", PROFILE.id()));
        assertTrue(tasks.failTask(task, "owner-A", "向量化失败：HTTP 429", true, Duration.ofMillis(2000)));
        assertEquals("PENDING", text("SELECT status FROM policy_corpus.t_kb_document_task WHERE id='" + task.id() + "'"));
        assertEquals(1L, scalar("SELECT count(*) FROM policy_corpus.t_kb_document_task WHERE id='" + task.id()
                + "' AND next_attempt_at > clock_timestamp()"));
        assertEquals(1L, scalar("SELECT count(*) FROM policy_corpus.t_kb_document_task WHERE id='" + task.id()
                + "' AND next_attempt_at > clock_timestamp() + interval '500 milliseconds'"));
        assertTrue(tasks.claimNext("owner-B", Duration.ofSeconds(30)).isEmpty());
        // 租约已不属于当前执行：迟到的失败回写不得改变任务/文档
        assertFalse(tasks.failTask(task, "owner-A", "迟到的失败", false, Duration.ZERO));

        try (Connection connection = connections.open(); Statement statement = connection.createStatement()) {
            statement.executeUpdate("UPDATE policy_corpus.t_kb_document_task SET next_attempt_at=clock_timestamp() - interval '1 millisecond' WHERE id='" + task.id() + "'");
        }
        var retried = tasks.claimNext("owner-B", Duration.ofSeconds(30)).orElseThrow();
        assertEquals(task.id(), retried.id());
        assertEquals(2, retried.attempts());
        assertEquals("READY", tasks.prepareExecution(retried, "owner-B", PROFILE.id()));
    }

    @Test
    void publishAndCancelRaceOnSameDocumentConvergesWithoutDeadlock() throws Exception {
        KnowledgeBase kb = newKb();
        int rounds = 10;
        int published = 0;
        int cancelled = 0;
        for (int round = 0; round < rounds; round++) {
            String fileName = "race-" + round + ".txt";
            String title = "并发发布取消 " + round;
            byte[] bytes = ("第一条 并发发布与取消竞争测试 " + round + "。").getBytes(StandardCharsets.UTF_8);
            var uploaded = upload(kb, fileName, title, bytes);
            UUID docId = UUID.fromString(uploaded.get("documentId").toString());
            String owner = "race-owner-" + round;
            var task = tasks.claimNext(owner, Duration.ofSeconds(30)).orElseThrow();
            assertEquals("READY", tasks.prepareExecution(task, owner, PROFILE.id()));

            ExecutorService pool = Executors.newFixedThreadPool(2);
            CountDownLatch started = new CountDownLatch(2);
            AtomicReference<Object> publishResult = new AtomicReference<>();
            AtomicReference<Object> cancelResult = new AtomicReference<>();
            try (Connection gate = connections.open()) {
                gate.setAutoCommit(false);
                // 外部事务先持有文档 advisory 事务锁，令发布与取消同时阻塞在统一的第一道锁上
                try (PreparedStatement lock = gate.prepareStatement("SELECT pg_advisory_xact_lock(?)")) {
                    lock.setLong(1, docId.getMostSignificantBits());
                    lock.execute();
                }
                Future<?> publishFuture = pool.submit(() -> {
                    started.countDown();
                    try {
                        publishResult.set(publish(task, owner, 1, kb, fileName, title, bytes));
                    } catch (Throwable t) {
                        publishResult.set(t);
                    }
                });
                Future<?> cancelFuture = pool.submit(() -> {
                    started.countDown();
                    try {
                        cancelResult.set(tasks.cancel(kb.id(), docId));
                    } catch (Throwable t) {
                        cancelResult.set(t);
                    }
                });
                assertTrue(started.await(5, TimeUnit.SECONDS));
                Thread.sleep(250);
                gate.commit();
                publishFuture.get(30, TimeUnit.SECONDS);
                cancelFuture.get(30, TimeUnit.SECONDS);
            } finally {
                pool.shutdownNow();
            }

            Object pub = publishResult.get();
            Object can = cancelResult.get();
            assertFalse(can instanceof Throwable, "取消不应抛异常（含死锁）: " + can);
            String taskStatus = text("SELECT status FROM policy_corpus.t_kb_document_task WHERE id='" + task.id() + "'");
            String docStatus = text("SELECT status FROM policy_corpus.t_policy_document WHERE id='" + docId + "'");
            long indexes = scalar("SELECT count(*) FROM policy_corpus.t_document_index WHERE document_id='" + docId + "'");
            long versions = scalar("SELECT count(*) FROM policy_corpus.t_policy_version WHERE document_id='" + docId + "'");
            if (pub instanceof PolicyCorpusRepository.UploadedDocument) {
                // 发布先完成：取消随后应返回 false，终态为 COMPLETED + 有效索引/版本
                assertEquals(Boolean.FALSE, can, "publish won but cancel returned true, round=" + round);
                assertEquals("COMPLETED", taskStatus);
                assertEquals("COMPLETED", docStatus);
                assertEquals(1L, indexes);
                assertEquals(1L, versions);
                assertEquals(task.id().toString(),
                        text("SELECT published_task_id::text FROM policy_corpus.t_document_index WHERE document_id='" + docId + "'"));
                published++;
            } else {
                // 取消先完成：发布事务被拒绝（取消/失租），终态为 CANCELLED 且不得残留索引或版本
                assertTrue(pub instanceof IllegalStateException || pub instanceof PolicyCorpusRepository.LeaseLostException,
                        "取消成功后发布应以 DOCUMENT_NOT_ACTIVE/LeaseLost 结束，实际=" + pub);
                assertEquals(Boolean.TRUE, can, "cancel won but returned false, round=" + round);
                assertEquals("CANCELLED", taskStatus);
                assertEquals("CANCELLED", docStatus);
                assertEquals(0L, indexes);
                assertEquals(0L, versions);
                cancelled++;
            }
        }
        assertEquals(rounds, published + cancelled);
    }
}

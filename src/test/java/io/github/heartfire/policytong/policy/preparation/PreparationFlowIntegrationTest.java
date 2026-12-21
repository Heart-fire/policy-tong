package io.github.heartfire.policytong.policy.preparation;

import io.github.heartfire.policytong.policy.document.CorpusFiles;
import io.github.heartfire.policytong.policy.document.PolicyCorpusRepository;
import io.github.heartfire.policytong.policy.ingestion.HtmlCorpusImporter;
import io.github.heartfire.policytong.policy.ingestion.IngestTaskRepository.Connections;
import io.github.heartfire.policytong.policy.retrieval.CorpusVectorStore;
import io.github.heartfire.policytong.policy.retrieval.PolicyEvidenceService;
import io.github.heartfire.policytong.rag.QueryRewriter;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/** 合成资料与替代模型验证真实PG业务闭环。 */
@EnabledIfEnvironmentVariable(named = "POLICY_INGEST_TEST_DB", matches = "true")
class PreparationFlowIntegrationTest {
    static Connections connections;
    static PolicyCorpusRepository corpus;
    static PreparationRepository repository;
    static final String OWNER = "a".repeat(64), OTHER = "b".repeat(64);
    static final String QUOTE = "申请人需准备示例材料甲和申请表。";
    static final PolicyCorpusRepository.Profile PROFILE = new PolicyCorpusRepository.Profile("preparation-test", "test", "fixed", "v1", 3, "title-text-v1");
    static final PreparationModels.Request INPUT = new PreparationModels.Request("合成补贴事项", "北京市海淀区", "2026-11-29", "合成申请人，就业状态待核对");
    @TempDir Path root;
    PreparationService service;

    @BeforeAll static void initialize() throws Exception {
        String port = System.getenv().getOrDefault("POLICY_INGEST_DB_PORT", "55432");
        if (!port.matches("[0-9]{1,5}")) throw new IllegalArgumentException("测试端口无效");
        connections = () -> DriverManager.getConnection("jdbc:postgresql://127.0.0.1:" + port + "/policy_agent_local_test",
                "policy_dev", System.getenv().getOrDefault("POLICY_INGEST_DB_PASSWORD", "policy_local_dev"));
        corpus = new PolicyCorpusRepository(connections); corpus.initializeSchema();
        repository = new PreparationRepository(connections); repository.initializeSchema();
    }

    @BeforeEach void prepare() throws Exception {
        try (var connection = connections.open(); var statement = connection.createStatement()) {
            statement.execute("TRUNCATE policy_preparation.t_preparation_task,policy_preparation.t_preparation_draft");
            statement.execute("TRUNCATE policy_corpus.t_kb_document_task,policy_corpus.t_policy_chunk_revision,policy_corpus.t_policy_attachment,policy_corpus.t_document_index,policy_corpus.t_policy_embedding,policy_corpus.t_policy_chunk,"
                    + "policy_corpus.t_source_capture,policy_corpus.t_policy_version,policy_corpus.t_policy_document,policy_corpus.t_policy_metadata_snapshot,policy_corpus.t_embedding_profile");
        }
        ingest("first", "2026-11-28T10:00:00+08:00", QUOTE);
        service = new PreparationService(evidence(new CorpusVectorStore(corpus, PROFILE, query -> new float[]{1, 0, 0})), repository);
    }

    static PolicyEvidenceService evidence(VectorStore store) {
        var rewrite = mock(QueryRewriter.class);
        when(rewrite.doQueryRewrite(anyString())).thenAnswer(call -> call.getArgument(0));
        return new PolicyEvidenceService(store, rewrite, 5, 0.6);
    }

    void ingest(String batch, String observed, String text) throws Exception {
        byte[] bytes = ("<meta charset='utf-8'><title>合成办事指南，非真实政策</title><article><p>" + text
                + "这段内容仅用于验证清单确认流程，不作为办理依据。</p></article>").getBytes(StandardCharsets.UTF_8);
        String raw = CorpusFiles.saveRaw(root, bytes, true);
        var entry = CorpusFiles.JSON.createObjectNode().put("schema_version", "1.0").put("source_id", "prep-synthetic")
                .put("batch_id", batch).put("external_id", "one").put("url", "https://rsj.beijing.gov.cn/__synthetic__/prep")
                .put("fetched_at", observed).put("http_status", 200).put("content_type", "text/html")
                .put("raw_path", raw).put("raw_sha256", CorpusFiles.hash(bytes)).put("raw_bytes", bytes.length).put("content_selector", "article");
        Path manifest = root.resolve(batch + ".jsonl"); Files.writeString(manifest, entry.toString() + "\n");
        new HtmlCorpusImporter(corpus).importManifest(root, manifest, PROFILE, values -> values.stream().map(t -> new float[]{1, 0, 0}).toList());
    }

    static final class ProposalModel implements ChatModel {
        final String content;
        final AtomicInteger calls = new AtomicInteger();
        ProposalModel(String content) { this.content = content; }
        @Override public ChatResponse call(Prompt prompt) {
            calls.incrementAndGet(); return new ChatResponse(List.of(new Generation(new AssistantMessage(content))));
        }
    }

    static String proposal(String id, String quote, List<String> questions) throws Exception {
        return CorpusFiles.JSON.writeValueAsString(new PreparationModels.Proposal("合成个人准备清单",
                List.of(new PreparationModels.Item("示例材料甲", "REQUIRED", "", id, quote)), questions, List.of()));
    }
    PreparationRepository.Draft draft() throws Exception {
        return service.generate(OWNER, INPUT, new ProposalModel(proposal("E1", QUOTE, List.of())), () -> {});
    }
    static PreparationModels.Confirm command(PreparationRepository.Draft draft, String key) {
        return new PreparationModels.Confirm(key, draft.payloadHash(), true);
    }

    @Test void generatesConfirmsAndRestoresTaskWithProgressWithoutChangingTheSnapshot() throws Exception {
        var draft = draft(); assertEquals("READY", draft.state());
        var task = repository.confirm(OWNER, draft.id(), command(draft, "first"));
        assertEquals("PREPARING", task.state());
        assertEquals(QUOTE, task.snapshot().path("proposal").path("items").get(0).path("quote").asText());
        var updated = repository.progress(OWNER, task.id(), new PreparationModels.Progress(0, 0, true));
        assertEquals("READY_TO_CHECK", updated.state()); assertEquals(1, updated.revision());
        var restarted = new PreparationRepository(connections);
        assertEquals(updated, restarted.findTask(OWNER, task.id()));
        assertEquals(task.snapshot(), updated.snapshot());
        assertEquals(1, restarted.listTasks(OWNER).size());
        restarted.initializeSchema();
    }

    @Test void concurrentRepeatedConfirmationCreatesExactlyOneTask() throws Exception {
        var draft = draft();
        try (var pool = Executors.newFixedThreadPool(6)) {
            List<Callable<UUID>> jobs = java.util.stream.IntStream.range(0, 12).mapToObj(i ->
                    (Callable<UUID>) () -> repository.confirm(OWNER, draft.id(), command(draft, "same-key")).id()).toList();
            var ids = new java.util.HashSet<UUID>();
            for (var future : pool.invokeAll(jobs)) ids.add(future.get());
            assertEquals(1, ids.size()); assertEquals(1, repository.listTasks(OWNER).size());
        }
    }

    @Test void sameKeyCannotConfirmAnotherDraftAndSameDraftCannotCreateAnotherTask() throws Exception {
        var first = draft(); var second = draft();
        var task = repository.confirm(OWNER, first.id(), command(first, "one"));
        assertEquals(task.id(), repository.confirm(OWNER, first.id(), command(first, "different-key")).id());
        assertEquals("OPERATION_KEY_REUSED", assertThrows(PreparationFailure.class,
                () -> repository.confirm(OWNER, second.id(), command(second, "one"))).code());
    }

    @Test void ownersCannotReadConfirmOrChangeOtherBrowsersTasks() throws Exception {
        var draft = draft(); var task = repository.confirm(OWNER, draft.id(), command(draft, "owner"));
        assertEquals(404, assertThrows(PreparationFailure.class, () -> repository.findDraft(OTHER, draft.id())).status());
        assertEquals(404, assertThrows(PreparationFailure.class, () -> repository.findTask(OTHER, task.id())).status());
        assertEquals(404, assertThrows(PreparationFailure.class, () -> repository.confirm(OTHER, draft.id(), command(draft, "other"))).status());
        assertThrows(PreparationFailure.class, () -> repository.progress(OTHER, task.id(), new PreparationModels.Progress(0, 0, true)));
        assertTrue(repository.listTasks(OTHER).isEmpty());
    }

    @Test void wrongHashMissingAcknowledgementAndExpiredDraftCannotCreateTasks() throws Exception {
        var draft = draft();
        assertEquals("DRAFT_CHANGED", assertThrows(PreparationFailure.class, () -> repository.confirm(OWNER, draft.id(),
                new PreparationModels.Confirm("hash", "0".repeat(64), true))).code());
        assertEquals("ACKNOWLEDGEMENT_REQUIRED", assertThrows(PreparationFailure.class, () -> repository.confirm(OWNER, draft.id(),
                new PreparationModels.Confirm("ack", draft.payloadHash(), false))).code());
        try (var connection = connections.open(); var statement = connection.prepareStatement("UPDATE policy_preparation.t_preparation_draft SET expires_at=clock_timestamp()-INTERVAL '1 second' WHERE id=?")) {
            statement.setObject(1, draft.id()); statement.executeUpdate();
        }
        assertEquals("DRAFT_EXPIRED", assertThrows(PreparationFailure.class,
                () -> repository.confirm(OWNER, draft.id(), command(draft, "expired"))).code());
        assertTrue(repository.listTasks(OWNER).isEmpty());
    }

    @Test void newerPublishedEvidenceRejectsOldDraftButAnAlreadyConfirmedRetryReturnsTheOriginalTask() throws Exception {
        var savedDraft = draft();
        var pending = draft();
        var task = repository.confirm(OWNER, savedDraft.id(), command(savedDraft, "saved"));
        ingest("next", "2026-11-29T10:00:00+08:00", "新版合成材料已变化，应准备示例材料乙。");
        assertEquals("EVIDENCE_CHANGED", assertThrows(PreparationFailure.class,
                () -> repository.confirm(OWNER, pending.id(), command(pending, "pending"))).code());
        assertEquals(task.id(), repository.confirm(OWNER, savedDraft.id(), command(savedDraft, "saved")).id());
    }

    @Test void withdrawnEvidenceRejectsConfirmation() throws Exception {
        var draft = draft();
        try (var connection = connections.open(); var statement = connection.createStatement()) {
            statement.execute("DELETE FROM policy_corpus.t_document_index");
        }
        assertEquals("EVIDENCE_CHANGED", assertThrows(PreparationFailure.class,
                () -> repository.confirm(OWNER, draft.id(), command(draft, "withdrawn"))).code());
    }

    @Test void progressUsesOptimisticRevisionAndRejectsInvalidItems() throws Exception {
        var draft = draft(); var task = repository.confirm(OWNER, draft.id(), command(draft, "progress"));
        repository.progress(OWNER, task.id(), new PreparationModels.Progress(0, 0, true));
        assertEquals("PROGRESS_CHANGED", assertThrows(PreparationFailure.class,
                () -> repository.progress(OWNER, task.id(), new PreparationModels.Progress(0, 0, false))).code());
        assertThrows(IllegalArgumentException.class, () -> repository.progress(OWNER, task.id(), new PreparationModels.Progress(1, 99, true)));
        assertEquals(Set.of(0), Set.copyOf(repository.findTask(OWNER, task.id()).preparedItems()));
    }

    @Test void missingEvidenceDoesNotCallModelOrAllowConfirmation() throws Exception {
        var store = mock(VectorStore.class); when(store.similaritySearch(any(SearchRequest.class))).thenReturn(List.of());
        var model = new ProposalModel("不应调用");
        var draft = new PreparationService(evidence(store), repository).generate(OWNER, INPUT, model, () -> {});
        assertEquals("NEEDS_EVIDENCE", draft.state()); assertEquals(0, model.calls.get());
        assertEquals("DRAFT_NOT_READY", assertThrows(PreparationFailure.class,
                () -> repository.confirm(OWNER, draft.id(), command(draft, "no-evidence"))).code());
    }

    @Test void missingApplicantConditionsProduceQuestionsAndBlockConfirmation() throws Exception {
        var draft = service.generate(OWNER, INPUT, new ProposalModel(proposal("E1", QUOTE, List.of("请确认参保地区和就业状态"))), () -> {});
        assertEquals("NEEDS_INPUT", draft.state());
        assertThrows(PreparationFailure.class, () -> repository.confirm(OWNER, draft.id(), command(draft, "question")));
    }

    @Test void unknownCitationFabricatedQuoteAndInvalidJsonCannotBecomeConfirmableDrafts() throws Exception {
        for (String output : List.of(proposal("E99", QUOTE, List.of()), proposal("E1", "这段内容未在任何证据中出现", List.of()), "{broken")) {
            assertThrows(PreparationFailure.class, () -> service.generate(OWNER, INPUT, new ProposalModel(output), () -> {}));
        }
        assertTrue(repository.listTasks(OWNER).isEmpty());
    }

    @Test void memoryOnlyEvidenceRemainsAPreviewAndCannotBeSaved() throws Exception {
        var store = mock(VectorStore.class);
        when(store.similaritySearch(any(SearchRequest.class))).thenReturn(List.of(new Document(QUOTE, java.util.Map.of("title", "合成内存资料"))));
        var draft = new PreparationService(evidence(store), repository).generate(OWNER, INPUT,
                new ProposalModel(proposal("E1", QUOTE, List.of())), () -> {});
        assertEquals("NEEDS_REVIEW", draft.state());
        assertThrows(PreparationFailure.class, () -> repository.confirm(OWNER, draft.id(), command(draft, "memory")));
    }

    @Test void cancellationAfterModelResponseDoesNotPersistAReadyDraft() throws Exception {
        var checks = new AtomicInteger();
        assertThrows(java.util.concurrent.CancellationException.class, () -> service.generate(OWNER, INPUT,
                new ProposalModel(proposal("E1", QUOTE, List.of())), () -> {
                    if (checks.incrementAndGet() == 3) throw new java.util.concurrent.CancellationException();
                }));
        try (var connection = connections.open(); var statement = connection.createStatement();
             var result = statement.executeQuery("SELECT count(*) FROM policy_preparation.t_preparation_draft")) {
            result.next(); assertEquals(0, result.getLong(1));
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "POLICY_REDIS_TEST", matches = "true")
    void actualHttpRouteGeneratesConfirmsQueriesAndUpdatesWithRedisAndBrowserCredentials() throws Exception {
        var factory = new org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory("127.0.0.1",
                Integer.parseInt(System.getenv().getOrDefault("POLICY_LOCAL_REDIS_PORT", "56379")));
        factory.afterPropertiesSet(); factory.start();
        var redis = new org.springframework.data.redis.core.StringRedisTemplate(factory);
        String prefix = "policy:{preparation-test-" + UUID.randomUUID() + "}";
        var coordinator = new io.github.heartfire.policytong.policy.runtime.SseRunCoordinator(
                new io.github.heartfire.policytong.policy.runtime.RedisRunGate(redis, prefix, 2, java.time.Duration.ofSeconds(30)), 2);
        try {
            var model = new ProposalModel(proposal("E1", QUOTE, List.of()));
            var controller = new io.github.heartfire.policytong.controller.PreparationController(repository, service,
                    new PreparationIdentity(), coordinator, model, java.util.Map.of("test", model));
            var mvc = org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup(controller).build();
            var bootstrap = mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/ai/preparation/workspace"))
                    .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk()).andReturn();
            String header = bootstrap.getResponse().getHeader("Set-Cookie");
            assertNotNull(header); assertTrue(header.contains("HttpOnly")); assertTrue(header.contains("SameSite=Strict"));
            var cookie = new jakarta.servlet.http.Cookie(PreparationIdentity.COOKIE, header.split(";", 2)[0].split("=", 2)[1]);
            mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/ai/preparation/tasks"))
                    .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isUnauthorized());
            String input = CorpusFiles.JSON.writeValueAsString(new PreparationModels.Generate(INPUT, "test"));
            mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post("/ai/preparation/drafts/stream")
                            .cookie(cookie).contentType("application/json").content(input))
                    .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isForbidden());
            var initial = mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post("/ai/preparation/drafts/stream")
                            .cookie(cookie).header("X-Policy-Request", "1").contentType("application/json").content(input))
                    .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.request().asyncStarted()).andReturn();
            initial.getAsyncResult(5_000);
            String body = mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch(initial))
                    .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk()).andReturn()
                    .getResponse().getContentAsString(StandardCharsets.UTF_8);
            assertTrue(body.contains("event:draft")); assertTrue(body.contains("[DONE]"));
            String data = body.substring(body.indexOf("event:draft")).lines().filter(l -> l.startsWith("data:")).findFirst().orElseThrow().substring(5);
            var draft = CorpusFiles.JSON.readTree(data);
            String id = draft.path("id").asText();
            String confirm = CorpusFiles.JSON.writeValueAsString(new PreparationModels.Confirm("http-key", draft.path("payloadHash").asText(), true));
            var result = mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post("/ai/preparation/drafts/" + id + "/confirm")
                            .cookie(cookie).header("X-Policy-Request", "1").contentType("application/json").content(confirm))
                    .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk()).andReturn();
            var task = CorpusFiles.JSON.readTree(result.getResponse().getContentAsString());
            String taskId = task.path("id").asText();
            mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch("/ai/preparation/tasks/" + taskId + "/progress")
                            .cookie(cookie).header("X-Policy-Request", "1").contentType("application/json")
                            .content("{\"revision\":0,\"itemIndex\":0,\"prepared\":true}"))
                    .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk())
                    .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.state").value("READY_TO_CHECK"));
            mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/ai/preparation/tasks").cookie(cookie))
                    .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk())
                    .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$[0].id").value(taskId));
            var other = new jakarta.servlet.http.Cookie(PreparationIdentity.COOKIE, "x".repeat(43));
            mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/ai/preparation/tasks/" + taskId).cookie(other))
                    .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isNotFound());
        } finally {
            coordinator.close(); var keys = redis.keys(prefix + "*"); if (keys != null && !keys.isEmpty()) redis.delete(keys); factory.destroy();
        }
    }
}

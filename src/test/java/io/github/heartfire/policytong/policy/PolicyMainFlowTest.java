package io.github.heartfire.policytong.policy;

import io.github.heartfire.policytong.app.PolicyApp;
import io.github.heartfire.policytong.config.ChatModelRegistry;
import io.github.heartfire.policytong.policy.chat.PolicyChatRepository;
import io.github.heartfire.policytong.policy.chat.QuickAnswerHistory;
import io.github.heartfire.policytong.policy.kb.KbScope;
import io.github.heartfire.policytong.policy.retrieval.QuickAnswerQueryRewriter;
import io.github.heartfire.policytong.policy.retrieval.PolicyEvidenceService;
import io.github.heartfire.policytong.policy.retrieval.PolicyResearchService;
import io.github.heartfire.policytong.rag.QueryRewriter;
import io.github.heartfire.policytong.tools.GovernmentWebReaderTool;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.memory.MessageWindowChatMemory;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import reactor.core.publisher.Flux;

import java.time.LocalDate;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class PolicyMainFlowTest {
    private static final String REWRITE_MODEL = "qwen3.7-flash";

    private static PolicyApp policyApp(ChatModel model, ChatMemory memory, PolicyEvidenceService service) {
        var quick = mock(QuickAnswerQueryRewriter.class);
        when(quick.rewrite(anyString(), anyList())).thenAnswer(invocation ->
                new QuickAnswerQueryRewriter.Result(invocation.getArgument(0), false, 0, "ok", REWRITE_MODEL));
        return new PolicyApp(model, memory, service, quick);
    }

    private static QuickAnswerQueryRewriter quickRewriter(ChatModel model, long timeoutMs) {
        var registry = mock(ChatModelRegistry.class);
        var options = new com.alibaba.cloud.ai.dashscope.chat.DashScopeChatOptions();
        options.setModel(REWRITE_MODEL);
        when(registry.resolve(REWRITE_MODEL)).thenReturn(new ChatModelRegistry.Resolved(REWRITE_MODEL, model, options));
        return new QuickAnswerQueryRewriter(registry, REWRITE_MODEL, timeoutMs);
    }

    private static final class RecordingModel implements ChatModel {
        final AtomicInteger calls = new AtomicInteger();
        final AtomicReference<Prompt> prompt = new AtomicReference<>();
        final AtomicInteger streamed = new AtomicInteger();
        final List<Prompt> planningPrompts = new java.util.ArrayList<>();
        private final String answer;
        private final ArrayDeque<String> plans;
        RecordingModel(String answer, String... plans) {
            this.answer = answer;
            this.plans = new ArrayDeque<>(List.of(plans));
        }
        @Override public ChatResponse call(Prompt request) {
            planningPrompts.add(request);
            calls.incrementAndGet();
            String plan = plans.isEmpty() ? "{}" : plans.removeFirst();
            // tool:name|json 表示模型发起一次 function calling；其余内容作为普通回复返回。
            if (plan.startsWith("tool:")) {
                String rest = plan.substring(5);
                int sep = rest.indexOf('|');
                String name = sep < 0 ? rest : rest.substring(0, sep);
                String args = sep < 0 ? "{}" : rest.substring(sep + 1);
                var call = new AssistantMessage.ToolCall("call-" + calls.get(), "function", name, args);
                return new ChatResponse(List.of(new Generation(AssistantMessage.builder().content("").toolCalls(List.of(call)).build())));
            }
            return response(plan);
        }
        @Override public Flux<ChatResponse> stream(Prompt request) {
            calls.incrementAndGet();
            streamed.incrementAndGet();
            prompt.set(request);
            return Flux.just(response(answer));
        }
        private static ChatResponse response(String content) {
            return new ChatResponse(List.of(new Generation(new AssistantMessage(content))));
        }
    }

    @Test void rewritingIsDeferredAndOnlyTheOriginalUserQuestionEntersConversationMemory() {
        VectorStore store = mock(VectorStore.class);
        QueryRewriter rewriter = mock(QueryRewriter.class);
        when(store.similaritySearch(any(SearchRequest.class))).thenReturn(List.of(new Document("证据正文",
                Map.of("filename", "sample.md", "source_url", "https://rsj.beijing.gov.cn/sample"))));
        var model = new RecordingModel("材料需核对原文 [E1]");
        var memory = MessageWindowChatMemory.builder().build();
        var rewriteModel = new RecordingModel("", "{\"standaloneQuestion\":\"北京市 REWRITE_QUERY_ONLY\",\"needsClarification\":false}");
        var app = new PolicyApp(model, memory, new PolicyEvidenceService(store, rewriter, 5, 0.6),
                quickRewriter(rewriteModel, 1500));
        var flux = app.streamAnswer("北京市原始办理问题", "test-chat", model);
        verifyNoInteractions(rewriter, store);
        var events = flux.collectList().block();
        assertNotNull(events);
        assertEquals("sources", events.getFirst().event());
        var sources = (List<?>) events.getFirst().data();
        assertEquals("证据正文", ((Map<?, ?>) sources.getFirst()).get("text"));
        assertEquals("材料需核对原文 [E1]", events.getLast().data());
        assertTrue(model.prompt.get().getInstructions().stream().anyMatch(m -> m.getText().contains("证据正文")));
        assertTrue(model.prompt.get().getInstructions().stream().anyMatch(m -> m.getText().contains(
                "本次请求日期：" + java.time.LocalDate.now(java.time.ZoneId.of("Asia/Shanghai")))));
        assertTrue(memory.get("test-chat").stream().anyMatch(m -> m.getText().equals("北京市原始办理问题")));
        assertFalse(memory.get("test-chat").stream().anyMatch(m -> m.getText().contains("REWRITE_QUERY_ONLY")));
        verifyNoInteractions(rewriter);
        verify(store).similaritySearch(argThat((SearchRequest request) -> "北京市 REWRITE_QUERY_ONLY".equals(request.getQuery())));
        var options = (com.alibaba.cloud.ai.dashscope.chat.DashScopeChatOptions) rewriteModel.planningPrompts.getFirst().getOptions();
        assertEquals(REWRITE_MODEL, options.getModel());
        assertTrue(options.getMultiModel());
        assertFalse(options.getEnableThinking());
    }

    @Test void emptyEvidenceDoesNotAskTheAnswerModelToInventAPolicy() {
        VectorStore store = mock(VectorStore.class); QueryRewriter rewriter = mock(QueryRewriter.class);
        when(rewriter.doQueryRewrite("question")).thenReturn("query");
        when(store.similaritySearch(any(SearchRequest.class))).thenReturn(List.of());
        var model = new RecordingModel("should never run");
        var app = policyApp(model, MessageWindowChatMemory.builder().build(),
                new PolicyEvidenceService(store, rewriter, 5, 0.6));
        var result = app.streamAnswer("北京市办理要求", "empty-chat", model).collectList().block();
        assertEquals(0, model.calls.get());
        assertTrue(result.getLast().data().toString().contains("未找到足够依据"));
    }

    @Test void fastAnswerDoesNotGenerateWhenOnlyPriorDistrictEvidenceWasRetrieved() {
        VectorStore store = mock(VectorStore.class);
        QueryRewriter rewriter = mock(QueryRewriter.class);
        when(store.similaritySearch(any(SearchRequest.class))).thenReturn(List.of(
                new Document("海淀区的补贴标准", Map.of("region", "海淀区"))));
        var model = new RecordingModel("不应生成");
        var memory = MessageWindowChatMemory.builder().build();
        memory.add("switch-district", new org.springframework.ai.chat.messages.UserMessage("海淀区补贴有多少？"));
        var app = policyApp(model, memory, new PolicyEvidenceService(store, rewriter, 5, 0.6));

        var result = app.streamAnswer("通州区补贴有多少？", "switch-district", model).collectList().block();

        assertEquals(List.of(), result.getFirst().data());
        assertTrue(result.getLast().data().toString().contains("未找到足够依据"));
        assertEquals(0, model.calls.get());
    }

    @Test void researchFollowUpCannotChangeWhichDistrictEvidenceIsEligible() {
        VectorStore store = mock(VectorStore.class);
        QueryRewriter rewriter = mock(QueryRewriter.class);
        when(store.similaritySearch(any(SearchRequest.class)))
                .thenReturn(List.of(new Document("市级办事流程", Map.of("region", "北京市"))))
                .thenReturn(List.of(new Document("海淀区每月补贴金额", Map.of("region", "海淀区"))));
        var model = new RecordingModel("市级流程可供查阅 [E1]",
                "tool:search_knowledge|{\"query\":\"通州区补贴有多少\"}",
                "tool:search_knowledge|{\"query\":\"海淀区每月补贴金额\"}");
        var memory = MessageWindowChatMemory.builder().build();
        var app = policyApp(model, memory, new PolicyEvidenceService(store, rewriter, 5, 0.6));

        var events = app.streamAnalysis("通州区补贴有多少？", "research-district", model, memory)
                .collectList().block();

        verify(store, times(2)).similaritySearch(any(SearchRequest.class));
        assertEquals(1, model.streamed.get());
        var sources = (List<?>) events.stream().filter(event -> "sources".equals(event.event())).findFirst().orElseThrow().data();
        assertEquals(1, sources.size());
        assertEquals("市级办事流程", ((Map<?, ?>) sources.getFirst()).get("text"));
        assertTrue(model.prompt.get().getInstructions().stream().noneMatch(m -> m.getText().contains("海淀区每月补贴金额")));
    }

    @Test void followUpRetrievalUsesPriorUserFactsButConversationKeepsTheOriginalQuestion() {
        VectorStore store = mock(VectorStore.class); QueryRewriter rewriter = mock(QueryRewriter.class);
        String standalone = "海淀区37岁女性能申请灵活就业补贴吗？";
        when(store.similaritySearch(any(SearchRequest.class))).thenReturn(List.of(
                new Document("第二条 申请对象及条件", Map.of("region", "海淀区")),
                new Document("其他区证据", Map.of("region", "朝阳区"))));
        var memory = MessageWindowChatMemory.builder().build();
        memory.add("follow-up", List.of(new UserMessage("海淀区灵活就业补贴，我是女性，能申请吗？"),
                new AssistantMessage("请补充年龄 [E1]。")));
        var model = new RecordingModel("还需要补充户籍情况 [E1]");
        var rewriteModel = new RecordingModel("", "{\"standaloneQuestion\":\"" + standalone
                + "\",\"needsClarification\":false,\"regions\":[\"海淀区\"]}");
        var app = new PolicyApp(model, memory, new PolicyEvidenceService(store, rewriter, 5, 0.6),
                quickRewriter(rewriteModel, 1500));
        var events = app.streamAnswer("我37岁", "follow-up", model).collectList().block();
        String input = rewriteModel.planningPrompts.getFirst().getUserMessage().getText();
        assertTrue(input.contains("海淀区灵活就业补贴") && input.contains("我37岁") && input.contains("请补充年龄"));
        assertFalse(input.contains("[E1]"));
        assertTrue(model.prompt.get().getInstructions().stream().anyMatch(message -> message.getText().contains(standalone)));
        assertEquals(1, ((List<?>) events.getFirst().data()).size());
        verify(store).similaritySearch(argThat((SearchRequest request) -> standalone.equals(request.getQuery())));
        verifyNoInteractions(rewriter);
        assertTrue(memory.get("follow-up").stream().anyMatch(message -> "我37岁".equals(message.getText())));
        assertFalse(memory.get("follow-up").stream().anyMatch(message -> message.getText().contains(standalone)));
    }

    @Test void fastAnswerRewriteFailureUsesStandaloneQuestionOrClarifiesWithoutRetrieval() {
        var rewriteModel = new RecordingModel("", "invalid json", "invalid json",
                "{\"standaloneQuestion\":\"海淀区补贴有哪些？\",\"needsClarification\":false}");
        var rewriter = quickRewriter(rewriteModel, 1500);
        assertEquals("通州区补贴有哪些？", rewriter.rewrite("通州区补贴有哪些？", List.of()).query());
        assertTrue(rewriter.rewrite("那要哪些材料？", List.of()).needsClarification());
        var preserved = rewriter.rewrite("朝阳区补贴有哪些？", List.of());
        assertEquals("朝阳区补贴有哪些？", preserved.query());
        assertEquals("invalid_output", preserved.status());

        var slowModel = mock(ChatModel.class);
        when(slowModel.call(any(Prompt.class))).thenAnswer(call -> {
            Thread.sleep(1000);
            return RecordingModel.response("{}");
        });
        var slowRewriter = quickRewriter(slowModel, 50);
        assertEquals("timeout", slowRewriter.rewrite("北京公租房政策是什么？", List.of()).status());
        VectorStore store = mock(VectorStore.class);
        var answerModel = new RecordingModel("不应生成");
        var app = new PolicyApp(answerModel, MessageWindowChatMemory.builder().build(),
                new PolicyEvidenceService(store, mock(QueryRewriter.class), 5, 0.6), slowRewriter);
        var events = app.streamAnswer("那要哪些材料？", "ambiguous", answerModel).collectList().block();
        assertEquals(List.of(), events.getFirst().data());
        assertTrue(events.getLast().data().toString().contains("请补充"));
        verifyNoInteractions(store);
        assertEquals(0, answerModel.calls.get());
    }

    @Test void rewriterClassifiesSmallTalkIntentAndKeepsPolicyAsDefault() {
        var model = new RecordingModel("",
                "{\"intent\":\"SMALL_TALK\",\"standaloneQuestion\":\"你好\",\"needsClarification\":false}",
                "{\"intent\":\"POLICY\",\"standaloneQuestion\":\"你好，社保补贴需要什么材料？\",\"needsClarification\":false}",
                "{\"intent\":\"SMALL_TALK\",\"standaloneQuestion\":\"你好，灵活就业社保补贴的申请条件有哪些？\",\"needsClarification\":false}",
                "{\"intent\":\"SMALL_TALK\",\"standaloneQuestion\":\"好的，谢谢\",\"needsClarification\":false}");
        var rewriter = quickRewriter(model, 1500);
        var small = rewriter.rewrite("你好", List.of());
        assertTrue(small.smallTalk());
        assertFalse(small.needsClarification());
        assertEquals("你好", small.query());
        assertEquals("small_talk", small.status());
        var policy = rewriter.rewrite("你好，社保补贴需要什么材料？", List.of());
        assertFalse(policy.smallTalk());
        assertEquals("你好，社保补贴需要什么材料？", policy.query());
        assertEquals("clarification", policy.status());
        var mixed = rewriter.rewrite("你好，灵活就业社保补贴的申请条件有哪些？", List.of());
        assertFalse(mixed.smallTalk());
        assertEquals("你好，灵活就业社保补贴的申请条件有哪些？", mixed.query());
        assertEquals("invalid_output", mixed.status());
        assertTrue(rewriter.rewrite("好的，谢谢", List.of()).smallTalk());
    }

    @Test void smallTalkGoesThroughRewriteAndHistoryThenModelWithoutRetrieval() {
        VectorStore store = mock(VectorStore.class);
        QueryRewriter rewriter = mock(QueryRewriter.class);
        var memory = MessageWindowChatMemory.builder().build();
        memory.add("st-chat", List.of(new UserMessage("朝阳区灵活就业社保补贴怎么领？"),
                new AssistantMessage("需要先办理灵活就业登记 [E1]。")));
        var rewriteModel = new RecordingModel("",
                "{\"intent\":\"SMALL_TALK\",\"standaloneQuestion\":\"谢谢\",\"needsClarification\":false}");
        var answerModel = new RecordingModel("不客气！朝阳区灵活就业社保补贴如果还有不清楚的地方，随时问我。");
        var app = new PolicyApp(answerModel, memory, new PolicyEvidenceService(store, rewriter, 5, 0.6),
                quickRewriter(rewriteModel, 1500));
        var events = app.streamAnswer("谢谢", "st-chat", answerModel).collectList().block();
        assertNotNull(events);
        assertEquals("sources", events.getFirst().event());
        assertEquals(List.of(), events.getFirst().data());
        assertEquals("不客气！朝阳区灵活就业社保补贴如果还有不清楚的地方，随时问我。", events.getLast().data());
        verifyNoInteractions(store, rewriter);
        assertEquals(1, answerModel.streamed.get());
        var instructions = answerModel.prompt.get().getInstructions();
        assertTrue(instructions.stream().anyMatch(m -> m.getText().contains("没有引用资料")));
        assertTrue(instructions.stream().anyMatch(m -> m.getText().contains("朝阳区灵活就业社保补贴怎么领")));
        assertTrue(instructions.stream().anyMatch(m -> m.getText().equals("谢谢")));
        assertTrue(memory.get("st-chat").stream().anyMatch(m -> m.getText().startsWith("不客气")));
        assertTrue(events.stream().noneMatch(event -> "step".equals(event.event())));
    }

    @Test void researchSmallTalkSkipsSearchAndStaysInMemory() {
        VectorStore store = mock(VectorStore.class);
        var quick = mock(QuickAnswerQueryRewriter.class);
        when(quick.rewrite(anyString(), anyList())).thenAnswer(invocation ->
                new QuickAnswerQueryRewriter.Result("你好", false, 0, "small_talk", REWRITE_MODEL, true));
        var memory = MessageWindowChatMemory.builder().build();
        var model = new RecordingModel("你好！我是北京政策助手，想了解哪方面的北京政策？");
        var app = new PolicyApp(model, memory, new PolicyEvidenceService(store, mock(QueryRewriter.class), 5, 0.6), quick);
        var events = app.streamAnalysis("你好", "r-chat", model, memory).collectList().block();
        assertEquals("sources", events.getFirst().event());
        assertEquals(List.of(), events.getFirst().data());
        verifyNoInteractions(store);
        assertEquals(1, model.streamed.get());
        assertTrue(memory.get("r-chat").stream().anyMatch(m -> m.getText().contains("北京政策助手")));
    }

    @Test void historyUsesFiveCompleteRoundsAndEnforcesTheTokenBudget() {
        var messages = new java.util.ArrayList<org.springframework.ai.chat.messages.Message>();
        for (int i = 0; i < 6; i++) {
            messages.add(new UserMessage("问题" + i));
            messages.add(new AssistantMessage("回答" + i));
        }
        messages.add(new UserMessage("未完成"));
        var window = QuickAnswerHistory.window("下一轮", messages);
        assertEquals(10, window.size());
        assertEquals("问题1", window.getFirst().getText());
        assertEquals("回答5", window.getLast().getText());
        assertTrue(QuickAnswerHistory.window("继续", List.of(new UserMessage("材料"),
                new AssistantMessage("材料说明".repeat(3000)))).isEmpty());
        assertTrue(QuickAnswerHistory.window("另外问一下公租房怎么申请？", messages).isEmpty());
        assertEquals("公租房怎么申请？", QuickAnswerHistory.questionForRewrite("另外问一下公租房怎么申请？"));
        messages.add(new UserMessage("另外问一下公租房怎么申请？"));
        messages.add(new AssistantMessage("公租房申请流程。"));
        assertEquals(2, QuickAnswerHistory.window("需要什么材料？", messages).size());
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "POLICY_INGEST_TEST_DB", matches = "true")
    void quickAnswerHistoryUsesOnlyConfirmedSameScopeTurns() {
        String port = System.getenv().getOrDefault("POLICY_INGEST_DB_PORT", "55432");
        if (!port.matches("[0-9]{1,5}")) throw new IllegalArgumentException("本机测试端口无效");
        var repository = new PolicyChatRepository(() -> java.sql.DriverManager.getConnection(
                "jdbc:postgresql://127.0.0.1:" + port + "/policy_agent_local_test", "policy_dev",
                System.getenv().getOrDefault("POLICY_INGEST_DB_PASSWORD", "policy_local_dev")));
        UUID user = UUID.randomUUID();
        UUID otherUser = UUID.randomUUID();
        String chat = UUID.randomUUID().toString();
        var publicScope = KbScope.defaultPolicy().kbIds();
        UUID privateId = UUID.randomUUID();
        var mixedScope = List.of(privateId, publicScope.getFirst());
        try {
            repository.saveTurn(user, chat, "qa", "旧问题", "旧回答", null, null);
            repository.saveTurn(user, chat, "qa", "公开问题", "公开回答", null, publicScope);
            repository.saveTurn(user, chat, "qa", "私有问题", "私有回答", null, mixedScope);
            repository.saveTurn(otherUser, chat, "qa", "其他账号问题", "其他账号回答", null, publicScope);
            assertEquals(List.of("公开问题", "公开回答"), repository.recentQuickAnswerMessages(user, chat, publicScope)
                    .stream().map(PolicyChatRepository.ChatMessageRow::content).toList());
            assertEquals(List.of("私有问题", "私有回答"), repository.recentQuickAnswerMessages(user, chat, mixedScope.reversed())
                    .stream().map(PolicyChatRepository.ChatMessageRow::content).toList());
            assertEquals(6, repository.recentMessages(user, chat, 20).size());
        } finally {
            repository.deleteConversation(user, chat);
            repository.deleteConversation(otherUser, chat);
        }
    }

    @Test void rewriteFailureFallsBackToOriginalQuestionButRetrievalFailureIsNotSilentlyIgnored() {
        VectorStore store = mock(VectorStore.class); QueryRewriter rewriter = mock(QueryRewriter.class);
        when(rewriter.doQueryRewrite("original")).thenThrow(new IllegalStateException("provider unavailable"));
        when(store.similaritySearch(any(SearchRequest.class))).thenReturn(List.of());
        assertEquals("original", new PolicyEvidenceService(store, rewriter, 5, 0.6).retrieve("original").retrievalQuery());
        when(store.similaritySearch(any(SearchRequest.class))).thenThrow(new IllegalStateException("store unavailable"));
        assertThrows(IllegalStateException.class, () -> new PolicyEvidenceService(store, rewriter, 5, 0.6).retrieve("original"));
    }

    @Test void evidenceContextHasABudgetAndDoesNotFabricateOfficialUrls() {
        VectorStore store = mock(VectorStore.class); QueryRewriter rewriter = mock(QueryRewriter.class);
        when(rewriter.doQueryRewrite("q")).thenReturn("q");
        when(store.similaritySearch(any(SearchRequest.class))).thenReturn(java.util.stream.IntStream.range(0, 10)
                .mapToObj(i -> new Document("x".repeat(10_000) + i, Map.of("source_url", "file:///private"))).toList());
        var bundle = new PolicyEvidenceService(store, rewriter, 5, 0.6).retrieve("q");
        // Evidence 保留完整原文供引用原文展示；预算只作用于回答 prompt 的上下文渲染。
        assertTrue(bundle.evidence().getFirst().text().length() >= 10_000);
        assertTrue(bundle.evidence().stream().mapToInt(e -> e.text().length()).sum() > 18_000);
        assertNull(bundle.evidence().getFirst().sourceUrl());
        String budgeted = bundle.context(300);
        assertTrue(budgeted.contains("上下文预算") || budgeted.contains("[E1]"),
                "超出上下文预算时应给出显式展开/省略标记");
        assertTrue(budgeted.length() < bundle.context().length());
    }

    @Test void analysisModeUsesKnowledgeBaseEvidenceAndAnalysisSkillOnly() {
        VectorStore store = mock(VectorStore.class);
        QueryRewriter rewriter = mock(QueryRewriter.class);
        when(rewriter.doQueryRewrite("分析北京补贴条件")).thenReturn("q");
        when(store.similaritySearch(any(SearchRequest.class))).thenReturn(List.of(new Document("海淀区补贴办法第五条：申请材料包括身份证和户口本。",
                Map.of("title", "海淀补贴办法", "source_url", "https://zyk.bjhd.gov.cn/a"))));
        var model = new RecordingModel("结论：需准备身份证和户口本 [E1]",
                "tool:search_knowledge|{\"query\":\"分析北京补贴条件\"}");
        var memory = MessageWindowChatMemory.builder().build();
        var app = policyApp(model, memory, new PolicyEvidenceService(store, rewriter, 5, 0.6));
        var events = app.streamAnalysis("北京市补贴条件是什么？", "analysis-chat", model, memory).collectList().block();
        assertNotNull(events);
        assertEquals("step", events.getFirst().event());
        assertEquals("sources", events.get(events.size() - 2).event());
        assertEquals("结论：需准备身份证和户口本 [E1]", events.getLast().data());
        var system = model.prompt.get().getInstructions().stream().map(m -> m.getText()).reduce("", String::concat);
        assertTrue(system.contains("政策分析助手"));
        assertTrue(system.contains("海淀区补贴办法第五条"));
        assertFalse(system.contains("webSearchAdvanced"));
        assertFalse(system.contains("readOfficialPage"));
        assertFalse(system.contains("doTerminate"));
    }

    @Test void researchSearchesForMissingNoticeAndUsesMergedEvidenceForFinalCitations() {
        String question = "《大兴区核心团队奖励和服务办法》现在还有效吗？";
        String query = "废止 大兴区核心团队奖励和服务办法";
        var oldPolicy = new Document("old", "第一条 申请核心团队奖励。", Map.of(
                "title", "大兴区核心团队奖励和服务办法", "validity_status", "VALID"));
        var notice = new Document("notice",
                "现决定废止《大兴区核心团队奖励和服务办法》。本通知自发布之日起施行。", Map.of(
                        "title", "关于废止《大兴区核心团队奖励和服务办法》的通知",
                        "implementation_date", "2026-12-07", "source_url", "https://www.bjdx.gov.cn/notice"));
        VectorStore store = mock(VectorStore.class);
        when(store.similaritySearch(any(SearchRequest.class))).thenAnswer(invocation -> {
            SearchRequest request = invocation.getArgument(0);
            if ("旧办法".equals(request.getQuery())) return List.of(oldPolicy);
            if (query.equals(request.getQuery())) return List.of(notice);
            return List.of();
        });
        QueryRewriter rewriter = mock(QueryRewriter.class);
        var model = new RecordingModel("旧办法已废止[E1]。",
                "tool:search_knowledge|{\"query\":\"旧办法\"}",
                "tool:search_knowledge|{\"query\":\"" + query + "\"}");
        var memory = MessageWindowChatMemory.builder().build();
        var app = policyApp(model, memory, new PolicyEvidenceService(store, rewriter, 5, 0.6));

        var events = app.streamAnalysis(question, "research-notice", model, memory, null,
                LocalDate.of(2026, 12, 17)).collectList().block();
        var toolSteps = events.stream().filter(event -> "step".equals(event.event()))
                .map(event -> (Map<?, ?>) event.data()).toList();
        assertTrue(toolSteps.stream().anyMatch(step -> "query-rewrite".equals(step.get("name"))
                && "需求梳理".equals(step.get("title"))), "深度思考应先下发需求梳理步骤");
        assertEquals(List.of("search_knowledge", "search_knowledge"),
                toolSteps.stream().filter(step -> "search_knowledge".equals(step.get("name")) && "COMPLETED".equals(step.get("status")))
                        .map(step -> step.get("name")).toList());
        assertFalse(String.valueOf(model.planningPrompts.getFirst().getInstructions()).contains("现决定废止"));
        // 第 2 轮已拿到覆盖“当前效力”缺口的官方废止通知，缺口规则提前进入作答，不再额外调用规划模型。
        assertEquals(2, model.planningPrompts.size());

        var sourcesEvent = events.stream().filter(event -> "sources".equals(event.event())).findFirst().orElseThrow();
        var sources = (List<?>) sourcesEvent.data();
        var noticeSource = sources.stream().map(item -> (Map<?, ?>) item)
                .filter(item -> "notice".equals(item.get("chunkId"))).findFirst().orElseThrow();
        var oldSource = sources.stream().map(item -> (Map<?, ?>) item)
                .filter(item -> "old".equals(item.get("chunkId"))).findFirst().orElseThrow();
        assertEquals("ABOLISHED", oldSource.get("effectiveStatus"));
        assertNotNull(noticeSource);
        assertEquals("旧办法已废止[E1]。", events.getLast().data());
        assertEquals(1, model.streamed.get());
        assertTrue(memory.get("research-notice").stream().anyMatch(message -> question.equals(message.getText())));
        verifyNoInteractions(rewriter);
    }

    @Test void researchStopsAfterTwoFollowUpsWithoutAskingTheAnswerModelToInventEvidence() {
        VectorStore store = mock(VectorStore.class);
        when(store.similaritySearch(any(SearchRequest.class))).thenReturn(List.of());
        QueryRewriter rewriter = mock(QueryRewriter.class);
        when(rewriter.doQueryRewrite("办理依据")).thenReturn("初次检索");
        var model = new RecordingModel("不应生成",
                "tool:search_knowledge|{\"query\":\"查文件文号\"}",
                "tool:search_knowledge|{\"query\":\"查发文机关\"}",
                "tool:search_knowledge|{\"query\":\"第三条线索\"}",
                "tool:search_knowledge|{\"query\":\"第四条线索\"}",
                "tool:search_knowledge|{\"query\":\"第五条线索\"}",
                "tool:search_knowledge|{\"query\":\"第六条线索\"}");
        var memory = MessageWindowChatMemory.builder().build();
        var app = policyApp(model, memory, new PolicyEvidenceService(store, rewriter, 5, 0.6));

        var events = app.streamAnalysis("北京市办理依据", "research-empty", model, memory).collectList().block();
        assertEquals(0, model.streamed.get());
        assertTrue(events.getLast().data().toString().contains("未找到足够依据"));
        // 连续两轮没有任何新增证据后停止查证，不再跑满 6 轮。
        verify(store, times(2)).similaritySearch(any(SearchRequest.class));
    }

    @Test void researchDoesNotExecuteTheSameQueryTwice() {
        VectorStore store = mock(VectorStore.class);
        when(store.similaritySearch(any(SearchRequest.class))).thenReturn(List.of(new Document("政策证据")));
        QueryRewriter rewriter = mock(QueryRewriter.class);
        when(rewriter.doQueryRewrite("办理依据")).thenReturn("大兴政策");
        var model = new RecordingModel("见原文 [E1]",
                "tool:search_knowledge|{\"query\":\"大兴，政策\"}",
                "tool:search_knowledge|{\"query\":\"大兴，政策\"}");
        var memory = MessageWindowChatMemory.builder().build();
        var app = policyApp(model, memory, new PolicyEvidenceService(store, rewriter, 5, 0.6));

        var events = app.streamAnalysis("北京市办理依据", "research-repeat", model, memory).collectList().block();
        var failedStep = events.stream().filter(event -> "step".equals(event.event()))
                .map(event -> (Map<?, ?>) event.data())
                .filter(step -> "FAILED".equals(step.get("status"))).findFirst().orElseThrow();
        assertTrue(String.valueOf(failedStep.get("outputSummary")).contains("已调用过"));
        assertEquals(1, model.streamed.get());
        verify(store).similaritySearch(any(SearchRequest.class));
    }

    @Test void generationRetriesOnceWhenFirstChunkTimesOutBeforeAnyText() {
        VectorStore store = mock(VectorStore.class);
        QueryRewriter rewriter = mock(QueryRewriter.class);
        when(rewriter.doQueryRewrite(any())).thenReturn("查询");
        when(store.similaritySearch(any(SearchRequest.class))).thenReturn(List.of(new Document("办理材料包括身份证。",
                Map.of("title", "测试政策"))));
        var subscriptions = new AtomicInteger();
        ChatModel hanging = new ChatModel() {
            @Override public ChatResponse call(Prompt request) { return new ChatResponse(List.of()); }
            @Override public Flux<ChatResponse> stream(Prompt request) { subscriptions.incrementAndGet(); return Flux.never(); }
        };
        var memory = MessageWindowChatMemory.builder().build();
        var quick = mock(QuickAnswerQueryRewriter.class);
        when(quick.rewrite(anyString(), anyList())).thenAnswer(invocation ->
                new QuickAnswerQueryRewriter.Result(invocation.getArgument(0), false, 0, "ok", REWRITE_MODEL));
        var service = new PolicyEvidenceService(store, rewriter, 5, 0.6);
        var app = new PolicyApp(hanging, memory, service, quick, PolicyResearchService.local(service), 80, 60);

        var error = assertThrows(PolicyApp.GenerationTimeoutException.class,
                () -> app.streamAnswer("北京市需要什么材料？", "timeout-first", hanging).collectList().block());
        assertEquals("FIRST_CHUNK_TIMEOUT", error.reason());
        assertEquals(2, subscriptions.get(), "尚未输出正文时应复用证据重试一次");
    }

    @Test void generationKeepsEmittedTextAndDoesNotRetryAfterIdleTimeout() {
        VectorStore store = mock(VectorStore.class);
        QueryRewriter rewriter = mock(QueryRewriter.class);
        when(rewriter.doQueryRewrite(any())).thenReturn("查询");
        when(store.similaritySearch(any(SearchRequest.class))).thenReturn(List.of(new Document("办理材料包括身份证。",
                Map.of("title", "测试政策"))));
        var subscriptions = new AtomicInteger();
        ChatModel stallsAfterFirstSentence = new ChatModel() {
            @Override public ChatResponse call(Prompt request) { return new ChatResponse(List.of()); }
            @Override public Flux<ChatResponse> stream(Prompt request) {
                subscriptions.incrementAndGet();
                return Flux.concat(Flux.just(new ChatResponse(List.of(new Generation(new AssistantMessage("已经输出的第一句。"))))),
                        Flux.never());
            }
        };
        var memory = MessageWindowChatMemory.builder().build();
        var quick = mock(QuickAnswerQueryRewriter.class);
        when(quick.rewrite(anyString(), anyList())).thenAnswer(invocation ->
                new QuickAnswerQueryRewriter.Result(invocation.getArgument(0), false, 0, "ok", REWRITE_MODEL));
        var service = new PolicyEvidenceService(store, rewriter, 5, 0.6);
        var app = new PolicyApp(stallsAfterFirstSentence, memory, service, quick,
                PolicyResearchService.local(service), 300, 60);
        var emitted = new StringBuilder();
        var error = assertThrows(PolicyApp.GenerationTimeoutException.class,
                () -> app.streamAnswer("北京市需要什么材料？", "timeout-idle", stallsAfterFirstSentence)
                        .doOnNext(event -> {
                            if (event.event() == null && event.data() != null) emitted.append(event.data());
                        }).collectList().block());
        assertEquals("IDLE_TIMEOUT", error.reason());
        assertEquals("已经输出的第一句。", emitted.toString());
        assertEquals(1, subscriptions.get(), "已经输出正文后不得自动重跑拼接");
    }

    @Test void writingModeDraftsWithWritingSkillWithoutRequiringEvidence() {
        VectorStore store = mock(VectorStore.class);
        QueryRewriter rewriter = mock(QueryRewriter.class);
        var model = new RecordingModel("关于测试事项的通知（草稿）");
        var memory = MessageWindowChatMemory.builder().build();
        var app = policyApp(model, memory, new PolicyEvidenceService(store, rewriter, 5, 0.6));
        var events = app.streamWriting("请写一篇公文，主题是测试", "writing-chat", model, memory, null, "通知").collectList().block();
        assertNotNull(events);
        assertEquals("关于测试事项的通知（草稿）", events.getLast().data());
        verifyNoInteractions(store, rewriter);
        var system = model.prompt.get().getInstructions().stream().map(m -> m.getText()).reduce("", String::concat);
        assertTrue(system.contains("公文写作"));
        assertTrue(system.contains("本次指定文种/场景：通知"));
        assertFalse(system.contains("webSearchAdvanced"));
        assertFalse(system.contains("doTerminate"));
    }

    @Test void governmentReaderRejectsUnscopedAndDisguisedSources() {
        assertEquals("rsj.beijing.gov.cn", GovernmentWebReaderTool.officialUri("https://rsj.beijing.gov.cn/a").getHost());
        for (String url : List.of("http://127.0.0.1/a", "file:///etc/passwd", "https://gov.cn.evil.example/a",
                "https://user:pass@beijing.gov.cn/a", "https://beijing.gov.cn:1234/a")) {
            assertThrows(IllegalArgumentException.class, () -> GovernmentWebReaderTool.officialUri(url));
        }
    }

    @Test void answerPromptCarriesEffectivenessRulesAndSourcesExposeStatus() {
        VectorStore store = mock(VectorStore.class);
        QueryRewriter rewriter = mock(QueryRewriter.class);
        when(rewriter.doQueryRewrite(any())).thenReturn("查询");
        when(store.similaritySearch(any(SearchRequest.class))).thenReturn(List.of(new Document("该规定自2026年12月28日起施行。",
                Map.of("title", "烟草制品零售点合理布局规定", "validity_status", "VALID",
                        "implementation_date", "2026-12-28", "source_url", "https://example.gov.cn/a"))));
        var model = new RecordingModel("尚未施行 [E1]");
        var memory = MessageWindowChatMemory.builder().build();
        var app = policyApp(model, memory, new PolicyEvidenceService(store, rewriter, 5, 0.6));
        var events = app.streamAnswer("北京市烟草制品零售点规定生效了吗？", "effect-chat", model, memory, null,
                java.time.LocalDate.of(2026, 12, 16)).collectList().block();
        assertNotNull(events);
        var sources = (List<?>) events.getFirst().data();
        var first = (Map<?, ?>) sources.getFirst();
        assertEquals("NOT_YET_EFFECTIVE", first.get("effectiveStatus"));
        assertTrue(String.valueOf(first.get("effectiveBasis")).contains("2026-12-28"));
        assertEquals("2026-12-16", first.get("effectiveAsOf"));
        var system = model.prompt.get().getInstructions().stream().map(m -> m.getText()).reduce("", String::concat);
        assertTrue(system.contains("时效判断规则"));
        assertTrue(system.contains("时效标注（截至 " + first.get("effectiveAsOf") + "） 尚未施行"));
        assertTrue(system.contains("资料未收录施行或废止日期"));
        assertTrue(system.contains("不要主动附加时效提示"));
        assertTrue(system.contains("无法确认现行效力"));
        assertTrue(system.contains("回答格式规则"));
        assertTrue(system.contains("不再用文字逐条复述"));
        assertTrue(system.contains("节点总数控制在 8 个以内"));
        assertTrue(system.contains("严禁向用户提及"), "提示词应禁止向用户暴露摘要/压缩等内部机制");
    }

    @Test void explicitAsOfControlsBoundaryEffectiveness() {
        VectorStore store = mock(VectorStore.class);
        QueryRewriter rewriter = mock(QueryRewriter.class);
        when(rewriter.doQueryRewrite(any())).thenReturn("查询");
        when(store.similaritySearch(any(SearchRequest.class))).thenReturn(List.of(new Document("本规定自2026年12月28日起施行。",
                Map.of("title", "烟草制品零售点合理布局规定", "validity_status", "VALID",
                        "implementation_date", "2026-12-28"))));
        var model = new RecordingModel("自基准日已施行 [E1]");
        var memory = MessageWindowChatMemory.builder().build();
        var app = policyApp(model, memory, new PolicyEvidenceService(store, rewriter, 5, 0.6));
        var events = app.streamAnswer("北京市烟草制品零售点规定生效了吗？", "asof-chat", model, memory, null,
                java.time.LocalDate.of(2026, 12, 28)).collectList().block();
        assertNotNull(events);
        var first = (Map<?, ?>) ((List<?>) events.getFirst().data()).getFirst();
        assertEquals("EFFECTIVE", first.get("effectiveStatus"));
        assertEquals("2026-12-28", first.get("effectiveAsOf"));
        var system = model.prompt.get().getInstructions().stream().map(m -> m.getText()).reduce("", String::concat);
        assertTrue(system.contains("本次请求日期：2026-12-28"));
        assertTrue(system.contains("时效标注（截至 2026-12-28） 已施行（依据：实施日期 2026-12-28）"));
    }

    @Test void wrongCitationIsCorrectedInStreamedAnswer() {
        VectorStore store = mock(VectorStore.class);
        QueryRewriter rewriter = mock(QueryRewriter.class);
        when(rewriter.doQueryRewrite(any())).thenReturn("查询");
        when(store.similaritySearch(any(SearchRequest.class))).thenReturn(List.of(
                new Document("（二）户口转至外区的；", Map.of("title", "停止情形")),
                new Document("第十三条 本办法自发布之日起执行，按照原政策享受期未满人员享受至期满。", Map.of("title", "过渡条款"))));
        var model = new RecordingModel("如果您属于原政策享受期未满的人员，则该办法规定这类人员按原政策享受至期满[E1]。");
        var memory = MessageWindowChatMemory.builder().build();
        var app = policyApp(model, memory, new PolicyEvidenceService(store, rewriter, 5, 0.6));
        var events = app.streamAnswer("北京市旧办法过渡怎么规定？", "cite-chat", model).collectList().block();
        assertNotNull(events);
        String answer = events.stream().filter(e -> e.event() == null).map(e -> e.data().toString()).reduce("", String::concat);
        assertTrue(answer.endsWith("享受至期满[E2]。"), answer);
        assertFalse(answer.contains("[E1]"), answer);
    }

    @Test void answerAndAnalysisSkillsShareEligibilityAndMaterialsRules() {
        VectorStore store = mock(VectorStore.class);
        QueryRewriter rewriter = mock(QueryRewriter.class);
        when(rewriter.doQueryRewrite(any())).thenReturn("query");
        when(store.similaritySearch(any(SearchRequest.class))).thenReturn(List.of(new Document("第二条 申请条件与材料说明",
                Map.of("title", "政策", "source_url", "https://rsj.beijing.gov.cn/policy"))));
        var model = new RecordingModel("初步符合 [E1]");
        var memory = MessageWindowChatMemory.builder().build();
        var app = policyApp(model, memory,
                new PolicyEvidenceService(store, rewriter, 5, 0.6));

        app.streamAnswer("我能不能申请北京市住房补贴？", "eligibility-qa", model).blockLast();
        String qaSystem = model.prompt.get().getInstructions().stream()
                .map(message -> message.getText()).reduce("", String::concat);
        assertTrue(qaSystem.contains("初步符合"));
        assertTrue(qaSystem.contains("逐项对照"));

        var researchModel = new RecordingModel("初步符合 [E1]",
                "tool:search_knowledge|{\"query\":\"我能不能申请\"}");
        app.streamAnalysis("我能不能申请北京市住房补贴？", "eligibility-research", researchModel, memory).blockLast();
        String researchSystem = researchModel.prompt.get().getInstructions().stream()
                .map(message -> message.getText()).reduce("", String::concat);
        assertTrue(researchSystem.contains("必要信息缺失时说明暂不能判断"));
        assertTrue(researchSystem.contains("按原文列名称、要求和条件性材料"));
        assertTrue(researchSystem.contains("准确标注已查到的市级或上级政策口径"));
    }
}

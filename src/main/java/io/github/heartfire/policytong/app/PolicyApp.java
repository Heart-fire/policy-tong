package io.github.heartfire.policytong.app;

import io.github.heartfire.policytong.policy.agent.AgentStep;
import io.github.heartfire.policytong.policy.chat.ConversationContextCompressor;
import io.github.heartfire.policytong.policy.kb.KbScope;
import io.github.heartfire.policytong.policy.model.PolicyModelRouter;
import io.github.heartfire.policytong.policy.retrieval.CitationCorrector;
import io.github.heartfire.policytong.policy.retrieval.PolicyEvidenceService;
import io.github.heartfire.policytong.policy.retrieval.PolicyResearchService;
import io.github.heartfire.policytong.policy.retrieval.QuickAnswerQueryRewriter;
import io.github.heartfire.policytong.policy.skill.Skill;
import io.github.heartfire.policytong.policy.skill.SkillMatchContext;
import io.github.heartfire.policytong.policy.skill.SkillMode;
import io.github.heartfire.policytong.policy.skill.SkillRegistry;
import io.github.heartfire.policytong.prompt.PromptRegistry;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

/** 根据模式加载对应 Skill；问答与深度分析只基于已入库知识库，写作模式不依赖检索。 */
@Component
public class PolicyApp {
    private PolicyModelRouter modelRouter;

    @org.springframework.beans.factory.annotation.Autowired
    void setModelRouter(PolicyModelRouter modelRouter) {
        this.modelRouter = modelRouter;
    }
    private static final String QA_PROMPT = "system/qa";
    private static final String RESEARCH_PROMPT = "system/research";
    private static final String SMALL_TALK_PROMPT = "system/small-talk";

    private final ChatModel defaultModel;
    private final ChatMemory chatMemory;
    private final PolicyEvidenceService evidenceService;
    private final PolicyResearchService researchService;
    private final QuickAnswerQueryRewriter quickAnswerRewriter;
    private final SkillRegistry skillRegistry;
    private final ConversationContextCompressor contextCompressor;
    @org.springframework.beans.factory.annotation.Value("${policy.generation.first-chunk-timeout-ms:60000}")
    private long generationFirstChunkTimeoutMs = 60_000;
    @org.springframework.beans.factory.annotation.Value("${policy.generation.idle-timeout-ms:30000}")
    private long generationIdleTimeoutMs = 30_000;

    public record StreamEvent(String event, Object data) { }

    /** 最终生成阶段的首块/流空闲超时；reason 为 FIRST_CHUNK_TIMEOUT 或 IDLE_TIMEOUT。 */
    public static final class GenerationTimeoutException extends RuntimeException {
        private final String reason;
        public GenerationTimeoutException(String reason, Throwable cause) {
            super(reason, cause);
            this.reason = reason;
        }
        public String reason() { return reason; }
    }

    public PolicyApp(@Qualifier("dashScopeChatModel") ChatModel defaultModel,
                     ChatMemory chatMemory, PolicyEvidenceService evidenceService, QuickAnswerQueryRewriter quickAnswerRewriter) {
        this(defaultModel, chatMemory, evidenceService, quickAnswerRewriter, PolicyResearchService.local(evidenceService));
    }

    public PolicyApp(@Qualifier("dashScopeChatModel") ChatModel defaultModel,
                     ChatMemory chatMemory, PolicyEvidenceService evidenceService, QuickAnswerQueryRewriter quickAnswerRewriter,
                     PolicyResearchService researchService) {
        this(defaultModel, chatMemory, evidenceService, quickAnswerRewriter, researchService,
                SkillRegistry.local(3));
    }

    public PolicyApp(@Qualifier("dashScopeChatModel") ChatModel defaultModel,
                     ChatMemory chatMemory, PolicyEvidenceService evidenceService, QuickAnswerQueryRewriter quickAnswerRewriter,
                     PolicyResearchService researchService, SkillRegistry skillRegistry) {
        this(defaultModel, chatMemory, evidenceService, quickAnswerRewriter, researchService, skillRegistry,
                ConversationContextCompressor.disabled());
    }

    @org.springframework.beans.factory.annotation.Autowired
    public PolicyApp(@Qualifier("dashScopeChatModel") ChatModel defaultModel,
                     ChatMemory chatMemory, PolicyEvidenceService evidenceService, QuickAnswerQueryRewriter quickAnswerRewriter,
                     PolicyResearchService researchService, SkillRegistry skillRegistry,
                     ConversationContextCompressor contextCompressor) {
        this.defaultModel = defaultModel;
        this.chatMemory = chatMemory;
        this.evidenceService = evidenceService;
        this.quickAnswerRewriter = quickAnswerRewriter;
        this.researchService = researchService;
        this.skillRegistry = skillRegistry;
        this.contextCompressor = contextCompressor == null ? ConversationContextCompressor.disabled() : contextCompressor;
    }

    /** 测试用：显式配置最终生成阶段的首块与流空闲超时。 */
    public PolicyApp(ChatModel defaultModel, ChatMemory chatMemory, PolicyEvidenceService evidenceService,
                     QuickAnswerQueryRewriter quickAnswerRewriter, PolicyResearchService researchService,
                     long generationFirstChunkTimeoutMs, long generationIdleTimeoutMs) {
        this(defaultModel, chatMemory, evidenceService, quickAnswerRewriter, researchService);
        this.generationFirstChunkTimeoutMs = Math.max(1L, generationFirstChunkTimeoutMs);
        this.generationIdleTimeoutMs = Math.max(1L, generationIdleTimeoutMs);
    }

    public Flux<StreamEvent> streamAnswer(String question, String conversationId, ChatModel model) {
        return streamAnswer(question, conversationId, model, chatMemory);
    }

    /** 快速回答：检索已入库资料并严格按证据作答。 */
    public Flux<StreamEvent> streamAnswer(String question, String conversationId, ChatModel model, ChatMemory memory) {
        return streamAnswer(question, conversationId, model, memory, null);
    }

    public Flux<StreamEvent> streamAnswer(String question, String conversationId, ChatModel model,
                                          ChatMemory memory, ChatOptions options) {
        return streamAnswer(question, conversationId, model, memory, options, null);
    }

    /** 指定基准日（为空则按服务时区当天），用于时效问答与评测。 */
    public Flux<StreamEvent> streamAnswer(String question, String conversationId, ChatModel model,
                                          ChatMemory memory, ChatOptions options, LocalDate asOf) {
        return streamAnswer(question, conversationId, model, memory, options, asOf, KbScope.defaultPolicy());
    }

    public Flux<StreamEvent> streamAnswer(String question, String conversationId, ChatModel model,
                                          ChatMemory memory, ChatOptions options, LocalDate asOf, KbScope scope) {
        return streamAnswer(question, conversationId, model, memory, options, asOf, scope, null);
    }

    /** 带检索诊断回调的快速回答；诊断回调在检索完成后触发，不改变 SSE 事件序列。 */
    public Flux<StreamEvent> streamAnswer(String question, String conversationId, ChatModel model,
                                          ChatMemory memory, ChatOptions options, LocalDate asOf, KbScope scope,
                                          java.util.function.Consumer<java.util.Map<String, Object>> diagnosticsListener) {
        return streamAnswer(question, conversationId, model, memory, options, asOf, scope, diagnosticsListener, false);
    }

    public Flux<StreamEvent> streamAnswer(String question, String conversationId, ChatModel model,
                                          ChatMemory memory, ChatOptions options, LocalDate asOf, KbScope scope,
                                          java.util.function.Consumer<java.util.Map<String, Object>> diagnosticsListener,
                                          boolean enableWebSearch) {
        return streamAnswer(question, conversationId, model, memory, options, asOf, scope, diagnosticsListener,
                enableWebSearch, true);
    }

    public Flux<StreamEvent> streamAnswer(String question, String conversationId, ChatModel model,
                                          ChatMemory memory, ChatOptions options, LocalDate asOf, KbScope scope,
                                          java.util.function.Consumer<java.util.Map<String, Object>> diagnosticsListener,
                                          boolean enableWebSearch, boolean allowModelFallback) {
        if (scope == null) throw new IllegalArgumentException("知识库范围不能为空");
        return Flux.defer(() -> {
            var compressed = contextCompressor.compress(conversationId, question, memory.get(conversationId));
            var history = compressed.history();
            var rewrite = quickAnswerRewriter.rewrite(question, history);
            var diagnostics = new java.util.LinkedHashMap<String, Object>();
            diagnostics.put("allowModelFallback", allowModelFallback);
            diagnostics.put("rewriteMs", rewrite.elapsedMs());
            diagnostics.put("rewriteTimedOut", "timeout".equals(rewrite.status()));
            diagnostics.put("rewriteStatus", rewrite.status());
            diagnostics.put("rewriteModel", rewrite.modelId());
            diagnostics.put("intents", rewrite.intents().stream().sorted().toList());
            diagnostics.put("rewrittenQuery", rewrite.query());
            diagnostics.put("rewrittenRegions", rewrite.scope().regions());
            diagnostics.put("rewrittenScope", rewrite.scope().national() ? "national" : rewrite.scope().unresolved() ? "unresolved" : "local");
            Flux<StreamEvent> output;
            String promptId = QA_PROMPT;
            if (rewrite.smallTalk()) {
                output = smallTalkAnswer(question, model, options, history);
                promptId = SMALL_TALK_PROMPT;
            } else if (rewrite.mustClarify()) {
                diagnostics.put("policySourceRoute", "clarification");
                output = clarification(rewrite);
            } else if (enableWebSearch) {
                putHistoryDiagnostics(diagnostics, compressed);
                var shared = withPromptVersions(diagnostics, QA_PROMPT);
                if (diagnosticsListener != null) diagnosticsListener.accept(shared);
                output = researchService.quickAnswerWithWeb(question, rewrite, asOf == null ? todayDate() : asOf, scope)
                        .concatMap(update -> switch (update) {
                            case PolicyResearchService.Trace trace -> Flux.just(new StreamEvent("step", trace.step().toMap()));
                            case PolicyResearchService.Result result -> {
                                shared.putAll(result.bundle().diagnostics());
                                yield answerWithEvidence(question, model, options, QA_PROMPT, result.bundle(), history, rewrite, shared);
                            }
                            case PolicyResearchService.Step ignored -> Flux.empty();
                        });
                return rememberTurn(output, memory, conversationId, question);
            } else if (!evidenceService.canSearch(scope, rewrite.scope(), rewrite.query(), SkillMode.QA, skillRegistry)) {
                diagnostics.put("policySourceRoute", "outside_coverage");
                output = Flux.just(new StreamEvent("sources", List.of()), new StreamEvent(null,
                        "当前知识库没有覆盖你要查的地区或适用范围。可以开启联网搜索，查找相关官方资料。"));
            } else {
                var bundle = evidenceService.retrieveQuickAnswer(question, rewrite, asOf == null ? todayDate() : asOf,
                        scope, skillRegistry);
                diagnostics.putAll(bundle.diagnostics());
                output = answerWithEvidence(question, model, options, QA_PROMPT, bundle,
                        history, rewrite, diagnostics);
            }
            putHistoryDiagnostics(diagnostics, compressed);
            if (diagnosticsListener != null) diagnosticsListener.accept(withPromptVersions(diagnostics, promptId));
            return rememberTurn(output, memory, conversationId, question);
        });
    }

    /** 深度分析：按证据缺口在已发布知识库内继续查证。 */
    public Flux<StreamEvent> streamAnalysis(String question, String conversationId, ChatModel model, ChatMemory memory) {
        return streamAnalysis(question, conversationId, model, memory, null);
    }

    public Flux<StreamEvent> streamAnalysis(String question, String conversationId, ChatModel model,
                                            ChatMemory memory, ChatOptions options) {
        return streamAnalysis(question, conversationId, model, memory, options, null);
    }

    public Flux<StreamEvent> streamAnalysis(String question, String conversationId, ChatModel model,
                                            ChatMemory memory, ChatOptions options, LocalDate asOf) {
        return streamAnalysis(question, conversationId, model, memory, options, asOf, KbScope.defaultPolicy());
    }

    public Flux<StreamEvent> streamAnalysis(String question, String conversationId, ChatModel model,
                                            ChatMemory memory, ChatOptions options, LocalDate asOf, KbScope scope) {
        return streamAnalysis(question, conversationId, model, memory, options, asOf, scope, null);
    }

    public Flux<StreamEvent> streamAnalysis(String question, String conversationId, ChatModel model,
                                            ChatMemory memory, ChatOptions options, LocalDate asOf, KbScope scope,
                                            java.util.function.Consumer<java.util.Map<String, Object>> diagnosticsListener) {
        return streamAnalysis(question, conversationId, model, memory, options, asOf, scope, diagnosticsListener, false);
    }

    public Flux<StreamEvent> streamAnalysis(String question, String conversationId, ChatModel model,
                                            ChatMemory memory, ChatOptions options, LocalDate asOf, KbScope scope,
                                            java.util.function.Consumer<java.util.Map<String, Object>> diagnosticsListener,
                                            boolean enableWebSearch) {
        return streamAnalysis(question, conversationId, model, memory, options, asOf, scope, diagnosticsListener,
                enableWebSearch, true);
    }

    public Flux<StreamEvent> streamAnalysis(String question, String conversationId, ChatModel model,
                                            ChatMemory memory, ChatOptions options, LocalDate asOf, KbScope scope,
                                            java.util.function.Consumer<java.util.Map<String, Object>> diagnosticsListener,
                                            boolean enableWebSearch, boolean allowModelFallback) {
        return streamResearchWithEvidence(question, conversationId, model, memory, options, asOf, scope,
                diagnosticsListener, enableWebSearch, allowModelFallback);
    }

    /** 公文写作：按公文写作 Skill 起草，不强制要求知识库命中证据。 */
    public Flux<StreamEvent> streamWriting(String question, String conversationId, ChatModel model, ChatMemory memory) {
        return streamWriting(question, conversationId, model, memory, null);
    }

    public Flux<StreamEvent> streamWriting(String question, String conversationId, ChatModel model,
                                           ChatMemory memory, ChatOptions options) {
        return streamWriting(question, conversationId, model, memory, options, null);
    }

    public Flux<StreamEvent> streamWriting(String question, String conversationId, ChatModel model,
                                           ChatMemory memory, ChatOptions options, String writingType) {
        return Flux.defer(() -> {
            var matched = skillRegistry.match(SkillMatchContext.forWriting(writingType));
            String writingSystem = skillRegistry.guidance(matched, writingType);
            if (writingSystem.isBlank()) {
                throw new IllegalStateException("写作模式缺少可用 Skill：gongwen-writing");
            }
            String typeLine = writingType == null || writingType.isBlank()
                    ? ""
                    : PromptRegistry.render("dynamic/writing-type", java.util.Map.of("writingType", writingType)) + "\n";
            String system = writingSystem + "\n" + PromptRegistry.render("dynamic/writing",
                    java.util.Map.of("writingTypeLine", typeLine, "asOf", today()));
            var compressed = contextCompressor.compress(conversationId, question, memory.get(conversationId));
            var messages = new ArrayList<Message>();
            messages.add(new SystemMessage(withMemoryBoundary(system)));
            messages.addAll(compressed.history());
            messages.add(new UserMessage(question));
            var prompt = new Prompt(messages, options);
            Flux<StreamEvent> output = Flux.just(new StreamEvent("sources", List.of()))
                    .concatWith(ChatClient.create(model).prompt(prompt).stream().content()
                            .map(chunk -> new StreamEvent(null, chunk)));
            return rememberTurn(output, memory, conversationId, question);
        });
    }

    private Flux<StreamEvent> streamResearchWithEvidence(String question, String conversationId, ChatModel model,
                                                         ChatMemory memory, ChatOptions options, LocalDate asOf, KbScope scope,
                                                         java.util.function.Consumer<java.util.Map<String, Object>> diagnosticsListener,
                                                         boolean enableWebSearch, boolean allowModelFallback) {
        if (scope == null) throw new IllegalArgumentException("知识库范围不能为空");
        // 重写与检索在工作线程执行。
        return Flux.defer(() -> {
            var compressed = contextCompressor.compress(conversationId, question, memory.get(conversationId));
            var window = compressed.history();
            var rewrite = quickAnswerRewriter.rewrite(question, window);
            if (rewrite.smallTalk()) {
                if (diagnosticsListener != null) {
                    var diagnostics = new java.util.LinkedHashMap<String, Object>();
                    diagnostics.put("rewriteMs", rewrite.elapsedMs());
                    diagnostics.put("rewriteStatus", rewrite.status());
                    diagnostics.put("rewriteModel", rewrite.modelId());
                    putHistoryDiagnostics(diagnostics, compressed);
                    diagnosticsListener.accept(withPromptVersions(diagnostics, SMALL_TALK_PROMPT));
                }
                return rememberTurn(smallTalkAnswer(question, model, options, window), memory, conversationId, question);
            }
            if (rewrite.mustClarify()) {
                if (diagnosticsListener != null) {
                    var diagnostics = new LinkedHashMap<String, Object>();
                    diagnostics.put("rewriteMs", rewrite.elapsedMs());
                    diagnostics.put("rewriteStatus", rewrite.status());
                    diagnostics.put("rewriteModel", rewrite.modelId());
                    diagnostics.put("policySourceRoute", "clarification");
                    diagnosticsListener.accept(withPromptVersions(diagnostics, RESEARCH_PROMPT));
                }
                return rememberTurn(clarification(rewrite), memory, conversationId, question);
            }
            LocalDate requestDate = asOf == null ? todayDate() : asOf;
            long researchStarted = System.nanoTime();
            String rewriteSummary = rewrite.query() == null || rewrite.query().isBlank() || rewrite.query().equals(question)
                    ? "保留原问题作为检索问题"
                    : "改写后查询：" + rewrite.query();
            if ("timeout".equals(rewrite.status()) || "error".equals(rewrite.status())) {
                rewriteSummary = "需求梳理未完成（" + rewrite.status() + "），沿用原问题检索";
            }
            AgentStep rewriteStep = AgentStep.completed(0, AgentStep.SKILL, "query-rewrite", "需求梳理",
                    question, rewriteSummary, rewrite.elapsedMs());
            Flux<StreamEvent> rewriteEvent = Flux.just(new StreamEvent("step", rewriteStep.toMap()));
            var webStatus = new java.util.concurrent.atomic.AtomicReference<String>();
            var output = rewriteEvent.concatWith(researchService.investigate(rewrite.query(), rewrite.query(), requestDate,
                            model, options, scope, rewrite.scope(), rewrite.publicSearchQuery(), rewrite.intents(), enableWebSearch,
                            allowModelFallback)
                    .concatMap(update -> switch (update) {
                        case PolicyResearchService.Step step -> Flux.just(new StreamEvent("research_step", step));
                        case PolicyResearchService.Trace trace -> {
                            if ("web_search".equals(trace.step().name()) && !"RUNNING".equals(trace.step().status())) {
                                if ("COMPLETED".equals(trace.step().status())) webStatus.set("completed");
                                else webStatus.compareAndSet(null, "failed");
                            }
                            yield Flux.just(new StreamEvent("step", trace.step().toMap()));
                        }
                        case PolicyResearchService.Result result -> {
                            var diagnostics = new LinkedHashMap<String, Object>(result.bundle().diagnostics());
                            diagnostics.put("allowModelFallback", allowModelFallback);
                            if (enableWebSearch) diagnostics.put("webSearchStatus",
                                    webStatus.get() == null ? "unavailable" : webStatus.get());
                            diagnostics.put("rewriteMs", rewrite.elapsedMs());
                            diagnostics.put("rewriteStatus", rewrite.status());
                            diagnostics.put("rewriteModel", rewrite.modelId());
                            diagnostics.put("intents", rewrite.intents().stream().sorted().toList());
                            diagnostics.put("rewrittenQuery", rewrite.query());
                            diagnostics.put("rewrittenRegions", rewrite.scope().regions());
                            diagnostics.put("rewrittenScope", rewrite.scope().national() ? "national" : rewrite.scope().unresolved() ? "unresolved" : "local");
                            diagnostics.put("researchMs", elapsedMs(researchStarted));
                            putHistoryDiagnostics(diagnostics, compressed);
                            var shared = withPromptVersions(diagnostics, RESEARCH_PROMPT);
                            if (diagnosticsListener != null) diagnosticsListener.accept(shared);
                            yield answerWithEvidence(question, model, options, RESEARCH_PROMPT,
                                    result.bundle(), window, rewrite, shared);
                        }
                    }));
            return rememberTurn(output, memory, conversationId, question);
        });
    }

    private static Flux<StreamEvent> clarification(QuickAnswerQueryRewriter.Result rewrite) {
        String text = rewrite.clarification();
        if (text.isBlank()) {
            text = rewrite.scope().unresolved()
                    ? "请补充你想在哪个城市办理。知道区县也可以一起告诉我，没定区县就说「还没定」。如果只想了解全国统一规定，也可以直接告诉我。"
                    : "你想查哪项政策或办什么事？用自己的话说一下就行。";
        }
        return Flux.just(new StreamEvent("sources", List.of()), new StreamEvent(null, text));
    }

    private static Flux<StreamEvent> rememberTurn(Flux<StreamEvent> output, ChatMemory memory, String id, String question) {
        var answer = new StringBuilder();
        return output.doOnNext(event -> {
            if (event.event() == null && event.data() != null) answer.append(event.data());
        }).doOnComplete(() -> {
            if (!answer.isEmpty()) memory.add(id, List.of(new UserMessage(question), new AssistantMessage(answer.toString())));
        });
    }

    private static void putHistoryDiagnostics(Map<String, Object> diagnostics,
                                              ConversationContextCompressor.Compressed compressed) {
        diagnostics.put("historyRounds", compressed.recentRounds());
        diagnostics.put("historyOlderRounds", compressed.olderRounds());
        diagnostics.put("historySummaryStatus", compressed.status());
        diagnostics.put("historySummaryChars", compressed.summary() == null ? 0 : compressed.summary().length());
        diagnostics.put("historySummaryDegraded", compressed.degraded());
        diagnostics.put("historySummaryCoveredRounds", compressed.coveredRounds());
        diagnostics.put("historySummaryNewRounds", compressed.newRounds());
    }

    private Flux<StreamEvent> answerWithEvidence(String question, ChatModel model, ChatOptions options, String promptId,
                                                 PolicyEvidenceService.Bundle bundle, List<Message> history,
                                                 QuickAnswerQueryRewriter.Result rewrite, Map<String, Object> diagnostics) {
        var sources = bundle.evidence().stream().map(item -> {
            var source = new java.util.LinkedHashMap<String, Object>();
            source.put("id", item.id()); source.put("documentId", item.documentId());
            source.put("title", item.title()); source.put("url", item.sourceUrl());
            source.put("location", item.location());
            source.put("text", item.text());
            source.put("chunkId", item.chunkId()); source.put("versionId", item.versionId());
            source.put("captureId", item.captureId()); source.put("rawSha256", item.rawSha256());
            source.put("publishedAt", item.publishedAt());
            source.put("documentNo", item.documentNo());
            source.put("issuingOrgans", item.issuingOrgans());
            source.put("region", item.region());
            source.put("category", item.category());
            source.put("writtenDate", item.writtenDate());
            source.put("publishDate", item.publishDate());
            source.put("implementationDate", item.implementationDate());
            source.put("abolitionDate", item.abolitionDate());
            source.put("validityStatus", item.validityStatus());
            source.put("validityRaw", item.validityRaw());
            source.put("effectiveAsOf", bundle.asOf().toString());
            source.put("effectiveStatus", item.effectiveStatus());
            source.put("effectiveBasis", item.effectiveBasis());
            return source;
        }).toList();
        Flux<StreamEvent> sourceEvent = Flux.just(new StreamEvent("sources", sources));
        boolean research = RESEARCH_PROMPT.equals(promptId);
        if (bundle.evidence().isEmpty() && bundle.externalResults().isEmpty()) {
            return sourceEvent.concatWithValues(new StreamEvent(null,
                    research ? "本次查证未找到足够依据，暂不能确认当地的具体办理要求。可以在当地政府或政务服务网站核对该事项。"
                            : "本次查证未找到足够依据，暂不能确认具体办理要求。"));
        }
        Flux<StreamEvent> stepEvents;
        if (research) {
            // 深度思考路径步骤由研究阶段实时下发；回答前补充最终分析技能步骤。
            AgentStep analysisSkill = AgentStep.completed(100, AgentStep.SKILL, "policy-analysis",
                    "调用技能：政策深度分析", "基于已核对证据生成回答",
                    "按政策分析技能整理条件、材料与风险并标注引用", 0L);
            stepEvents = Flux.just(new StreamEvent("step", analysisSkill.toMap()));
        } else {
            Map<String, Object> bundleDiagnostics = bundle.diagnostics();
            AgentStep answerSkill = AgentStep.completed(1, AgentStep.SKILL, "policy-answer",
                    "调用技能：政策快速回答", "快速回答模式", "固定检索链路，不调用模型自主工具", 0L);
            AgentStep retrieval = AgentStep.completed(2, AgentStep.RETRIEVAL, "knowledge_hybrid_search",
                    "调用工具：知识库混合检索（固定链路）", String.valueOf(bundleDiagnostics.getOrDefault("rewrittenQuery", "")),
                    retrievalSummary(bundle), bundleDiagnostics.get("retrievalMs") instanceof Number n ? n.longValue() : 0L);
            stepEvents = Flux.just(new StreamEvent("step", answerSkill.toMap()), new StreamEvent("step", retrieval.toMap()));
        }
        String system = PromptRegistry.text(promptId) + "\n\n" + PromptRegistry.render("dynamic/evidence", java.util.Map.of(
                "asOf", bundle.asOf().toString(),
                "citationRule", PromptRegistry.text("rules/citation"),
                "effectivenessRule", PromptRegistry.render("rules/effectiveness", java.util.Map.of(
                        "unknownLabel", io.github.heartfire.policytong.policy.retrieval.PolicyEffectiveness.Status.UNKNOWN.label())),
                "answerFormatRule", PromptRegistry.text("rules/answer-format"),
                "evidence", bundle.context()));
        system = withMemoryBoundary(system);
        SkillMode skillMode = research ? SkillMode.RESEARCH : SkillMode.QA;
        List<Skill> matchedSkills = skillRegistry.match(SkillMatchContext.of(skillMode, rewrite.scope(), rewrite.query(), rewrite.intents()));
        String skillGuidance = skillRegistry.guidance(matchedSkills);
        if (!skillGuidance.isBlank()) {
            system += "\n\n" + skillGuidance;
        }
        if (!matchedSkills.isEmpty()) {
            diagnostics.put("skills", matchedSkills.stream().map(skillRegistry::versionTag).toList());
        }
        var messages = new ArrayList<Message>();
        messages.add(new SystemMessage(system));
        messages.addAll(history);
        String current = question.equals(rewrite.query()) ? question
                : "本轮原话：" + question + "\n消解上下文后的问题：" + rewrite.query();
        messages.add(new UserMessage(current));
        Flux<StreamEvent> output = research ? stepEvents.concatWith(sourceEvent) : sourceEvent.concatWith(stepEvents);
        java.util.function.Function<PolicyModelRouter.Route, Flux<String>> contentFactory = route -> {
            diagnostics.put("generationModel", route.id() == null ? "" : route.id());
            var spec = ChatClient.create(route.model()).prompt(new Prompt(messages, route.options()));
            long[] maxUsage = new long[3];
            var usedRecorded = new AtomicBoolean();
            Runnable recordUsage = () -> {
                if (usedRecorded.compareAndSet(false, true)) mergeUsage(diagnostics, "generation", maxUsage);
            };
            return spec.stream().chatResponse()
                    .doOnNext(response -> captureUsage(response, maxUsage))
                    .map(response -> {
                        String text = response != null && response.getResult() != null
                                && response.getResult().getOutput() != null
                                ? response.getResult().getOutput().getText() : null;
                        return text == null ? "" : text;
                    })
                    .doOnComplete(recordUsage)
                    .doOnError(error -> recordUsage.run())
                    .doOnCancel(recordUsage);
        };
        return output.concatWith(streamGenerated(new PolicyModelRouter.Route(model, options), contentFactory, bundle.evidence(), diagnostics));
    }

    /** 捕获流式响应中的真实 token 用量（同一次流内取最大值，避免每个 chunk 重复累加）。 */
    private static void captureUsage(org.springframework.ai.chat.model.ChatResponse response, long[] max) {
        if (response == null || response.getMetadata() == null) return;
        var usage = response.getMetadata().getUsage();
        if (usage == null) return;
        long prompt = usage.getPromptTokens() == null ? 0L : usage.getPromptTokens();
        long completion = usage.getCompletionTokens() == null ? 0L : usage.getCompletionTokens();
        long total = usage.getTotalTokens() == null ? prompt + completion : usage.getTotalTokens();
        if (prompt > max[0]) max[0] = prompt;
        if (completion > max[1]) max[1] = completion;
        if (total > max[2]) max[2] = total;
    }

    private static void mergeUsage(Map<String, Object> diagnostics, String prefix, long[] max) {
        if (diagnostics == null || (max[0] <= 0 && max[1] <= 0 && max[2] <= 0)) return;
        mergeLong(diagnostics, prefix + "PromptTokens", max[0]);
        mergeLong(diagnostics, prefix + "CompletionTokens", max[1]);
        mergeLong(diagnostics, prefix + "TotalTokens", max[2] > 0 ? max[2] : max[0] + max[1]);
    }

    private static void mergeLong(Map<String, Object> diagnostics, String key, long delta) {
        if (delta <= 0) return;
        Object previous = diagnostics.get(key);
        long base = previous instanceof Number number ? number.longValue() : 0L;
        diagnostics.put(key, base + delta);
    }

    /** 最终生成流：首块与流空闲超时保护；尚未向用户输出正文时在剩余预算内复用同一份证据重试一次。 */
    private Flux<StreamEvent> streamGenerated(PolicyModelRouter.Route primary,
                                              java.util.function.Function<PolicyModelRouter.Route, Flux<String>> contentFactory,
                                              List<PolicyEvidenceService.Evidence> evidence,
                                              Map<String, Object> diagnostics) {
        return Flux.defer(() -> {
            var userTextEmitted = new AtomicBoolean();
            return attemptGeneratedStream(primary, contentFactory, evidence, userTextEmitted, diagnostics)
                    .onErrorResume(error -> {
                        if (userTextEmitted.get()) {
                            return Flux.error(error instanceof GenerationTimeoutException ? error
                                    : new GenerationTimeoutException("STREAM_INTERRUPTED", error));
                        }
                        if (!withinGenerationBudget(diagnostics)) return Flux.error(error);
                        var standby = modelRouter == null || !Boolean.TRUE.equals(diagnostics.get("allowModelFallback")) ? null
                                : modelRouter.standby(PolicyModelRouter.Stage.ANSWER, primary, error);
                        if (standby == null && !(error instanceof GenerationTimeoutException)) return Flux.error(error);
                        diagnostics.put("generationRetried", true);
                        diagnostics.put("firstFailureReason", error instanceof GenerationTimeoutException timeout
                                ? timeout.reason() : error.getClass().getSimpleName());
                        if (standby != null) diagnostics.put("generationFallback", true);
                        return attemptGeneratedStream(standby == null ? primary : standby, contentFactory, evidence,
                                userTextEmitted, diagnostics).onErrorMap(errorAfterRetry ->
                                userTextEmitted.get() && !(errorAfterRetry instanceof GenerationTimeoutException)
                                        ? new GenerationTimeoutException("STREAM_INTERRUPTED", errorAfterRetry) : errorAfterRetry);
                    });
        });
    }

    private Flux<StreamEvent> attemptGeneratedStream(PolicyModelRouter.Route route,
                                                     java.util.function.Function<PolicyModelRouter.Route, Flux<String>> contentFactory,
                                                     List<PolicyEvidenceService.Evidence> evidence,
                                                     AtomicBoolean userTextEmitted,
                                                     Map<String, Object> diagnostics) {
        return Flux.defer(() -> {
            long started = System.nanoTime();
            var receivedAny = new AtomicBoolean();
            var firstUserText = new AtomicBoolean();
            // 超时放在过滤空块之前：上游仍有增量（包括模型推理阶段的空文本块）就算存活，避免误判首块超时。
            Supplier<Flux<String>> guardedSource = () -> contentFactory.apply(route)
                    .timeout(Mono.delay(Duration.ofMillis(Math.max(1L, generationFirstChunkTimeoutMs))),
                            item -> Mono.delay(Duration.ofMillis(Math.max(1L, generationIdleTimeoutMs))))
                    .filter(chunk -> chunk != null && !chunk.isEmpty())
                    .doOnNext(chunk -> {
                        if (receivedAny.compareAndSet(false, true)) {
                            diagnostics.put("modelFirstChunkMs", elapsedMs(started));
                        }
                    })
                    .doOnComplete(() -> diagnostics.put("modelStreamMs", elapsedMs(started)))
                    .onErrorMap(TimeoutException.class, error -> new GenerationTimeoutException(
                            receivedAny.get() ? "IDLE_TIMEOUT" : "FIRST_CHUNK_TIMEOUT", error));
            Flux<String> raw = modelRouter == null ? guardedSource.get() : modelRouter.stream(route, guardedSource);
            return bufferedCitationStream(raw, evidence, () -> {
                if (firstUserText.compareAndSet(false, true)) {
                    diagnostics.put("userFirstTextMs", elapsedMs(started));
                }
                userTextEmitted.set(true);
            }).doFinally(signal -> {
                long previous = diagnostics.get("generationMs") instanceof Number n ? n.longValue() : 0L;
                diagnostics.put("generationMs", previous + elapsedMs(started));
            });
        });
    }

    private static boolean withinGenerationBudget(Map<String, Object> diagnostics) {
        if (diagnostics == null || !(diagnostics.get("remainingBudgetMs") instanceof Number n)) return true;
        return n.longValue() >= 5_000L;
    }

    private static long elapsedMs(long startedNanos) {
        return Math.max(0L, (System.nanoTime() - startedNanos) / 1_000_000);
    }

    private static String retrievalSummary(PolicyEvidenceService.Bundle bundle) {
        Map<String, Object> diagnostics = bundle.diagnostics();
        return "改写查询「" + diagnostics.getOrDefault("rewrittenQuery", "") + "」；向量召回 "
                + diagnostics.getOrDefault("vectorCount", 0) + " + "
                + diagnostics.getOrDefault("originalVectorCount", 0) + " 条，关键词 "
                + diagnostics.getOrDefault("keywordCount", 0) + " 条，扩展 "
                + diagnostics.getOrDefault("expandedCount", 0) + " 条，证据 "
                + bundle.evidence().size() + " 条";
    }

    private static java.util.Map<String, Object> withPromptVersions(java.util.Map<String, Object> diagnostics, String promptId) {
        var merged = diagnostics instanceof LinkedHashMap ? diagnostics
                : new java.util.LinkedHashMap<String, Object>(diagnostics == null ? java.util.Map.of() : diagnostics);
        var versions = new java.util.LinkedHashMap<String, String>();
        var ids = new java.util.ArrayList<String>();
        ids.add(promptId);
        if (SMALL_TALK_PROMPT.equals(promptId)) {
            ids.add(QuickAnswerQueryRewriter.PROMPT_ID);
        } else {
            ids.add("dynamic/evidence");
            if (RESEARCH_PROMPT.equals(promptId)) {
                ids.add(PolicyResearchService.AGENT_PROMPT);
            }
            ids.add(QuickAnswerQueryRewriter.PROMPT_ID);
            ids.add("rules/citation");
            ids.add("rules/effectiveness");
            ids.add("rules/answer-format");
        }
        for (String id : ids) versions.put(id, PromptRegistry.get(id).version());
        if (merged.get("skills") instanceof List<?> skills) {
            for (Object item : skills) {
                String tag = String.valueOf(item);
                int at = tag.indexOf('@');
                if (at > 0 && at + 1 < tag.length()) versions.put("skill/" + tag.substring(0, at), tag.substring(at + 1));
            }
        }
        merged.put("promptVersions", versions);
        return merged;
    }

    /** 寒暄与确认类消息：不做证据检索，结合近期对话由模型自然回应。 */
    private static Flux<StreamEvent> smallTalkAnswer(String question, ChatModel model, ChatOptions options, List<Message> history) {
        var messages = new ArrayList<Message>();
        messages.add(new SystemMessage(withMemoryBoundary(PromptRegistry.text(SMALL_TALK_PROMPT))));
        messages.addAll(history);
        messages.add(new UserMessage(question));
        var spec = ChatClient.create(model).prompt(new Prompt(messages, options));
        return Flux.just(new StreamEvent("sources", List.of()))
                .concatWith(spec.stream().content()
                        .filter(chunk -> chunk != null && !chunk.isEmpty())
                        .map(chunk -> new StreamEvent(null, chunk)));
    }

    /** 按句缓冲流式输出，对明显引错编号的句子做确定性修正后再下发。 */
    private static Flux<StreamEvent> streamWithCitationCorrection(Flux<String> content, List<PolicyEvidenceService.Evidence> evidence) {
        return bufferedCitationStream(content, evidence, () -> { });
    }

    private static Flux<StreamEvent> bufferedCitationStream(Flux<String> content,
                                                            List<PolicyEvidenceService.Evidence> evidence,
                                                            Runnable onText) {
        return Flux.create(sink -> {
            StringBuilder buffer = new StringBuilder();
            var subscription = content.subscribe(chunk -> {
                if (chunk == null || chunk.isEmpty()) return;
                buffer.append(chunk);
                int cut;
                while ((cut = sentenceBoundary(buffer)) > 0) {
                    String sentence = buffer.substring(0, cut);
                    buffer.delete(0, cut);
                    onText.run();
                    sink.next(new StreamEvent(null, CitationCorrector.correct(sentence, evidence)));
                }
            }, sink::error, () -> {
                if (!buffer.isEmpty()) {
                    onText.run();
                    sink.next(new StreamEvent(null, CitationCorrector.correct(buffer.toString(), evidence)));
                }
                sink.complete();
            });
            sink.onDispose(subscription);
        });
    }

    private static int sentenceBoundary(StringBuilder buffer) {
        for (int i = 0; i < buffer.length(); i++) {
            char c = buffer.charAt(i);
            if (c == '。' || c == '！' || c == '？' || c == '!' || c == '?' || c == '\n') return i + 1;
        }
        return -1;
    }

    /** 所有面向用户的回答模式统一追加对话记忆边界规则，禁止暴露摘要/压缩等内部机制。 */
    private static String withMemoryBoundary(String system) {
        return system + "\n\n" + PromptRegistry.text("rules/history-memory");
    }

    private static LocalDate todayDate() {
        return LocalDate.now(ZoneId.of("Asia/Shanghai"));
    }

    private static String today() {
        return todayDate().toString();
    }

    public Flux<String> doChatByStream(String question, String conversationId, ChatModel model) {
        return streamAnswer(question, conversationId, model)
                .filter(event -> event.event() == null).map(event -> event.data().toString());
    }

    public String doChatWithRag(String question, String conversationId) {
        return doChatByStream(question, conversationId, defaultModel).reduce("", String::concat).block();
    }
}

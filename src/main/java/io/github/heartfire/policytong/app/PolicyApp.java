package io.github.heartfire.policytong.app;

import io.github.heartfire.policytong.policy.agent.AgentStep;
import io.github.heartfire.policytong.policy.kb.KbScope;
import io.github.heartfire.policytong.policy.retrieval.CitationCorrector;
import io.github.heartfire.policytong.policy.retrieval.PolicyEvidenceService;
import io.github.heartfire.policytong.policy.retrieval.PolicyResearchService;
import io.github.heartfire.policytong.prompt.PromptRegistry;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.advisor.MessageChatMemoryAdvisor;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;

/** 根据模式加载对应 Skill；问答与深度分析只基于已入库知识库，写作模式不依赖检索。 */
@Component
public class PolicyApp {
    private static final String QA_PROMPT = "system/qa";
    private static final String RESEARCH_PROMPT = "system/research";

    private final ChatModel defaultModel;
    private final ChatMemory chatMemory;
    private final PolicyEvidenceService evidenceService;
    private final PolicyResearchService researchService;

    public record StreamEvent(String event, Object data) { }

    public PolicyApp(@Qualifier("dashScopeChatModel") ChatModel defaultModel,
                     ChatMemory chatMemory, PolicyEvidenceService evidenceService) {
        this.defaultModel = defaultModel;
        this.chatMemory = chatMemory;
        this.evidenceService = evidenceService;
        this.researchService = new PolicyResearchService(evidenceService, PromptRegistry.text("system/research-plan"));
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

    /** 指定基准日（为空则按北京时间当天），用于时效问答与评测。 */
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
        return streamWithEvidence(question, conversationId, model, memory, options, QA_PROMPT, false, asOf, scope, diagnosticsListener);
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
        return streamWithEvidence(question, conversationId, model, memory, options, RESEARCH_PROMPT, true, asOf, scope, diagnosticsListener);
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
            String writingSystem = PromptRegistry.text("system/writing");
            String typeLine = writingType == null || writingType.isBlank()
                    ? ""
                    : PromptRegistry.render("dynamic/writing-type", java.util.Map.of("writingType", writingType)) + "\n";
            String system = writingSystem + "\n" + PromptRegistry.render("dynamic/writing",
                    java.util.Map.of("writingTypeLine", typeLine, "asOf", today()));
            ChatClient client = client(model, memory, system);
            var spec = client.prompt()
                    .system(system)
                    .user(question)
                    .advisors(advisor -> advisor.param(ChatMemory.CONVERSATION_ID, conversationId));
            if (options != null) spec = spec.options(options);
            return Flux.just(new StreamEvent("sources", List.of()))
                    .concatWith(spec.stream().content().map(chunk -> new StreamEvent(null, chunk)));
        });
    }

    private Flux<StreamEvent> streamWithEvidence(String question, String conversationId, ChatModel model,
                                                 ChatMemory memory, ChatOptions options, String promptId,
                                                 boolean research, LocalDate asOf, KbScope scope,
                                                 java.util.function.Consumer<java.util.Map<String, Object>> diagnosticsListener) {
        if (scope == null) throw new IllegalArgumentException("知识库范围不能为空");
        // 重写与检索在工作线程执行。
        return Flux.defer(() -> {
            var history = memory.get(conversationId).stream()
                    .filter(message -> message instanceof org.springframework.ai.chat.messages.UserMessage)
                    .map(org.springframework.ai.chat.messages.Message::getText).toList();
            String retrievalInput = question;
            if (!history.isEmpty()) {
                String previous = String.join("\n", history.subList(Math.max(0, history.size() - 3), history.size()));
                previous = previous.substring(Math.max(0, previous.length() - 4000));
                retrievalInput = "本轮问题：" + question + "\n此前用户补充（仅用于理解本轮问题）：\n" + previous;
            }
            LocalDate requestDate = asOf == null ? todayDate() : asOf;
            if (!research) {
                var bundle = evidenceService.retrieveInScope(retrievalInput, requestDate, question, scope);
                if (diagnosticsListener != null) diagnosticsListener.accept(withPromptVersions(bundle.diagnostics(), promptId));
                return answerWithEvidence(question, conversationId, model, memory, options, promptId, bundle);
            }
            return researchService.investigate(retrievalInput, question, requestDate, model, options, scope)
                    .concatMap(update -> switch (update) {
                        case PolicyResearchService.Step step -> Flux.just(new StreamEvent("research_step", step));
                        case PolicyResearchService.Trace trace -> Flux.just(new StreamEvent("step", trace.step().toMap()));
                        case PolicyResearchService.Result result -> {
                            if (diagnosticsListener != null) diagnosticsListener.accept(withPromptVersions(result.bundle().diagnostics(), promptId));
                            yield answerWithEvidence(question, conversationId, model, memory, options, promptId, result.bundle());
                        }
                    });
        });
    }

    private Flux<StreamEvent> answerWithEvidence(String question, String conversationId, ChatModel model,
                                                 ChatMemory memory, ChatOptions options, String promptId,
                                                 PolicyEvidenceService.Bundle bundle) {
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
        if (bundle.evidence().isEmpty()) {
            return sourceEvent.concatWithValues(new StreamEvent(null,
                    "当前资料未找到足够依据，暂不能给出确定的政策条件或材料清单。请补充具体事项、地区和办理时间，或核对官方办事指南。"));
        }
        boolean research = RESEARCH_PROMPT.equals(promptId);
        Flux<StreamEvent> stepEvents;
        if (research) {
            // 深度思考路径步骤由研究阶段实时下发；回答前补充最终分析技能步骤。
            AgentStep analysisSkill = AgentStep.completed(100, AgentStep.SKILL, "beijing-policy-analysis",
                    "调用技能：政策深度分析", "基于已核对证据生成回答",
                    "按政策分析技能整理条件、材料与风险并标注引用", 0L);
            stepEvents = Flux.just(new StreamEvent("step", analysisSkill.toMap()));
        } else {
            Map<String, Object> diagnostics = bundle.diagnostics();
            AgentStep answerSkill = AgentStep.completed(1, AgentStep.SKILL, "beijing-policy-answer",
                    "调用技能：政策快速回答", "快速回答模式", "固定检索链路，不调用模型自主工具", 0L);
            AgentStep retrieval = AgentStep.completed(2, AgentStep.RETRIEVAL, "knowledge_hybrid_search",
                    "调用工具：知识库混合检索（固定链路）", String.valueOf(diagnostics.getOrDefault("rewrittenQuery", "")),
                    retrievalSummary(bundle), diagnostics.get("retrievalMs") instanceof Number n ? n.longValue() : 0L);
            stepEvents = Flux.just(new StreamEvent("step", answerSkill.toMap()), new StreamEvent("step", retrieval.toMap()));
        }
        String system = PromptRegistry.text(promptId) + "\n\n" + PromptRegistry.render("dynamic/evidence", java.util.Map.of(
                "asOf", bundle.asOf().toString(),
                "citationRule", PromptRegistry.text("rules/citation"),
                "effectivenessRule", PromptRegistry.render("rules/effectiveness", java.util.Map.of(
                        "unknownLabel", io.github.heartfire.policytong.policy.retrieval.PolicyEffectiveness.Status.UNKNOWN.label())),
                "answerFormatRule", PromptRegistry.text("rules/answer-format"),
                "evidence", bundle.context()));
        ChatClient client = client(model, memory, system);
        var spec = client.prompt()
                .system(system)
                .user(question)
                .advisors(advisor -> advisor.param(ChatMemory.CONVERSATION_ID, conversationId));
        if (options != null) spec = spec.options(options);
        Flux<StreamEvent> output = research ? stepEvents.concatWith(sourceEvent) : sourceEvent.concatWith(stepEvents);
        return output.concatWith(streamWithCitationCorrection(spec.stream().content(), bundle.evidence()));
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
        var merged = new java.util.LinkedHashMap<String, Object>(diagnostics == null ? java.util.Map.of() : diagnostics);
        var versions = new java.util.LinkedHashMap<String, String>();
        var ids = new java.util.ArrayList<String>();
        ids.add(promptId);
        ids.add("dynamic/evidence");
        if (RESEARCH_PROMPT.equals(promptId)) ids.add("system/research-plan");
        ids.add("rules/citation");
        ids.add("rules/effectiveness");
        ids.add("rules/answer-format");
        for (String id : ids) versions.put(id, PromptRegistry.get(id).version());
        merged.put("promptVersions", versions);
        return merged;
    }

    /** 按句缓冲流式输出，对明显引错编号的句子做确定性修正后再下发。 */
    private static Flux<StreamEvent> streamWithCitationCorrection(Flux<String> content, List<PolicyEvidenceService.Evidence> evidence) {
        return Flux.create(sink -> {
            StringBuilder buffer = new StringBuilder();
            var subscription = content.subscribe(chunk -> {
                if (chunk == null || chunk.isEmpty()) return;
                buffer.append(chunk);
                int cut;
                while ((cut = sentenceBoundary(buffer)) > 0) {
                    String sentence = buffer.substring(0, cut);
                    buffer.delete(0, cut);
                    sink.next(new StreamEvent(null, CitationCorrector.correct(sentence, evidence)));
                }
            }, sink::error, () -> {
                if (!buffer.isEmpty()) sink.next(new StreamEvent(null, CitationCorrector.correct(buffer.toString(), evidence)));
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

    private static ChatClient client(ChatModel model, ChatMemory memory, String system) {
        return ChatClient.builder(model)
                .defaultSystem(system)
                .defaultAdvisors(MessageChatMemoryAdvisor.builder(memory).build())
                .build();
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

package io.github.heartfire.policytong.app;

import io.github.heartfire.policytong.policy.kb.KbScope;
import io.github.heartfire.policytong.policy.retrieval.CitationCorrector;
import io.github.heartfire.policytong.policy.retrieval.PolicyEvidenceService;
import io.github.heartfire.policytong.policy.retrieval.PolicyResearchService;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.advisor.MessageChatMemoryAdvisor;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;

/** 根据模式加载对应 Skill；问答与深度分析只基于已入库知识库，写作模式不依赖检索。 */
@Component
public class PolicyApp {
    private static final String ANSWER_SKILL = loadSkill("beijing-policy-answer");
    private static final String ANALYSIS_SKILL = loadSkill("beijing-policy-analysis");
    private static final String WRITING_SKILL = loadSkill("gongwen-writing");
    private static final String CITATION_RULE = "引用规则：每个 [E#] 必须对应本次证据列表中同编号证据的正文，只写单个 [E#] 编号；"
            + "输出前逐句核对引用与正文是否一致，找不到直接对应证据就说明资料未写明，不得硬挂编号；"
            + "证据未明确写出的推论不得写成确定规则。";
    private static final String EFFECTIVENESS_RULE = "时效判断规则：证据中的「时效标注（截至 基准日）」由库内收录的实施日期、废止日期与来源页面有效性标注计算。"
            + "标注为已废止或尚未施行的文件不得作为当前可办理、可申领或继续享受的依据，只能用于说明历史规定或生效时间；"
            + "标注为「" + io.github.heartfire.policytong.policy.retrieval.PolicyEffectiveness.Status.UNKNOWN.label() + "」时，"
            + "不得根据发布日期、文号年份或常识推断其仍然有效或已经失效，回答该文件是否有效时须说明库内未收录明确时效信息、以官方原文或主管部门认定为准。";

    private final ChatModel defaultModel;
    private final ChatMemory chatMemory;
    private final PolicyEvidenceService evidenceService;
    private final PolicyResearchService researchService;

    private static String loadSkill(String name) {
        try (InputStream input = PolicyApp.class.getResourceAsStream("/skills/" + name + "/SKILL.md")) {
            if (input == null) throw new IllegalStateException("未找到流程：" + name);
            return new String(input.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException("无法读取流程：" + name, e);
        }
    }

    public record StreamEvent(String event, Object data) { }

    public PolicyApp(@Qualifier("dashScopeChatModel") ChatModel defaultModel,
                     ChatMemory chatMemory, PolicyEvidenceService evidenceService) {
        this.defaultModel = defaultModel;
        this.chatMemory = chatMemory;
        this.evidenceService = evidenceService;
        this.researchService = new PolicyResearchService(evidenceService, loadSkill("beijing-policy-research-plan"));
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
        return streamWithEvidence(question, conversationId, model, memory, options, ANSWER_SKILL, false, asOf, scope, diagnosticsListener);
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
        return streamWithEvidence(question, conversationId, model, memory, options, ANALYSIS_SKILL, true, asOf, scope, diagnosticsListener);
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
            ChatClient client = client(model, memory, WRITING_SKILL);
            String typeLine = writingType == null || writingType.isBlank()
                    ? ""
                    : "\n本次指定文种/场景：" + writingType + "。请严格按该文种规范起草。";
            String system = WRITING_SKILL + typeLine
                    + "\n本次请求日期（北京时间）：" + today()
                    + "\n本次未检索知识库证据；除用户提供的信息外，政策条款、数据、单位和文号不得编造，缺失项用【待补】标注。";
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
                                                 ChatMemory memory, ChatOptions options, String skill,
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
                if (diagnosticsListener != null) diagnosticsListener.accept(bundle.diagnostics());
                return answerWithEvidence(question, conversationId, model, memory, options, skill, bundle);
            }
            return researchService.investigate(retrievalInput, question, requestDate, model, options, scope)
                    .concatMap(update -> switch (update) {
                        case PolicyResearchService.Step step -> Flux.just(new StreamEvent("research_step", step));
                        case PolicyResearchService.Result result -> {
                            if (diagnosticsListener != null) diagnosticsListener.accept(result.bundle().diagnostics());
                            yield answerWithEvidence(question, conversationId, model, memory, options, skill, result.bundle());
                        }
                    });
        });
    }

    private Flux<StreamEvent> answerWithEvidence(String question, String conversationId, ChatModel model,
                                                 ChatMemory memory, ChatOptions options, String skill,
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
        ChatClient client = client(model, memory, skill);
        var spec = client.prompt()
                .system(skill + "\n本次请求日期（北京时间）：" + bundle.asOf() + "\n" + CITATION_RULE + "\n" + EFFECTIVENESS_RULE
                        + "\n\n本次证据：\n" + bundle.context())
                .user(question)
                .advisors(advisor -> advisor.param(ChatMemory.CONVERSATION_ID, conversationId));
        if (options != null) spec = spec.options(options);
        return sourceEvent.concatWith(streamWithCitationCorrection(spec.stream().content(), bundle.evidence()));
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

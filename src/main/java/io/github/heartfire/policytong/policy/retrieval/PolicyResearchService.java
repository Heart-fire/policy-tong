package io.github.heartfire.policytong.policy.retrieval;

import io.github.heartfire.policytong.policy.agent.AgentConfig;
import io.github.heartfire.policytong.policy.agent.AgentStep;
import io.github.heartfire.policytong.policy.agent.AgentTool;
import io.github.heartfire.policytong.policy.agent.PolicyAgentEngine;
import io.github.heartfire.policytong.policy.agent.ToolContext;
import io.github.heartfire.policytong.policy.agent.ToolRegistry;
import io.github.heartfire.policytong.policy.agent.tools.SearchKnowledgeTool;
import io.github.heartfire.policytong.policy.kb.KbScope;
import io.github.heartfire.policytong.prompt.PromptRegistry;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.prompt.ChatOptions;
import reactor.core.publisher.Flux;

import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 深度思考：基于 PolicyAgentEngine 执行受控 ReAct 工具循环收集证据，
 * 最终证据统一交给 PolicyEvidenceService 组装并由 PolicyApp 按研究提示词流式回答。
 */
@org.springframework.stereotype.Component
public class PolicyResearchService {
    public static final String AGENT_PROMPT = "system/research-agent";

    public sealed interface Update permits Step, Result, Trace { }
    public record Step(String stage, int round, int evidenceCount, List<String> addedChunkIds,
                       String query, String outcome) implements Update { }
    public record Result(PolicyEvidenceService.Bundle bundle) implements Update { }
    public record Trace(AgentStep step) implements Update { }

    private final PolicyEvidenceService evidenceService;
    private final ToolRegistry registry;
    private final PolicyAgentEngine engine;

    @org.springframework.beans.factory.annotation.Autowired
    public PolicyResearchService(PolicyEvidenceService evidenceService, List<AgentTool> tools,
                                 @org.springframework.beans.factory.annotation.Value("${policy.research.max-iterations:6}") int maxIterations,
                                 @org.springframework.beans.factory.annotation.Value("${policy.research.max-tool-calls:8}") int maxToolCalls,
                                 @org.springframework.beans.factory.annotation.Value("${policy.research.time-budget-ms:60000}") long timeBudgetMs) {
        this(evidenceService, tools, new AgentConfig(maxIterations <= 0 ? 6 : Math.min(maxIterations, 20),
                120_000L, 60_000L, 8_000, 4, 2,
                maxToolCalls <= 0 ? 8 : Math.min(maxToolCalls, 20), Math.max(1_000L, timeBudgetMs), 2));
    }

    private PolicyResearchService(PolicyEvidenceService evidenceService, List<AgentTool> tools, AgentConfig config) {
        this.evidenceService = evidenceService;
        this.registry = new ToolRegistry(tools);
        this.engine = new PolicyAgentEngine(config);
    }

    /** 本地测试/无 Spring 场景：仅注册知识库检索工具。 */
    public static PolicyResearchService local(PolicyEvidenceService evidenceService) {
        return new PolicyResearchService(evidenceService, List.of(new SearchKnowledgeTool(evidenceService)), AgentConfig.defaults());
    }

    public Flux<Update> investigate(String question, String currentQuestion, LocalDate asOf,
                                    ChatModel model, ChatOptions options) {
        return investigate(question, currentQuestion, asOf, model, options, KbScope.defaultPolicy());
    }

    public Flux<Update> investigate(String question, String currentQuestion, LocalDate asOf,
                                    ChatModel model, ChatOptions options, KbScope scope) {
        if (scope == null) throw new IllegalArgumentException("知识库范围不能为空");
        String requestedRegion = evidenceService.requestedRegion(currentQuestion);
        LocalDate requestDate = asOf == null ? LocalDate.now(java.time.ZoneId.of("Asia/Shanghai")) : asOf;
        String systemPrompt = PromptRegistry.render(AGENT_PROMPT, Map.of("asOf", requestDate.toString()));
        var context = new ToolContext(scope, requestDate, currentQuestion, requestedRegion);
        var stopPolicy = new ResearchStopPolicy(currentQuestion, requestedRegion);
        long startedNanos = System.nanoTime();
        return engine.run(systemPrompt, question, List.<Message>of(), model, options, registry, context, stopPolicy)
                .concatMap(event -> switch (event) {
                    case PolicyAgentEngine.ToolStart start -> Flux.just(new Trace(start.step()));
                    case PolicyAgentEngine.ToolEnd end -> Flux.just(new Trace(end.step()));
                    case PolicyAgentEngine.ThinkingStep thought -> Flux.just(new Trace(thought.step()));
                    case PolicyAgentEngine.Finished finished -> {
                        Map<String, Object> diagnostics = new LinkedHashMap<>();
                        diagnostics.put("agentRounds", finished.stats().rounds());
                        diagnostics.put("agentLlmCalls", finished.stats().llmCalls());
                        diagnostics.put("agentToolCalls", finished.stats().toolCalls());
                        diagnostics.put("agentFailedToolCalls", finished.stats().failedToolCalls());
                        diagnostics.put("agentDuplicateCalls", finished.stats().duplicateCalls());
                        diagnostics.put("agentDegraded", finished.stats().degraded());
                        diagnostics.put("agentStopReason", finished.stats().stopReason());
                        diagnostics.put("agentGapCount", stopPolicy.gapCount());
                        diagnostics.put("agentCoveredGaps", stopPolicy.coveredGaps(finished.documents()));
                        diagnostics.put("agentMs", (System.nanoTime() - startedNanos) / 1_000_000);
                        var bundle = evidenceService.assembleAgentEvidence(question, currentQuestion, requestDate,
                                finished.documents(), evidenceService.searchLimit(), requestedRegion, diagnostics);
                        yield Flux.just(new Result(bundle));
                    }
                });
    }
}

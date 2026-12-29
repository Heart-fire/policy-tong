package io.github.heartfire.policytong.policy.retrieval;

import io.github.heartfire.policytong.policy.agent.AgentConfig;
import io.github.heartfire.policytong.policy.agent.AgentStep;
import io.github.heartfire.policytong.policy.agent.AgentTool;
import io.github.heartfire.policytong.policy.agent.PolicyAgentEngine;
import io.github.heartfire.policytong.policy.agent.ToolContext;
import io.github.heartfire.policytong.policy.agent.ToolRegistry;
import io.github.heartfire.policytong.policy.agent.tools.SearchKnowledgeTool;
import io.github.heartfire.policytong.policy.context.ContextBudget;
import io.github.heartfire.policytong.policy.kb.KbScope;
import io.github.heartfire.policytong.policy.skill.Skill;
import io.github.heartfire.policytong.policy.skill.SkillMatchContext;
import io.github.heartfire.policytong.policy.skill.SkillMode;
import io.github.heartfire.policytong.policy.skill.SkillRegistry;
import io.github.heartfire.policytong.prompt.PromptRegistry;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.prompt.ChatOptions;
import reactor.core.publisher.Flux;

import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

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
    private final SkillRegistry skillRegistry;

    @org.springframework.beans.factory.annotation.Autowired
    public PolicyResearchService(PolicyEvidenceService evidenceService, List<AgentTool> tools,
                                 @org.springframework.beans.factory.annotation.Value("${policy.research.max-iterations:6}") int maxIterations,
                                 @org.springframework.beans.factory.annotation.Value("${policy.research.max-tool-calls:8}") int maxToolCalls,
                                 @org.springframework.beans.factory.annotation.Value("${policy.research.time-budget-ms:60000}") long timeBudgetMs,
                                 SkillRegistry skillRegistry,
                                 @org.springframework.beans.factory.annotation.Value("${policy.mcp.max-tools-per-run:12}") int maxMcpToolsPerRun,
                                 @org.springframework.beans.factory.annotation.Value("${policy.context.window-tokens:200000}") int contextWindowTokens) {
        this(evidenceService, tools, new AgentConfig(maxIterations <= 0 ? 6 : Math.min(maxIterations, 20),
                120_000L, 60_000L, Math.max(500, ContextBudget.toolResultBudget(contextWindowTokens)), 4, 2,
                maxToolCalls <= 0 ? 8 : Math.min(maxToolCalls, 20), Math.max(1_000L, timeBudgetMs), 2),
                skillRegistry == null ? SkillRegistry.local(3) : skillRegistry, maxMcpToolsPerRun);
    }

    public PolicyResearchService(PolicyEvidenceService evidenceService, List<AgentTool> tools,
                                 int maxIterations, int maxToolCalls, long timeBudgetMs) {
        this(evidenceService, tools, new AgentConfig(maxIterations <= 0 ? 6 : Math.min(maxIterations, 20),
                120_000L, 60_000L, ContextBudget.toolResultBudget(ContextBudget.DEFAULT_CONTEXT_WINDOW_TOKENS), 4, 2,
                maxToolCalls <= 0 ? 8 : Math.min(maxToolCalls, 20), Math.max(1_000L, timeBudgetMs), 2),
                SkillRegistry.local(3), 12);
    }

    private PolicyResearchService(PolicyEvidenceService evidenceService, List<AgentTool> tools, AgentConfig config,
                                  SkillRegistry skillRegistry, int maxMcpToolsPerRun) {
        this.evidenceService = evidenceService;
        this.registry = new ToolRegistry(tools);
        this.engine = new PolicyAgentEngine(config, maxMcpToolsPerRun);
        this.skillRegistry = skillRegistry;
    }

    /** 工具网关（alwaysAvailable）不受 Skill 白名单裁剪；其余工具仍按 Skill 收紧。 */
    private static ToolRegistry withAlwaysAvailable(ToolRegistry narrowed, ToolRegistry base) {
        var merged = new java.util.ArrayList<>(narrowed.all());
        for (AgentTool tool : base.all()) {
            if (tool.alwaysAvailable() && narrowed.get(tool.name()) == null) merged.add(tool);
        }
        return merged.size() == narrowed.all().size() ? narrowed : new ToolRegistry(merged);
    }

    /** 本地测试/无 Spring 场景：仅注册知识库检索工具。 */
    public static PolicyResearchService local(PolicyEvidenceService evidenceService) {
        return new PolicyResearchService(evidenceService, List.of(new SearchKnowledgeTool(evidenceService)),
                AgentConfig.defaults(), SkillRegistry.local(3), 12);
    }

    public Flux<Update> investigate(String question, String currentQuestion, LocalDate asOf,
                                    ChatModel model, ChatOptions options) {
        return investigate(question, currentQuestion, asOf, model, options, KbScope.defaultPolicy());
    }

    public Flux<Update> investigate(String question, String currentQuestion, LocalDate asOf,
                                    ChatModel model, ChatOptions options, KbScope scope) {
        return investigate(question, currentQuestion, asOf, model, options, scope, null, currentQuestion);
    }

    public Flux<Update> investigate(String question, String currentQuestion, LocalDate asOf,
                                    ChatModel model, ChatOptions options, KbScope scope, PolicyQuestionScope policyScope,
                                    String publicQuery) {
        return investigate(question, currentQuestion, asOf, model, options, scope, policyScope, publicQuery, Set.of());
    }

    public Flux<Update> investigate(String question, String currentQuestion, LocalDate asOf,
                                    ChatModel model, ChatOptions options, KbScope scope, PolicyQuestionScope policyScope,
                                    String publicQuery, Set<String> intents) {
        if (scope == null) throw new IllegalArgumentException("知识库范围不能为空");
        String requestedRegion = policyScope == null ? evidenceService.requestedRegion(currentQuestion) : policyScope.singleRegion();
        LocalDate requestDate = asOf == null ? LocalDate.now(java.time.ZoneId.of("Asia/Shanghai")) : asOf;
        List<Skill> matchedSkills = policyScope == null ? List.of()
                : skillRegistry.match(SkillMatchContext.of(SkillMode.RESEARCH, policyScope, currentQuestion, intents));
        String systemPrompt = PromptRegistry.render(AGENT_PROMPT, Map.of("asOf", requestDate.toString()));
        String skillGuidance = skillRegistry.guidance(matchedSkills);
        if (!skillGuidance.isBlank()) {
            systemPrompt += "\n\n" + skillGuidance;
        }
        Set<String> coveredRegions = skillRegistry.coveredRegions(matchedSkills);
        var context = new ToolContext(scope, requestDate, currentQuestion, requestedRegion, policyScope, coveredRegions);
        var stopPolicy = new ResearchStopPolicy(currentQuestion, requestedRegion);
        boolean localAllowed = policyScope == null
                || evidenceService.canSearch(scope, policyScope, currentQuestion, SkillMode.RESEARCH, skillRegistry);
        var availableTools = localAllowed ? registry : new ToolRegistry(registry.all().stream()
                .filter(tool -> !"search_knowledge".equals(tool.name()) && !"read_document_chunk".equals(tool.name())).toList());
        availableTools = withAlwaysAvailable(skillRegistry.narrow(availableTools, matchedSkills), availableTools);
        var sourcePlan = policyScope == null || availableTools.get("web_search") == null ? null
                : new PolicyAgentEngine.SourcePlan(localAllowed && availableTools.get("search_knowledge") != null
                        ? "search_knowledge" : "web_search",
                        currentQuestion.substring(0, Math.min(currentQuestion.length(), 300)),
                        publicQuery.substring(0, Math.min(publicQuery.length(), 300)), stopPolicy::hasApplicableEvidence);
        if (availableTools.isEmpty()) {
            return Flux.just(new Result(new PolicyEvidenceService.Bundle(question, requestDate, List.of(),
                    Map.of("agentStopReason", "no_available_source"))));
        }
        long startedNanos = System.nanoTime();
        java.util.List<PolicyAgentEngine.ModelCallUsage> usages = new java.util.concurrent.CopyOnWriteArrayList<>();
        return engine.run(systemPrompt, question, List.<Message>of(), model, options, availableTools, context, stopPolicy,
                        sourcePlan, usages::add)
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
                        diagnostics.put("researchSourceRoute", localAllowed ? "knowledge_or_web" : "web");
                        diagnostics.put("intents", intents.stream().sorted().toList());
                        diagnostics.put("skills", matchedSkills.stream().map(skillRegistry::versionTag).toList());
                        long promptTokens = usages.stream().mapToLong(PolicyAgentEngine.ModelCallUsage::promptTokens).sum();
                        long completionTokens = usages.stream().mapToLong(PolicyAgentEngine.ModelCallUsage::completionTokens).sum();
                        long totalTokens = usages.stream().mapToLong(PolicyAgentEngine.ModelCallUsage::totalTokens).sum();
                        diagnostics.put("llmPromptTokens", promptTokens);
                        diagnostics.put("llmCompletionTokens", completionTokens);
                        diagnostics.put("llmTotalTokens", totalTokens);
                        diagnostics.put("llmCallsWithUsage", usages.size());
                        java.util.List<Map<String, Object>> callDetails = new java.util.ArrayList<>();
                        int callIndex = 0;
                        for (PolicyAgentEngine.ModelCallUsage usage : usages) {
                            Map<String, Object> detail = new LinkedHashMap<>();
                            detail.put("index", ++callIndex);
                            detail.put("promptTokens", usage.promptTokens());
                            detail.put("completionTokens", usage.completionTokens());
                            detail.put("totalTokens", usage.totalTokens());
                            detail.put("durationMs", usage.durationMs());
                            detail.put("startEpochNanos", usage.startEpochNanos());
                            callDetails.add(detail);
                        }
                        diagnostics.put("llmCallUsages", callDetails);
                        var bundle = evidenceService.assembleAgentEvidence(question, currentQuestion, requestDate,
                                finished.documents().stream().filter(context::accepts).toList(),
                                evidenceService.searchLimit(), requestedRegion, diagnostics);
                        yield Flux.just(new Result(bundle));
                    }
                });
    }
}

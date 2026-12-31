package io.github.heartfire.policytong.policy.retrieval;

import io.github.heartfire.policytong.policy.agent.AgentConfig;
import io.github.heartfire.policytong.policy.agent.AgentStep;
import io.github.heartfire.policytong.policy.agent.AgentTool;
import io.github.heartfire.policytong.policy.agent.PolicyAgentEngine;
import io.github.heartfire.policytong.policy.agent.ToolContext;
import io.github.heartfire.policytong.policy.agent.ToolRegistry;
import io.github.heartfire.policytong.policy.agent.ToolResult;
import io.github.heartfire.policytong.policy.agent.tools.DeepSeekWebFetchTool;
import io.github.heartfire.policytong.policy.agent.tools.SearchKnowledgeTool;
import io.github.heartfire.policytong.policy.context.ContextBudget;
import io.github.heartfire.policytong.policy.kb.KbScope;
import io.github.heartfire.policytong.policy.model.PolicyModelRouter;
import io.github.heartfire.policytong.policy.skill.Skill;
import io.github.heartfire.policytong.policy.skill.SkillMatchContext;
import io.github.heartfire.policytong.policy.skill.SkillMode;
import io.github.heartfire.policytong.policy.skill.SkillRegistry;
import io.github.heartfire.policytong.prompt.PromptRegistry;
import io.github.heartfire.policytong.policy.document.CorpusFiles;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.document.Document;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.time.Duration;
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
    private PolicyModelRouter modelRouter;

    @org.springframework.beans.factory.annotation.Autowired
    void setModelRouter(PolicyModelRouter modelRouter) {
        this.modelRouter = modelRouter;
    }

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

    public Flux<Update> quickAnswerWithWeb(String question, QuickAnswerQueryRewriter.Result rewrite,
                                           LocalDate asOf, KbScope scope) {
        return Flux.defer(() -> {
            long started = System.nanoTime();
            var matched = skillRegistry.match(SkillMatchContext.of(SkillMode.QA, rewrite.scope(), rewrite.query(), rewrite.intents()));
            var context = new ToolContext(scope, asOf, rewrite.query(), rewrite.scope().singleRegion(),
                    rewrite.scope(), skillRegistry.coveredRegions(matched));
            var step = AgentStep.running(3, AgentStep.TOOL, "web_search", "搜索公开政策", "");
            var local = Mono.fromCallable(() -> evidenceService.canSearch(scope, rewrite.scope(), rewrite.query(),
                    SkillMode.QA, skillRegistry) ? evidenceService.quickAnswerCandidates(question, rewrite, scope, skillRegistry)
                    : new PolicyEvidenceService.SearchResult(rewrite.query(), List.of(), Map.of("policySourceRoute", "web")))
                    .subscribeOn(Schedulers.boundedElastic());
            var web = Mono.fromCallable(() -> quickWeb(context, rewrite.publicSearchQuery()))
                    .subscribeOn(Schedulers.boundedElastic())
                    .timeout(Duration.ofSeconds(8))
                    .onErrorReturn(ToolResult.fail("公开搜索暂不可用"));
            return Flux.<Update>just(new Trace(step)).concatWith(Mono.zip(local, web).flatMapMany(pair -> {
                var result = pair.getT2();
                var verified = result.documents().stream().filter(PolicyResearchService::verifiedWebEvidence).toList();
                long elapsed = (System.nanoTime() - started) / 1_000_000;
                var completed = result.success()
                        ? step.completed(verified.isEmpty() ? "未找到可引用的官方原文" : "已取得官方原文", elapsed)
                        : step.failed("公开搜索暂不可用，本次使用已取得的资料", elapsed);
                var details = new LinkedHashMap<>(pair.getT1().diagnostics());
                details.put("webSearchStatus", result.success()
                        ? verified.isEmpty() ? "no_evidence" : "evidence" : "failed");
                var combined = new PolicyEvidenceService.SearchResult(rewrite.query(), pair.getT1().documents(), details);
                var bundle = evidenceService.finishQuickAnswer(question, rewrite, asOf, scope, combined, verified, started);
                return Flux.just(new Trace(completed), new Result(bundle));
            }));
        });
    }

    private ToolResult quickWeb(ToolContext context, String publicQuery) throws Exception {
        var search = registry.get("web_search");
        if (search == null) return ToolResult.fail("公开搜索不可用");
        var arguments = CorpusFiles.JSON.createObjectNode().put("query", publicQuery).put("count", 3).put("needContent", true);
        var found = search.execute(context, arguments);
        var fetch = registry.get("web_fetch");
        if (!found.success() || found.documents().stream().anyMatch(PolicyResearchService::verifiedWebEvidence) || fetch == null
                || !(found.details().get("items") instanceof List<?> items)) return found;
        for (Object item : items) {
            if (item instanceof Map<?, ?> row && row.get("url") instanceof String url && DeepSeekWebFetchTool.officialUrl(url)) {
                return fetch.execute(context, CorpusFiles.JSON.createObjectNode().put("url", url));
            }
        }
        return found;
    }

    private static boolean verifiedWebEvidence(Document document) {
        return Boolean.TRUE.equals(document.getMetadata().get("web_body"))
                && DeepSeekWebFetchTool.officialUrl(String.valueOf(document.getMetadata().get("source_url")));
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
        return investigate(question, currentQuestion, asOf, model, options, scope, policyScope, publicQuery, intents, false);
    }

    public Flux<Update> investigate(String question, String currentQuestion, LocalDate asOf,
                                    ChatModel model, ChatOptions options, KbScope scope, PolicyQuestionScope policyScope,
                                    String publicQuery, Set<String> intents, boolean enableWebSearch) {
        return investigate(question, currentQuestion, asOf, model, options, scope, policyScope, publicQuery,
                intents, enableWebSearch, true);
    }

    public Flux<Update> investigate(String question, String currentQuestion, LocalDate asOf,
                                    ChatModel model, ChatOptions options, KbScope scope, PolicyQuestionScope policyScope,
                                    String publicQuery, Set<String> intents, boolean enableWebSearch, boolean allowModelFallback) {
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
        var allowedTools = new ToolRegistry(registry.all().stream().filter(tool -> switch (tool.name()) {
            case "search_knowledge", "read_document_chunk" -> localAllowed;
            case "web_search", "web_fetch", "mcp_load_tools" -> enableWebSearch;
            default -> false;
        }).toList());
        var availableTools = allowedTools;
        availableTools = withAlwaysAvailable(skillRegistry.narrow(availableTools, matchedSkills), availableTools);
        if (enableWebSearch && allowedTools.get("web_search") != null && availableTools.get("web_search") == null) {
            var tools = new java.util.ArrayList<>(availableTools.all());
            tools.add(allowedTools.get("web_search"));
            availableTools = new ToolRegistry(tools);
        }
        var sourcePlan = !enableWebSearch || policyScope == null ? null : new PolicyAgentEngine.SourcePlan(
                currentQuestion.substring(0, Math.min(currentQuestion.length(), 300)),
                publicQuery == null ? "" : publicQuery);
        if (availableTools.isEmpty()) {
            return Flux.just(new Result(new PolicyEvidenceService.Bundle(question, requestDate, List.of(),
                    Map.of("agentStopReason", "no_available_source"))));
        }
        long startedNanos = System.nanoTime();
        java.util.List<PolicyAgentEngine.ModelCallUsage> usages = new java.util.concurrent.CopyOnWriteArrayList<>();
        var modelUsed = new java.util.concurrent.atomic.AtomicReference<String>("");
        return engine.run(systemPrompt, question, List.<Message>of(), model, options, availableTools, context, stopPolicy,
                        sourcePlan, usages::add, modelRouter, allowModelFallback, modelUsed::set)
                .concatMap(event -> switch (event) {
                    case PolicyAgentEngine.ToolStart start -> Flux.just(new Trace(start.step()));
                    case PolicyAgentEngine.ToolEnd end -> Flux.just(new Trace(end.step()));
                    case PolicyAgentEngine.ThinkingStep thought -> Flux.just(new Trace(thought.step()));
                    case PolicyAgentEngine.Finished finished -> {
                        Map<String, Object> diagnostics = new LinkedHashMap<>();
                        diagnostics.put("agentRounds", finished.stats().rounds());
                        diagnostics.put("agentLlmCalls", finished.stats().llmCalls());
                        diagnostics.put("agentModel", modelUsed.get());
                        diagnostics.put("agentToolCalls", finished.stats().toolCalls());
                        diagnostics.put("agentFailedToolCalls", finished.stats().failedToolCalls());
                        diagnostics.put("agentDuplicateCalls", finished.stats().duplicateCalls());
                        diagnostics.put("agentDegraded", finished.stats().degraded());
                        diagnostics.put("agentStopReason", finished.stats().stopReason());
                        diagnostics.put("agentGapCount", stopPolicy.gapCount());
                        diagnostics.put("agentCoveredGaps", stopPolicy.coveredGaps(finished.documents()));
                        diagnostics.put("agentMs", (System.nanoTime() - startedNanos) / 1_000_000);
                        diagnostics.put("researchSourceRoute", localAllowed
                                ? enableWebSearch ? "knowledge_and_web" : "knowledge" : "web");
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
                            detail.put("model", modelUsed.get());
                            callDetails.add(detail);
                        }
                        diagnostics.put("llmCallUsages", callDetails);
                        var bundle = evidenceService.assembleAgentEvidence(question, currentQuestion, requestDate,
                                finished.documents().stream().filter(context::accepts)
                                        .filter(document -> !"WEB".equals(document.getMetadata().get("source_kind"))
                                                || verifiedWebEvidence(document)).toList(),
                                evidenceService.searchLimit(), requestedRegion, diagnostics);
                        yield Flux.just(new Result(bundle));
                    }
                });
    }
}

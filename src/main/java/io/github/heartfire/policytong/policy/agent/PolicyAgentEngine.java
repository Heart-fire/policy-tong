package io.github.heartfire.policytong.policy.agent;

import io.github.heartfire.policytong.policy.model.PolicyModelRouter;

import com.fasterxml.jackson.databind.JsonNode;
import io.github.heartfire.policytong.policy.document.CorpusFiles;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.document.Document;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import reactor.core.publisher.Flux;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 参考 WeKnora AgentEngine 的核心 ReAct 循环：
 * Think（模型调用 + 瞬时重试）→ Analyze（自然停止/空回复/重复/失败判定）→
 * Act（只读工具并行执行、错误作为 tool 结果返回）→ Observe（追加 tool_calls 与 tool 消息）。
 * 引擎跨请求无状态，事件由 Flux 输出给调用方转 SSE；证据片段随 Finished 交给上层统一编号组装。
 */
public final class PolicyAgentEngine {
    public record Stats(int rounds, int llmCalls, int toolCalls, int failedToolCalls, int duplicateCalls,
                        boolean degraded, String stopReason) { }

    /** 单次 ReAct 轮次模型调用的真实 token 用量（来自模型响应 metadata.usage）。 */
    public record ModelCallUsage(long promptTokens, long completionTokens, long totalTokens, long durationMs,
                                 long startEpochNanos) { }

    public sealed interface Event permits ToolStart, ToolEnd, ThinkingStep, Finished { }
    public record ToolStart(String callId, String toolName, String inputSummary, AgentStep step) implements Event { }
    public record ThinkingStep(AgentStep step) implements Event { }
    public record ToolEnd(String callId, String toolName, AgentStep step, boolean success, int evidenceAdded) implements Event { }
    public record Finished(List<Document> documents, Stats stats) implements Event { }
    public record SourcePlan(String knowledgeQuery, String webQuery) { }

    private record Invocation(AssistantMessage.ToolCall call, AgentTool tool, String callId, JsonNode arguments,
                              String error) { }

    private record Outcome(Invocation invocation, ToolResult result, long durationMs) { }

    private record Expansion(ToolRegistry registry, int addedCount, java.util.Map<String, List<String>> skippedByCall) { }

    private final AgentConfig config;
    private final int maxDynamicTools;

    public PolicyAgentEngine(AgentConfig config) {
        this(config, 12);
    }

    /** maxDynamicTools：单次运行允许通过 DynamicToolProvider 累计加载的工具总数，防止多轮加载撑爆上下文。 */
    public PolicyAgentEngine(AgentConfig config, int maxDynamicTools) {
        this.config = config == null ? AgentConfig.defaults() : config;
        this.maxDynamicTools = maxDynamicTools <= 0 ? 12 : maxDynamicTools;
    }

    public AgentConfig config() {
        return config;
    }

    public Flux<Event> run(String systemPrompt, String userQuestion, List<Message> history, ChatModel model,
                           ChatOptions baseOptions, ToolRegistry registry, ToolContext context) {
        return run(systemPrompt, userQuestion, history, model, baseOptions, registry, context, null);
    }

    /** gapPolicy 非空时：证据缺口全部被官方同事项原文覆盖后提前进入作答，并以缺口是否进展判断停滞。 */
    public Flux<Event> run(String systemPrompt, String userQuestion, List<Message> history, ChatModel model,
                           ChatOptions baseOptions, ToolRegistry registry, ToolContext context,
                           EvidenceGapPolicy gapPolicy) {
        return run(systemPrompt, userQuestion, history, model, baseOptions, registry, context, gapPolicy, null);
    }

    public Flux<Event> run(String systemPrompt, String userQuestion, List<Message> history, ChatModel model,
                           ChatOptions baseOptions, ToolRegistry registry, ToolContext context,
                           EvidenceGapPolicy gapPolicy, SourcePlan sourcePlan) {
        return run(systemPrompt, userQuestion, history, model, baseOptions, registry, context, gapPolicy, sourcePlan, null);
    }

    /** usageListener 非空时，在每次模型调用完成后上报真实 token 用量。 */
    public Flux<Event> run(String systemPrompt, String userQuestion, List<Message> history, ChatModel model,
                           ChatOptions baseOptions, ToolRegistry registry, ToolContext context,
                           EvidenceGapPolicy gapPolicy, SourcePlan sourcePlan,
                           java.util.function.Consumer<ModelCallUsage> usageListener) {
        return run(systemPrompt, userQuestion, history, model, baseOptions, registry, context, gapPolicy,
                sourcePlan, usageListener, null, false, null);
    }

    public Flux<Event> run(String systemPrompt, String userQuestion, List<Message> history,
                           ChatModel model, ChatOptions baseOptions, ToolRegistry registry, ToolContext context,
                           EvidenceGapPolicy gapPolicy, SourcePlan sourcePlan,
                           java.util.function.Consumer<ModelCallUsage> usageListener, PolicyModelRouter modelRouter,
                           boolean allowModelFallback, java.util.function.Consumer<String> modelUsed) {
        return Flux.create(sink -> {
            var sequence = new AtomicInteger();
            var documents = new LinkedHashMap<String, Document>();
            long startedNanos = System.nanoTime();
            long deadlineNanos = startedNanos + Math.max(1L, config.timeBudgetMs()) * 1_000_000L;
            int rounds = 0;
            int llmCalls = 0;
            int toolCalls = 0;
            int failedToolCalls = 0;
            int duplicateCalls = 0;
            int emptyRetries = 0;
            int dynamicToolsLoaded = 0;
            int repeatedRounds = 0;
            int noProgressRounds = 0;
            String lastFingerprint = null;
            boolean degraded = false;
            String stopReason = "completed";

            var messages = new ArrayList<Message>();
            messages.add(new SystemMessage(systemPrompt == null ? "" : systemPrompt));
            if (history != null) messages.addAll(history);
            messages.add(new UserMessage(userQuestion));
            // 历史轮次回放用的压缩摘要，按 tool call id 关联；只影响发给模型的副本，不改 ToolResult 与证据池。
            var compactByCallId = new LinkedHashMap<String, String>();
            var seenToolHandles = new LinkedHashSet<String>();

            var activeRegistry = registry;
            var attempted = new LinkedHashSet<String>();
            var route = new PolicyModelRouter.Route(model, baseOptions);
            boolean switchedModel = false;
            try {
                if (sourcePlan != null) {
                    var firstDigest = new ArrayList<String>();
                    for (String selected : List.of("web_search", "search_knowledge")) {
                        if (activeRegistry.get(selected) == null || toolCalls >= config.maxToolCalls()
                                || System.nanoTime() >= deadlineNanos) continue;
                        checkActive(sink);
                        boolean web = "web_search".equals(selected);
                        var arguments = CorpusFiles.JSON.createObjectNode().put("query",
                                web ? sourcePlan.webQuery() : sourcePlan.knowledgeQuery());
                        if (web) arguments.put("needContent", true);
                        var call = new AssistantMessage.ToolCall("call-" + UUID.randomUUID(), "function", selected,
                                arguments.toString());
                        var invocations = prepare(List.of(call), activeRegistry);
                        var invocation = invocations.getFirst();
                        var running = runningStep(sequence.incrementAndGet(), invocation);
                        sink.next(new ToolStart(invocation.callId(), selected, inputSummary(invocation), running));
                        var outcome = execute(invocations, context, attempted, deadlineNanos).getFirst();
                        ToolResult result = outcome.result();
                        toolCalls++;
                        if (!result.success()) failedToolCalls++;
                        result.documents().stream().filter(context::accepts)
                                .forEach(document -> documents.putIfAbsent(document.getId(), document));
                        sink.next(new ToolEnd(invocation.callId(), selected, completedStep(invocation, outcome, running),
                                result.success(), result.documents().size()));
                        firstDigest.add(result.success()
                                ? ToolMessageCompactor.compact(selected, result, seenToolHandles)
                                : "工具执行失败：" + result.error());
                    }
                    // 服务端首轮查证结果以“句柄+摘要”纯文本放入用户消息（避免 JSON 转义膨胀与整段重复），
                    // 完整正文已进入证据池供回答阶段引用；模型需要时可按 chunkId/URL 回读。
                    messages.set(messages.size() - 1, new UserMessage(userQuestion
                            + "\n\n服务端首轮查证结果（完整正文已入证据池；需要时可按 chunkId/URL 回读）：\n"
                            + String.join("\n", firstDigest)));
                }
                while (rounds < config.maxIterations()) {
                    checkActive(sink);
                    // 每轮按当前注册表生成工具定义：MCP 网关工具可在上一轮按需加载新工具。
                    var toolOptions = toolOptions(route.options(), activeRegistry);
                    if (sourcePlan != null && gapPolicy != null && gapPolicy.complete(List.copyOf(documents.values()))) {
                        stopReason = "evidence_complete";
                        break;
                    }
                    long remainingMs = (deadlineNanos - System.nanoTime()) / 1_000_000;
                    if (remainingMs <= 0) {
                        stopReason = "time_budget";
                        break;
                    }
                    if (toolCalls >= config.maxToolCalls()) {
                        stopReason = "tool_budget";
                        break;
                    }
                    int coverageBefore = gapPolicy == null ? 0 : gapPolicy.coveredGaps(List.copyOf(documents.values()));
                    ChatResponse response;
                    long modelStartedNanos = System.nanoTime();
                    long modelStartedEpochNanos = System.currentTimeMillis() * 1_000_000L;
                    try {
                        var modelPrompt = prompt(ToolResultTrimmer.prepareForModel(messages, config.maxToolResultTokens(),
                                compactByCallId), toolOptions);
                        long attemptLimit = Math.min(config.llmTimeoutMs(), Math.max(1L, remainingMs));
                        if (modelRouter == null) {
                            response = callWithRetry(route.model(), modelPrompt, sink, attemptLimit, 3);
                        } else {
                            long timeout = allowModelFallback && rounds == 0 ? Math.min(attemptLimit, 25_000L) : attemptLimit;
                            try {
                                response = modelRouter.call(route, selected ->
                                        callWithRetry(selected.model(), modelPrompt, sink, timeout, 1));
                            } catch (java.io.IOException error) {
                                throw new java.io.UncheckedIOException(error);
                            }
                        }
                        if (modelUsed != null && route.id() != null) modelUsed.accept(route.id());
                        llmCalls++;
                        notifyUsage(usageListener, response, modelStartedNanos, modelStartedEpochNanos);
                    } catch (CancellationException e) {
                        throw e;
                    } catch (RuntimeException error) {
                        if (modelRouter != null && allowModelFallback && rounds == 0 && !switchedModel
                                && deadlineNanos - System.nanoTime() >= TimeUnit.SECONDS.toNanos(5)) {
                            var standby = modelRouter.standby(PolicyModelRouter.Stage.RESEARCH, route, error);
                            if (standby != null) {
                                route = standby;
                                switchedModel = true;
                                continue;
                            }
                        }
                        if (documents.isEmpty() && sourcePlan == null) throw new IllegalStateException("深度思考模型调用失败：" + safeMessage(error), error);
                        degraded = true;
                        // 单次模型调用超时是按剩余预算裁剪的（callTimeout <= remaining < llmTimeout），应归为查证预算耗尽。
                        boolean timeout = safeMessage(error).contains("超时");
                        boolean budgetCappedTimeout = timeout && remainingMs < config.llmTimeoutMs();
                        stopReason = budgetCappedTimeout || (deadlineNanos - System.nanoTime()) <= 0 ? "time_budget" : "model_error";
                        break;
                    }
                    if (response == null || response.getResult() == null || response.getResult().getOutput() == null) {
                        if (documents.isEmpty() && sourcePlan == null) throw new IllegalStateException("深度思考模型返回为空");
                        degraded = true;
                        stopReason = "empty_response";
                        break;
                    }
                    AssistantMessage assistant = response.getResult().getOutput();
                    String text = assistant.getText() == null ? "" : assistant.getText();
                    List<AssistantMessage.ToolCall> calls = assistant.getToolCalls() == null
                            ? List.of() : assistant.getToolCalls();

                    String fingerprint = fingerprint(text, calls);
                    repeatedRounds = fingerprint.equals(lastFingerprint) ? repeatedRounds + 1 : 0;
                    lastFingerprint = fingerprint;

                    if (calls.isEmpty()) {
                        if (text.isBlank()) {
                            if (emptyRetries < config.maxEmptyRetries()) {
                                emptyRetries++;
                                messages.add(new UserMessage("请基于已收集的证据继续：需要补充证据就调用工具，证据足够则给出结论。"));
                                continue;
                            }
                            stopReason = "empty_response";
                            degraded = true;
                            break;
                        }
                        // 自然停止：循环阶段只负责收集证据与推理，最终带引用的流式回答由上层按证据池生成。
                        stopReason = "natural_stop";
                        break;
                    }
                    if (repeatedRounds >= 2) {
                        stopReason = "repeated_response";
                        break;
                    }

                    // 模型在调用工具前给出的简短思路/计划：作为可折叠“查证思路”步骤下发，不伪造内容。
                    if (!text.isBlank()) {
                        AgentStep thought = AgentStep.completed(sequence.incrementAndGet(), AgentStep.LLM,
                                "agent-thought", "查证思路", "", preview(text, 400), 0L);
                        sink.next(new ThinkingStep(thought));
                    }
                    messages.add(assistant);
                    var invocations = prepare(calls, activeRegistry);
                    int beforeSize = documents.size();
                    // 工具调用总次数预算：超出部分的调用仍要给出失败回执，保证 assistant tool_calls 与 tool 响应一一对应。
                    int budgetLeft = Math.max(0, config.maxToolCalls() - toolCalls);
                    boolean toolBudgetReached = invocations.size() > budgetLeft;
                    if (toolBudgetReached) {
                        for (int i = budgetLeft; i < invocations.size(); i++) {
                            Invocation invocation = invocations.get(i);
                            invocations.set(i, new Invocation(invocation.call(), invocation.tool(), invocation.callId(),
                                    invocation.arguments(), "工具调用总次数已达上限（" + config.maxToolCalls() + "）"));
                        }
                    }
                    var runningSteps = new ArrayList<AgentStep>();
                    for (Invocation invocation : invocations) {
                        AgentStep running = runningStep(sequence.incrementAndGet(), invocation);
                        runningSteps.add(running);
                        sink.next(new ToolStart(invocation.callId(), invocation.call().name(), inputSummary(invocation), running));
                    }
                    var outcomes = execute(invocations, context, attempted, deadlineNanos);
                    Expansion expansion = expandTools(activeRegistry, outcomes, context,
                            Math.max(0, maxDynamicTools - dynamicToolsLoaded));
                    boolean toolsExpanded = expansion.addedCount() > 0;
                    if (toolsExpanded) {
                        activeRegistry = expansion.registry();
                        dynamicToolsLoaded += expansion.addedCount();
                    }
                    var responses = new ArrayList<ToolResponseMessage.ToolResponse>();
                    for (int index = 0; index < outcomes.size(); index++) {
                        Outcome outcome = outcomes.get(index);
                        Invocation invocation = outcome.invocation();
                        ToolResult result = outcome.result();
                        toolCalls++;
                        if (!result.success()) failedToolCalls++;
                        if (result.output().contains("已调用过") || result.error().contains("已调用过")) duplicateCalls++;
                        for (Document document : result.documents()) {
                            if (document == null) continue;
                            String key = document.getId() == null || document.getId().isBlank()
                                    ? UUID.randomUUID().toString() : document.getId();
                            documents.putIfAbsent(key, document);
                        }
                        AgentStep done = completedStep(invocation, outcome, runningSteps.get(index));
                        sink.next(new ToolEnd(invocation.callId(), invocation.call().name(), done,
                                result.success(), result.documents().size()));
                        String data = result.success() ? result.output() : "工具执行失败：" + result.error();
                        List<String> skipped = expansion.skippedByCall().getOrDefault(invocation.callId(), List.of());
                        String skippedNote = skipped.isEmpty() ? "" : "\n（已达到本轮运行动态工具加载上限 " + maxDynamicTools
                                + "，未加载：" + String.join("、", skipped)
                                + "；请直接使用已加载工具或联网搜索完成当前任务）";
                        if (!skippedNote.isEmpty()) data += skippedNote;
                        if (result.success()) {
                            String compact = ToolMessageCompactor.compact(invocation.call().name(), result, seenToolHandles);
                            if (!compact.equals(data)) compactByCallId.put(invocation.callId(), compact + skippedNote);
                        }
                        responses.add(new ToolResponseMessage.ToolResponse(invocation.callId(), invocation.call().name(),
                                data));
                    }
                    messages.add(ToolResponseMessage.builder().responses(responses).build());
                    rounds++;
                    int addedThisRound = documents.size() - beforeSize;
                    if (toolsExpanded) {
                        // 网关按需加载了新工具定义（如 mcp_load_tools）：属于有效进展，清零停滞计数，
                        // 保证模型下一轮能调用刚加载的外部工具，而不是被 no_new_evidence 提前截断。
                        noProgressRounds = 0;
                    } else if (gapPolicy != null && gapPolicy.gapCount() > 0) {
                        int coverageAfter = gapPolicy.coveredGaps(List.copyOf(documents.values()));
                        if (coverageAfter > coverageBefore) {
                            noProgressRounds = 0;
                        } else if (addedThisRound > 0) {
                            // 有新资料但没有填补缺口才算停滞；工具完全未返回资料（如库内未覆盖）时允许模型继续换工具/联网搜索。
                            noProgressRounds++;
                        }
                    } else {
                        noProgressRounds = addedThisRound > 0 ? 0 : noProgressRounds + 1;
                    }
                    if (gapPolicy != null && gapPolicy.complete(List.copyOf(documents.values()))) {
                        stopReason = "evidence_complete";
                        break;
                    }
                    if (noProgressRounds >= config.maxNoProgressRounds()) {
                        stopReason = "no_new_evidence";
                        break;
                    }
                    if (toolBudgetReached || toolCalls >= config.maxToolCalls()) {
                        stopReason = "tool_budget";
                        break;
                    }
                    if ((deadlineNanos - System.nanoTime()) <= 0) {
                        stopReason = "time_budget";
                        break;
                    }
                }
                if ("completed".equals(stopReason) && rounds >= config.maxIterations()) stopReason = "max_iterations";
                checkActive(sink);
                sink.next(new Finished(List.copyOf(documents.values()),
                        new Stats(rounds, llmCalls, toolCalls, failedToolCalls, duplicateCalls, degraded, stopReason)));
                sink.complete();
            } catch (CancellationException e) {
                if (!sink.isCancelled()) sink.error(e);
            } catch (RuntimeException e) {
                sink.error(e);
            }
        });
    }

    private ChatOptions toolOptions(ChatOptions baseOptions, ToolRegistry registry) {
        if (registry == null || registry.isEmpty()) return baseOptions;
        ChatOptions copied = baseOptions == null
                ? org.springframework.ai.model.tool.DefaultToolCallingChatOptions.builder().build()
                : baseOptions.copy();
        if (!(copied instanceof ToolCallingChatOptions tooling)) {
            throw new IllegalStateException("当前模型选项不支持工具调用");
        }
        tooling.setToolCallbacks(registry.callbacks());
        tooling.setInternalToolExecutionEnabled(false);
        return tooling;
    }

    private static Prompt prompt(List<Message> messages, ChatOptions options) {
        return new Prompt(new ArrayList<>(messages), options);
    }

    private ChatResponse callWithRetry(ChatModel model, Prompt prompt, reactor.core.publisher.FluxSink<?> sink,
                                       long callTimeoutMs, int maxAttempts) {
        RuntimeException last = null;
        for (int attempt = 0; attempt < maxAttempts; attempt++) {
            if (attempt > 0) {
                try {
                    Thread.sleep(attempt == 1 ? 1000L : 2000L);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new CancellationException("深度思考已取消");
                }
                checkActive(sink);
            }
            boolean budgetCapped = callTimeoutMs < config.llmTimeoutMs();
            try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
                Future<ChatResponse> future = executor.submit(() -> model.call(prompt));
                try {
                    return future.get(Math.max(1L, callTimeoutMs), TimeUnit.MILLISECONDS);
                } catch (TimeoutException e) {
                    future.cancel(true);
                    last = new IllegalStateException("模型调用超时");
                    if (budgetCapped) break;
                } catch (InterruptedException e) {
                    future.cancel(true);
                    Thread.currentThread().interrupt();
                    throw new CancellationException("深度思考已取消");
                } catch (ExecutionException e) {
                    Throwable cause = e.getCause();
                    last = cause instanceof RuntimeException runtime ? runtime
                            : new IllegalStateException(cause == null ? "模型调用失败" : cause.getMessage(), cause);
                }
            }
            if (!transientError(last)) break;
        }
        throw last == null ? new IllegalStateException("模型调用失败") : last;
    }

    private static void notifyUsage(java.util.function.Consumer<ModelCallUsage> listener, ChatResponse response,
                                    long startedNanos, long startedEpochNanos) {
        if (listener == null || response == null || response.getMetadata() == null) return;
        var usage = response.getMetadata().getUsage();
        if (usage == null) return;
        long prompt = usage.getPromptTokens() == null ? 0L : usage.getPromptTokens();
        long completion = usage.getCompletionTokens() == null ? 0L : usage.getCompletionTokens();
        long total = usage.getTotalTokens() == null ? prompt + completion : usage.getTotalTokens();
        if (prompt <= 0 && completion <= 0 && total <= 0) return;
        try {
            listener.accept(new ModelCallUsage(prompt, completion, total,
                    Math.max(0L, (System.nanoTime() - startedNanos) / 1_000_000L), startedEpochNanos));
        } catch (RuntimeException ignored) {
            // 用量观测异常不影响主流程
        }
    }

    private static boolean transientError(RuntimeException error) {
        String text = String.valueOf(error).toLowerCase(java.util.Locale.ROOT);
        for (String marker : List.of("timeout", "timed out", "超时", "429", "500", "502", "503", "504", "overloaded", "too many requests", "connection reset")) {
            if (text.contains(marker)) return true;
        }
        return false;
    }

    /** 收集本轮 DynamicToolProvider 成功执行后要加载的工具，合并进当前运行的注册表（同名 first-wins）。 */
    private Expansion expandTools(ToolRegistry current, List<Outcome> outcomes, ToolContext context, int remainingSlots) {
        List<AgentTool> additions = new ArrayList<>();
        java.util.Set<String> addedNames = new java.util.HashSet<>();
        java.util.Map<String, List<String>> skippedByCall = new LinkedHashMap<>();
        for (Outcome outcome : outcomes) {
            Invocation invocation = outcome.invocation();
            if (!(invocation.tool() instanceof DynamicToolProvider provider)) continue;
            if (!outcome.result().success() || invocation.arguments() == null) continue;
            List<AgentTool> loaded;
            try {
                loaded = provider.toolsLoaded(context, invocation.arguments(), outcome.result());
            } catch (RuntimeException ignored) {
                // 懒加载失败的细节已体现在工具结果中，不影响主循环继续
                continue;
            }
            if (loaded == null) continue;
            for (AgentTool tool : loaded) {
                if (tool == null || tool.name() == null || tool.name().isBlank()) continue;
                if (current.get(tool.name()) != null || addedNames.contains(tool.name())) continue;
                if (additions.size() >= remainingSlots) {
                    skippedByCall.computeIfAbsent(invocation.callId(), key -> new ArrayList<>()).add(tool.name());
                    continue;
                }
                additions.add(tool);
                addedNames.add(tool.name());
            }
        }
        if (additions.isEmpty()) return new Expansion(current, 0, skippedByCall);
        var merged = new ArrayList<>(current.all());
        merged.addAll(additions);
        return new Expansion(new ToolRegistry(merged), additions.size(), skippedByCall);
    }

    private List<Invocation> prepare(List<AssistantMessage.ToolCall> calls, ToolRegistry registry) {
        var invocations = new ArrayList<Invocation>();
        for (int i = 0; i < calls.size(); i++) {
            AssistantMessage.ToolCall call = calls.get(i);
            String callId = call.id() == null || call.id().isBlank() ? "call-" + UUID.randomUUID() : call.id();
            String error = null;
            AgentTool tool = registry.get(call.name());
            JsonNode arguments = null;
            if (i >= config.maxToolCallsPerRound()) {
                error = "单轮工具调用超过上限（" + config.maxToolCallsPerRound() + "）";
            } else if (tool == null) {
                error = "未知工具：" + call.name();
            } else {
                try {
                    String raw = call.arguments() == null || call.arguments().isBlank() ? "{}" : call.arguments();
                    arguments = CorpusFiles.JSON.readTree(raw);
                    if (arguments == null || !arguments.isObject()) error = "工具参数必须是 JSON 对象";
                } catch (Exception e) {
                    error = "工具参数不是合法 JSON：" + safeMessage(e);
                }
            }
            invocations.add(new Invocation(call, tool, callId, arguments, error));
        }
        return invocations;
    }

    private List<Outcome> execute(List<Invocation> invocations, ToolContext context, Set<String> attempted,
                                  long runDeadlineNanos) {
        boolean parallel = invocations.size() > 1 && invocations.stream()
                .allMatch(item -> item.error() == null && item.tool() != null && item.tool().readOnly());
        // 只读工具可能正在执行 JDBC 查询；超时/取消时不强制中断虚拟线程，避免 PG JDBC 关闭 socket
        // 导致 Hikari 把连接标记为 broken。内层 JDBC/HTTP 超时负责让任务在有限时间内自行结束。
        boolean interruptOnTimeout = invocations.stream()
                .anyMatch(item -> item.error() == null && item.tool() != null && !item.tool().readOnly());
        var executor = Executors.newVirtualThreadPerTaskExecutor();
        var outcomes = new ArrayList<Outcome>();
        var futures = new ArrayList<Future<Outcome>>();
        long parallelStarted = System.nanoTime();
        try {
            if (parallel) {
                for (Invocation item : invocations) futures.add(executor.submit(() -> executeOne(item, context, attempted)));
            }
            for (int i = 0; i < invocations.size(); i++) {
                Invocation invocation = invocations.get(i);
                if (invocation.error() != null) {
                    outcomes.add(new Outcome(invocation, ToolResult.fail(invocation.error()), 0L));
                    continue;
                }
                long started = parallel ? parallelStarted : System.nanoTime();
                long timeout = Math.min(config.toolTimeoutMs(), invocation.tool().timeoutMs());
                long deadline = Math.min(runDeadlineNanos, started + TimeUnit.MILLISECONDS.toNanos(timeout));
                if (!parallel && deadline <= started) {
                    outcomes.add(new Outcome(invocation, ToolResult.fail("工具执行超时"), 0L));
                    continue;
                }
                Future<Outcome> future = parallel ? futures.get(i) : executor.submit(() -> executeOne(invocation, context, attempted));
                try {
                    outcomes.add(future.get(Math.max(0L, deadline - System.nanoTime()), TimeUnit.NANOSECONDS));
                } catch (TimeoutException e) {
                    future.cancel(interruptOnTimeout);
                    outcomes.add(new Outcome(invocation, ToolResult.fail("工具执行超时"),
                            Math.max(0L, TimeUnit.NANOSECONDS.toMillis(deadline - started))));
                } catch (InterruptedException e) {
                    future.cancel(interruptOnTimeout);
                    Thread.currentThread().interrupt();
                    throw new CancellationException("深度思考已取消");
                } catch (ExecutionException e) {
                    if (e.getCause() instanceof CancellationException cancelled) throw cancelled;
                    outcomes.add(new Outcome(invocation, ToolResult.fail("工具执行失败：" + safeMessage(e.getCause())), 0L));
                }
            }
            return outcomes;
        } finally {
            futures.forEach(future -> future.cancel(interruptOnTimeout));
            if (interruptOnTimeout) executor.shutdownNow();
            else executor.shutdown();
        }
    }

    private Outcome executeOne(Invocation invocation, ToolContext context, Set<String> attempted) {
        if (invocation.error() != null) return new Outcome(invocation, ToolResult.fail(invocation.error()), 0L);
        synchronized (attempted) {
            String key = invocation.tool().name() + "|" + invocation.arguments();
            if (!attempted.add(key)) {
                return new Outcome(invocation, ToolResult.fail("相同工具与参数已调用过，请调整查询或直接基于现有证据作答"), 0L);
            }
        }
        long started = System.nanoTime();
        try {
            ToolResult result = invocation.tool().execute(context, invocation.arguments());
            long duration = Math.max(0L, (System.nanoTime() - started) / 1_000_000);
            return new Outcome(invocation, result == null ? ToolResult.fail("工具未返回结果") : result, duration);
        } catch (CancellationException e) {
            throw e;
        } catch (Exception e) {
            long duration = Math.max(0L, (System.nanoTime() - started) / 1_000_000);
            return new Outcome(invocation, ToolResult.fail(safeMessage(e)), duration);
        }
    }

    private static AgentStep runningStep(int seq, Invocation invocation) {
        return AgentStep.running(seq, AgentStep.TOOL, invocation.call().name(), title(invocation.call().name()),
                inputSummary(invocation));
    }

    private static AgentStep completedStep(Invocation invocation, Outcome outcome, AgentStep running) {
        String summary = outcome.result().success()
                ? (outcome.result().output().isBlank() ? "完成" : preview(outcome.result().output(), 180))
                : "失败：" + outcome.result().error();
        // 保持 RUNNING 事件与终态事件使用同一个 step id，前端按 id upsert；details 为结构化结果。
        return new AgentStep(running.id(), running.seq(), running.type(), running.name(), running.title(),
                outcome.result().success() ? "COMPLETED" : "FAILED", running.inputSummary(), summary,
                outcome.durationMs(), outcome.result().details());
    }

    private static String title(String tool) {
        return switch (tool == null ? "" : tool) {
            case "search_knowledge" -> "调用工具：知识库检索";
            case "read_document_chunk" -> "调用工具：读取政策原文";
            case "web_search" -> "调用工具：联网搜索";
            case "web_fetch" -> "调用工具：抓取网页";
            default -> "调用工具：" + tool;
        };
    }

    private static String inputSummary(Invocation invocation) {
        if (invocation.arguments() == null) return invocation.error() == null ? "" : invocation.error();
        var args = invocation.arguments();
        String text = args.hasNonNull("query") ? "query=" + args.get("query").asText()
                : args.hasNonNull("url") ? "url=" + args.get("url").asText()
                : args.hasNonNull("chunkId") ? "chunkId=" + args.get("chunkId").asText()
                : args.hasNonNull("documentId") ? "documentId=" + args.get("documentId").asText()
                : args.toString();
        return preview(text, 160);
    }

    private static String fingerprint(String text, List<AssistantMessage.ToolCall> calls) {
        var sb = new StringBuilder(text == null ? "" : text.strip());
        for (AssistantMessage.ToolCall call : calls) sb.append('|').append(call.name()).append(':').append(call.arguments());
        return sb.toString();
    }

    private static String preview(String text, int max) {
        if (text == null) return "";
        String clean = text.replaceAll("\\s+", " ").strip();
        return clean.length() <= max ? clean : clean.substring(0, max) + "…";
    }

    private static String safeMessage(Throwable error) {
        if (error == null) return "未知错误";
        String message = error.getMessage();
        return message == null || message.isBlank() ? error.getClass().getSimpleName() : message;
    }

    private static void checkActive(reactor.core.publisher.FluxSink<?> sink) {
        if (sink.isCancelled() || Thread.currentThread().isInterrupted()) throw new CancellationException("深度思考已取消");
    }
}

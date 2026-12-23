package io.github.heartfire.policytong.policy.agent;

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

    public sealed interface Event permits ToolStart, ToolEnd, ThinkingStep, Finished { }
    public record ToolStart(String callId, String toolName, String inputSummary, AgentStep step) implements Event { }
    public record ThinkingStep(AgentStep step) implements Event { }
    public record ToolEnd(String callId, String toolName, AgentStep step, boolean success, int evidenceAdded) implements Event { }
    public record Finished(List<Document> documents, Stats stats) implements Event { }

    private record Invocation(AssistantMessage.ToolCall call, AgentTool tool, String callId, JsonNode arguments,
                              String error) { }

    private record Outcome(Invocation invocation, ToolResult result, long durationMs) { }

    private final AgentConfig config;

    public PolicyAgentEngine(AgentConfig config) {
        this.config = config == null ? AgentConfig.defaults() : config;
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
            int repeatedRounds = 0;
            int noProgressRounds = 0;
            String lastFingerprint = null;
            boolean degraded = false;
            String stopReason = "completed";

            var messages = new ArrayList<Message>();
            messages.add(new SystemMessage(systemPrompt == null ? "" : systemPrompt));
            if (history != null) messages.addAll(history);
            messages.add(new UserMessage(userQuestion));

            var toolOptions = toolOptions(baseOptions, registry);
            var attempted = new LinkedHashSet<String>();
            try {
                while (rounds < config.maxIterations()) {
                    checkActive(sink);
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
                    try {
                        response = callWithRetry(model, prompt(messages, toolOptions), sink,
                                Math.min(config.llmTimeoutMs(), Math.max(1L, remainingMs)));
                        llmCalls++;
                    } catch (CancellationException e) {
                        throw e;
                    } catch (RuntimeException error) {
                        if (documents.isEmpty()) throw new IllegalStateException("深度思考模型调用失败：" + safeMessage(error), error);
                        degraded = true;
                        // 单次模型调用超时是按剩余预算裁剪的（callTimeout <= remaining < llmTimeout），应归为查证预算耗尽。
                        boolean timeout = safeMessage(error).contains("超时");
                        boolean budgetCappedTimeout = timeout && remainingMs < config.llmTimeoutMs();
                        stopReason = budgetCappedTimeout || (deadlineNanos - System.nanoTime()) <= 0 ? "time_budget" : "model_error";
                        break;
                    }
                    if (response == null || response.getResult() == null || response.getResult().getOutput() == null) {
                        if (documents.isEmpty()) throw new IllegalStateException("深度思考模型返回为空");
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
                    messages.add(AssistantMessage.builder().content(text).toolCalls(calls).build());
                    var invocations = prepare(calls, registry);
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
                    var outcomes = execute(invocations, context, attempted);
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
                        responses.add(new ToolResponseMessage.ToolResponse(invocation.callId(), invocation.call().name(),
                                truncate(data, config.maxToolCallOutputChars())));
                    }
                    messages.add(ToolResponseMessage.builder().responses(responses).build());
                    rounds++;
                    int addedThisRound = documents.size() - beforeSize;
                    if (gapPolicy != null && gapPolicy.gapCount() > 0) {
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
                                       long callTimeoutMs) {
        RuntimeException last = null;
        for (int attempt = 0; attempt <= 2; attempt++) {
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

    private static boolean transientError(RuntimeException error) {
        String text = String.valueOf(error).toLowerCase(java.util.Locale.ROOT);
        for (String marker : List.of("timeout", "timed out", "超时", "429", "500", "502", "503", "504", "overloaded", "too many requests", "connection reset")) {
            if (text.contains(marker)) return true;
        }
        return false;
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

    private List<Outcome> execute(List<Invocation> invocations, ToolContext context, Set<String> attempted) {
        boolean parallel = invocations.size() > 1 && invocations.stream()
                .allMatch(item -> item.error() == null && item.tool() != null && item.tool().readOnly());
        if (parallel) {
            try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
                var futures = new ArrayList<Future<Outcome>>();
                for (Invocation invocation : invocations) futures.add(executor.submit(() -> executeOne(invocation, context, attempted)));
                var outcomes = new ArrayList<Outcome>();
                for (int i = 0; i < futures.size(); i++) {
                    Invocation invocation = invocations.get(i);
                    long timeout = invocation.tool() == null ? config.toolTimeoutMs()
                            : Math.min(config.toolTimeoutMs(), invocation.tool().timeoutMs());
                    try {
                        outcomes.add(futures.get(i).get(timeout, TimeUnit.MILLISECONDS));
                    } catch (TimeoutException e) {
                        futures.get(i).cancel(true);
                        outcomes.add(new Outcome(invocation, ToolResult.fail("工具执行超时"), timeout));
                    } catch (InterruptedException e) {
                        futures.forEach(future -> future.cancel(true));
                        Thread.currentThread().interrupt();
                        throw new CancellationException("深度思考已取消");
                    } catch (ExecutionException e) {
                        outcomes.add(new Outcome(invocation, ToolResult.fail("工具执行失败：" + safeMessage(e.getCause())), 0L));
                    }
                }
                return outcomes;
            }
        }
        var outcomes = new ArrayList<Outcome>();
        for (Invocation invocation : invocations) outcomes.add(executeOne(invocation, context, attempted));
        return outcomes;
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

    private static String truncate(String text, int max) {
        if (text == null) return "";
        return text.length() <= max ? text : text.substring(0, max) + "…（输出已截断）";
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

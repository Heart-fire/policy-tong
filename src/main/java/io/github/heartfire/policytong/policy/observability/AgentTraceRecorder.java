package io.github.heartfire.policytong.policy.observability;

import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanBuilder;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.context.Context;
import io.opentelemetry.exporter.otlp.http.trace.OtlpHttpSpanExporter;
import io.opentelemetry.sdk.resources.Resource;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.export.BatchSpanProcessor;
import io.opentelemetry.sdk.trace.export.SpanExporter;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 将一次问答/深度思考运行通过 OTLP 上报到官方 Langfuse（/api/public/otel/v1/traces）。
 * 未配置 base-url / public-key / secret-key 时自动退化为空实现，不影响主流程。
 * 埋点内容：根 Trace、ReAct 各步骤（工具 / 技能 / 检索 / 思考）、回答生成 generation、MCP 工具服务与工具名。
 */
@Component
public final class AgentTraceRecorder {
    private static final Logger log = LoggerFactory.getLogger(AgentTraceRecorder.class);
    private static final AttributeKey<List<String>> TRACE_TAGS = AttributeKey.stringArrayKey("langfuse.trace.tags");

    private final boolean enabled;
    private final Tracer tracer;
    private final SdkTracerProvider provider;

    public AgentTraceRecorder(@Value("${policy.tracing.langfuse.enabled:true}") boolean enabled,
                              @Value("${policy.tracing.langfuse.base-url:}") String baseUrl,
                              @Value("${policy.tracing.langfuse.public-key:}") String publicKey,
                              @Value("${policy.tracing.langfuse.secret-key:}") String secretKey) {
        String base = baseUrl == null ? "" : baseUrl.trim();
        while (base.endsWith("/")) base = base.substring(0, base.length() - 1);
        String pub = publicKey == null ? "" : publicKey.trim();
        String sec = secretKey == null ? "" : secretKey.trim();
        if (!enabled || base.isEmpty() || pub.isEmpty() || sec.isEmpty()) {
            this.enabled = false;
            this.tracer = OpenTelemetry.noop().getTracer("policy-tong");
            this.provider = null;
            return;
        }
        String endpoint = base + "/api/public/otel/v1/traces";
        String auth = "Basic " + Base64.getEncoder().encodeToString((pub + ":" + sec).getBytes(StandardCharsets.UTF_8));
        SpanExporter exporter = OtlpHttpSpanExporter.builder()
                .setEndpoint(endpoint)
                .addHeader("Authorization", auth)
                .setTimeout(Duration.ofSeconds(8))
                .setConnectTimeout(Duration.ofSeconds(3))
                .build();
        BatchSpanProcessor processor = BatchSpanProcessor.builder(exporter)
                .setScheduleDelay(Duration.ofSeconds(1))
                .setExporterTimeout(Duration.ofSeconds(8))
                .build();
        this.provider = SdkTracerProvider.builder()
                .setResource(Resource.getDefault().merge(Resource.create(Attributes.of(
                        AttributeKey.stringKey("service.name"), "policy-tong"))))
                .addSpanProcessor(processor)
                .build();
        this.tracer = provider.get("policy-tong");
        this.enabled = true;
        log.info("langfuse.tracing.enabled endpoint={} agent={}", endpoint, pub);
    }

    /** 测试/无配置场景：不上报任何 Trace。 */
    public static AgentTraceRecorder disabled() {
        return new AgentTraceRecorder(false, "", "", "");
    }

    public boolean enabled() {
        return enabled;
    }

    public TraceSession start(String runId, String mode, String model, String sessionId, String user, String question) {
        if (!enabled) return TraceSession.NOOP;
        try {
            TraceSession session = new TraceSession(tracer, provider, mode, model, question);
            session.begin(runId, sessionId, user);
            return session;
        } catch (RuntimeException e) {
            log.warn("langfuse.trace.start_failed reason={}", e.getClass().getSimpleName());
            return TraceSession.NOOP;
        }
    }

    @PreDestroy
    public void close() {
        if (provider == null) return;
        try {
            provider.shutdown().join(5, TimeUnit.SECONDS);
        } catch (RuntimeException ignored) {
            // 关闭失败不影响应用退出
        }
    }

    /** 一次运行的 Trace 上下文：根 span + 各步骤 span + 回答生成 span。 */
    public static final class TraceSession {
        static final TraceSession NOOP = new TraceSession(null, null, "", "", "");

        private final Tracer tracer;
        private final SdkTracerProvider provider;
        private final String mode;
        private final String model;
        private final String question;
        private final Map<String, Span> openSteps = new ConcurrentHashMap<>();
        private final AtomicBoolean finished = new AtomicBoolean(false);
        private final long startEpochNanos = epochNanos();
        private Span root;
        private Context rootContext;
        private Span generation;
        private volatile boolean active;
        private volatile long researchPromptTokens;
        private volatile long researchCompletionTokens;
        private volatile long researchTotalTokens;
        private volatile long generationPromptTokens;
        private volatile long generationCompletionTokens;
        private volatile long generationTotalTokens;
        private volatile List<Map<String, Object>> researchCalls = List.of();

        private TraceSession(Tracer tracer, SdkTracerProvider provider, String mode, String model, String question) {
            this.tracer = tracer;
            this.provider = provider;
            this.mode = mode == null ? "" : mode;
            this.model = model == null ? "" : model;
            this.question = question == null ? "" : question;
        }

        private void begin(String runId, String sessionId, String user) {
            String sid = sessionId == null || sessionId.isBlank() ? "unknown" : sessionId;
            String uid = user == null || user.isBlank() ? "guest" : user;
            SpanBuilder builder = tracer.spanBuilder("policy-tong " + mode)
                    .setSpanKind(SpanKind.INTERNAL)
                    .setStartTimestamp(startEpochNanos, TimeUnit.NANOSECONDS)
                    .setAttribute("langfuse.observation.type", "agent")
                    .setAttribute("langfuse.trace.name", "policy-tong/" + mode)
                    .setAttribute("langfuse.session.id", sid)
                    .setAttribute("gen_ai.conversation.id", sid)
                    .setAttribute("langfuse.user.id", uid)
                    .setAttribute("gen_ai.user.id", uid)
                    .setAttribute("langfuse.trace.input", truncate(question, 4_000))
                    .setAttribute("langfuse.observation.input", truncate(question, 4_000))
                    .setAttribute("gen_ai.operation.name", "invoke_agent")
                    .setAttribute("gen_ai.request.model", model)
                    .setAttribute("langfuse.trace.metadata.mode", mode)
                    .setAttribute("langfuse.trace.metadata.model", model)
                    .setAttribute("langfuse.trace.metadata.runId", runId == null ? "" : runId)
                    .setAttribute(TRACE_TAGS, List.of("policy-tong", mode.isBlank() ? "unknown" : mode));
            this.root = builder.startSpan();
            this.rootContext = Context.root().with(root);
            this.active = true;
        }

        /** 处理步骤事件（同一 step id 的 RUNNING 与终态事件合并成一个 span）。 */
        public void onStep(Map<?, ?> raw) {
            if (!active || finished.get() || raw == null) return;
            try {
                String id = str(raw.get("id"));
                String type = str(raw.get("type"));
                String name = str(raw.get("name"));
                String title = str(raw.get("title"));
                String status = str(raw.get("status"));
                String input = str(raw.get("inputSummary"));
                String output = str(raw.get("outputSummary"));
                long durationMs = number(raw.get("durationMs"));
                Map<?, ?> details = raw.get("details") instanceof Map<?, ?> map ? map : Map.of();
                boolean running = "RUNNING".equalsIgnoreCase(status);
                Span span = running ? null : (id.isBlank() ? null : openSteps.remove(id));
                if (span == null) {
                    long nowEpoch = epochNanos();
                    long startEpoch = running ? nowEpoch
                            : nowEpoch - Math.max(0L, durationMs) * 1_000_000L;
                    SpanBuilder builder = tracer.spanBuilder(spanName(type, name))
                            .setParent(rootContext)
                            .setStartTimestamp(startEpoch, TimeUnit.NANOSECONDS);
                    span = builder.startSpan();
                }
                applyStep(span, type, name, title, input, details);
                if (running && !id.isBlank()) {
                    openSteps.put(id, span);
                    return;
                }
                if (!output.isBlank()) {
                    span.setAttribute("langfuse.observation.output", truncate(output, 8_000));
                    if ("TOOL".equalsIgnoreCase(type)) {
                        span.setAttribute("gen_ai.tool.call.result", truncate(output, 8_000));
                    }
                }
                if ("FAILED".equalsIgnoreCase(status)) {
                    span.setAttribute("langfuse.observation.level", "ERROR");
                    span.setAttribute("langfuse.observation.status_message", truncate(output, 500));
                    span.setStatus(StatusCode.ERROR, truncate(output, 200));
                }
                span.end();
            } catch (RuntimeException e) {
                log.debug("langfuse.step_record_failed reason={}", e.getClass().getSimpleName());
            }
        }

        private void applyStep(Span span, String type, String name, String title, String input, Map<?, ?> details) {
            span.setAttribute("agentic.step.type", type);
            span.setAttribute("agentic.step.name", name);
            if (!title.isBlank()) span.setAttribute("agentic.step.title", title);
            if (!input.isBlank()) span.setAttribute("langfuse.observation.input", truncate(input, 4_000));
            boolean tool = "TOOL".equalsIgnoreCase(type);
            span.setAttribute("langfuse.observation.type", tool ? "tool" : "span");
            if (!tool) return;
            span.setAttribute("gen_ai.operation.name", "execute_tool");
            String kind = str(details.get("kind"));
            if ("mcp_tool".equals(kind)) {
                String service = str(details.get("service"));
                String toolName = str(details.get("tool"));
                String rawName = "mcp__" + serviceSlug(service) + "__" + (toolName.isBlank() ? name : toolName);
                span.setAttribute("gen_ai.span.kind", "MCP");
                span.setAttribute("gen_ai.tool.name", rawName);
                span.setAttribute("agentic.tool.type", "mcp");
                span.setAttribute("agentic.tool.raw_name", rawName);
                span.setAttribute("mcp.server_id", service);
                span.setAttribute("mcp.tool_name", toolName.isBlank() ? name : toolName);
            } else {
                span.setAttribute("gen_ai.span.kind", "TOOL");
                span.setAttribute("gen_ai.tool.name", name);
                span.setAttribute("gen_ai.tool.call.name", name);
            }
            if (!input.isBlank()) span.setAttribute("gen_ai.tool.call.arguments", truncate(input, 4_000));
        }

        /** sources 事件到达时开启最终回答的 generation span（对应 PolicyApp 进入模型流式回答）。 */
        public void onSources(int sourceCount) {
            if (!active || finished.get()) return;
            try {
                if (generation != null) return;
                generation = tracer.spanBuilder("policy-answer-generation")
                        .setParent(rootContext)
                        .setSpanKind(SpanKind.CLIENT)
                        .setStartTimestamp(epochNanos(), TimeUnit.NANOSECONDS)
                        .setAttribute("langfuse.observation.type", "generation")
                        .setAttribute("langfuse.observation.model.name", model)
                        .setAttribute("gen_ai.request.model", model)
                        .setAttribute("gen_ai.operation.name", "chat")
                        .setAttribute("langfuse.observation.input", truncate(question, 4_000))
                        .setAttribute("langfuse.observation.metadata.sourceCount", sourceCount)
                        .startSpan();
            } catch (RuntimeException e) {
                log.debug("langfuse.generation_start_failed reason={}", e.getClass().getSimpleName());
            }
        }

        /** 在结束前记录本次运行的真实 token 用量（来自诊断 map）。 */
        public void recordUsage(Map<String, Object> diagnostics) {
            if (!active || diagnostics == null) return;
            researchPromptTokens = number(diagnostics.get("llmPromptTokens"));
            researchCompletionTokens = number(diagnostics.get("llmCompletionTokens"));
            researchTotalTokens = number(diagnostics.get("llmTotalTokens"));
            generationPromptTokens = number(diagnostics.get("generationPromptTokens"));
            generationCompletionTokens = number(diagnostics.get("generationCompletionTokens"));
            generationTotalTokens = number(diagnostics.get("generationTotalTokens"));
            if (generation != null && diagnostics.get("generationModel") instanceof String actual && !actual.isBlank()) {
                generation.setAttribute("langfuse.observation.model.name", actual);
                generation.setAttribute("gen_ai.request.model", actual);
            }
            if (diagnostics.get("webSearchStatus") instanceof String webStatus) {
                root.setAttribute("langfuse.observation.metadata.webSearchStatus", webStatus);
            }
            Object rawCalls = diagnostics.get("llmCallUsages");
            if (rawCalls instanceof List<?> list) {
                java.util.ArrayList<Map<String, Object>> parsed = new java.util.ArrayList<>();
                for (Object item : list) {
                    if (!(item instanceof Map<?, ?> map)) continue;
                    Map<String, Object> copy = new LinkedHashMap<>();
                    map.forEach((key, value) -> copy.put(String.valueOf(key), value));
                    parsed.add(copy);
                }
                researchCalls = List.copyOf(parsed);
            } else {
                researchCalls = List.of();
            }
        }

        public void finish(String answer, int sourceCount, String status, Throwable error) {
            if (!active || !finished.compareAndSet(false, true)) return;
            try {
                long endNanos = epochNanos();
                if (!openSteps.isEmpty()) {
                    for (Span span : openSteps.values()) span.end(endNanos, TimeUnit.NANOSECONDS);
                    openSteps.clear();
                }
                String output = answer == null ? "" : answer;
                if (error != null && output.isBlank()) {
                    output = "运行失败：" + (error.getMessage() == null ? error.getClass().getSimpleName() : error.getMessage());
                }
                if (generation != null) {
                    if (!output.isBlank()) generation.setAttribute("langfuse.observation.output", truncate(output, 8_000));
                    applyUsage(generation, generationPromptTokens, generationCompletionTokens, generationTotalTokens);
                    if (error != null || !"COMPLETED".equals(status)) {
                        generation.setAttribute("langfuse.observation.level", "ERROR");
                        generation.setStatus(StatusCode.ERROR, String.valueOf(status));
                    }
                    generation.end(endNanos, TimeUnit.NANOSECONDS);
                }
                if (!researchCalls.isEmpty()) {
                    for (Map<String, Object> call : researchCalls) {
                        long prompt = number(call.get("promptTokens"));
                        long completion = number(call.get("completionTokens"));
                        long total = number(call.get("totalTokens"));
                        long durationMs = number(call.get("durationMs"));
                        long start = number(call.get("startEpochNanos"));
                        if (start <= 0) start = startEpochNanos;
                        long end = Math.min(endNanos, start + Math.max(0L, durationMs) * 1_000_000L);
                        long index = number(call.get("index"));
                        String actual = call.get("model") instanceof String id && !id.isBlank() ? id : model;
                        Span callSpan = tracer.spanBuilder("agent-llm-round-" + (index > 0 ? index : 1))
                                .setParent(rootContext)
                                .setSpanKind(SpanKind.CLIENT)
                                .setStartTimestamp(start, TimeUnit.NANOSECONDS)
                                .setAttribute("langfuse.observation.type", "generation")
                                .setAttribute("langfuse.observation.model.name", actual)
                                .setAttribute("gen_ai.request.model", actual)
                                .setAttribute("gen_ai.operation.name", "chat")
                                .setAttribute("langfuse.observation.metadata.stage", "research-agent")
                                .setAttribute("langfuse.observation.metadata.callIndex", index > 0 ? index : 1)
                                .startSpan();
                        applyUsage(callSpan, prompt, completion, total);
                        callSpan.end(end, TimeUnit.NANOSECONDS);
                    }
                } else if (researchTotalTokens > 0 || researchPromptTokens > 0 || researchCompletionTokens > 0) {
                    Span reasoning = tracer.spanBuilder("agent-reasoning-llm")
                            .setParent(rootContext)
                            .setSpanKind(SpanKind.CLIENT)
                            .setStartTimestamp(startEpochNanos, TimeUnit.NANOSECONDS)
                            .setAttribute("langfuse.observation.type", "generation")
                            .setAttribute("langfuse.observation.model.name", model)
                            .setAttribute("gen_ai.request.model", model)
                            .setAttribute("gen_ai.operation.name", "chat")
                            .setAttribute("langfuse.observation.metadata.stage", "research-agent")
                            .startSpan();
                    applyUsage(reasoning, researchPromptTokens, researchCompletionTokens, researchTotalTokens);
                    reasoning.end(endNanos, TimeUnit.NANOSECONDS);
                }
                long totalPrompt = researchPromptTokens + generationPromptTokens;
                long totalCompletion = researchCompletionTokens + generationCompletionTokens;
                long totalTokens = researchTotalTokens + generationTotalTokens;
                if (totalPrompt > 0 || totalCompletion > 0 || totalTokens > 0) {
                    root.setAttribute("langfuse.trace.metadata.promptTokens", totalPrompt);
                    root.setAttribute("langfuse.trace.metadata.completionTokens", totalCompletion);
                    root.setAttribute("langfuse.trace.metadata.totalTokens", totalTokens);
                }
                if (!output.isBlank()) {
                    root.setAttribute("langfuse.trace.output", truncate(output, 8_000));
                    root.setAttribute("langfuse.observation.output", truncate(output, 8_000));
                }
                root.setAttribute("langfuse.trace.metadata.status", status == null ? "" : status);
                root.setAttribute("langfuse.trace.metadata.sourceCount", sourceCount);
                root.setAttribute("langfuse.trace.metadata.durationMs", Math.max(0L, (endNanos - startEpochNanos) / 1_000_000L));
                if (error != null || !"COMPLETED".equals(status)) {
                    root.setAttribute("langfuse.observation.level", "ERROR");
                    root.setAttribute("langfuse.observation.status_message", status == null ? "FAILED" : status);
                    root.setStatus(StatusCode.ERROR, status == null ? "FAILED" : status);
                }
                root.end(endNanos, TimeUnit.NANOSECONDS);
                if (provider != null) {
                    Thread.startVirtualThread(() -> {
                        try {
                            provider.forceFlush().join(5, TimeUnit.SECONDS);
                        } catch (RuntimeException ignored) {
                            // 导出失败不影响主流程
                        }
                    });
                }
            } catch (RuntimeException e) {
                log.debug("langfuse.trace_finish_failed reason={}", e.getClass().getSimpleName());
            }
        }
    }

    private static String spanName(String type, String name) {
        if (name == null || name.isBlank()) return type == null || type.isBlank() ? "step" : type.toLowerCase();
        return name;
    }

    private static void applyUsage(Span span, long prompt, long completion, long total) {
        if (span == null || (prompt <= 0 && completion <= 0 && total <= 0)) return;
        long effectiveTotal = total > 0 ? total : prompt + completion;
        span.setAttribute("langfuse.observation.usage_details",
                "{\"input\":" + prompt + ",\"output\":" + completion + ",\"total\":" + effectiveTotal + "}");
        if (prompt > 0) span.setAttribute("gen_ai.usage.input_tokens", prompt);
        if (completion > 0) span.setAttribute("gen_ai.usage.output_tokens", completion);
        if (effectiveTotal > 0) span.setAttribute("gen_ai.usage.total_tokens", effectiveTotal);
    }

    /** OTel Span 时间戳必须是 Unix epoch 纳秒；System.nanoTime() 是单调时钟，不能直接写入 span。 */
    private static long epochNanos() {
        return TimeUnit.MILLISECONDS.toNanos(System.currentTimeMillis());
    }

    private static String serviceSlug(String service) {
        String value = service == null ? "" : service.trim();
        if (value.isEmpty()) return "unknown";
        return value.replaceAll("[^A-Za-z0-9_.-]", "_");
    }

    private static String str(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    private static long number(Object value) {
        if (value instanceof Number n) return n.longValue();
        try {
            return value == null ? 0L : Long.parseLong(String.valueOf(value));
        } catch (NumberFormatException e) {
            return 0L;
        }
    }

    private static String truncate(String text, int max) {
        if (text == null) return "";
        return text.length() <= max ? text : text.substring(0, max) + "…（已截断）";
    }
}

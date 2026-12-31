package io.github.heartfire.policytong.controller;

import io.github.heartfire.policytong.app.PolicyApp;
import io.github.heartfire.policytong.config.ChatModelRegistry;
import io.github.heartfire.policytong.config.WritingTypeCatalog;
import io.github.heartfire.policytong.policy.access.PublicAiRateLimiter;
import io.github.heartfire.policytong.policy.auth.AuthPrincipal;
import io.github.heartfire.policytong.policy.chat.PolicyChatService;
import io.github.heartfire.policytong.policy.conversation.GuestChatMemory;
import io.github.heartfire.policytong.policy.conversation.GuestConversationIdentity;
import io.github.heartfire.policytong.policy.kb.AgentStepRepository;
import io.github.heartfire.policytong.policy.kb.KbAccessService;
import io.github.heartfire.policytong.policy.kb.KbException;
import io.github.heartfire.policytong.policy.kb.KbScope;
import io.github.heartfire.policytong.policy.kb.QaMetricsRepository;
import io.github.heartfire.policytong.policy.model.ModelQuotaGuard;
import io.github.heartfire.policytong.policy.observability.AgentTraceRecorder;
import io.github.heartfire.policytong.policy.observability.RunMetricsRecorder;
import io.github.heartfire.policytong.policy.runtime.SseRunCoordinator;
import io.github.heartfire.policytong.security.guard.InputGuard;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.core.io.UrlResource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.publisher.Flux;

import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

@RestController
@RequestMapping("/ai")
public class PolicyController {
    private static final Logger log = LoggerFactory.getLogger(PolicyController.class);
    private final PolicyApp policyApp;
    private final SseRunCoordinator runs;
    private final ChatModelRegistry modelRegistry;
    private final WritingTypeCatalog writingTypeCatalog;
    private final PolicyChatService chatService;
    private final InputGuard guard;
    private final KbAccessService kbAccess;
    private final QaMetricsRepository metricsRepository;
    private final AgentStepRepository stepRepository;
    private final PublicAiRateLimiter rateLimiter;
    private final RunMetricsRecorder runMetrics;
    private final ModelQuotaGuard modelQuotaGuard;
    private final AgentTraceRecorder traceRecorder;
    private final GuestChatMemory guestMemory = new GuestChatMemory();
    private final GuestChatMemory guestQuickAnswerMemory = new GuestChatMemory();

    public PolicyController(PolicyApp policyApp, SseRunCoordinator runs,
                            ChatModelRegistry modelRegistry, WritingTypeCatalog writingTypeCatalog,
                            PolicyChatService chatService,
                            @Qualifier("inputGuard") ObjectProvider<InputGuard> guard) {
        this(policyApp, runs, modelRegistry, writingTypeCatalog, chatService, guard, null, null, null, null, null, null);
    }

    public PolicyController(PolicyApp policyApp, SseRunCoordinator runs,
                            ChatModelRegistry modelRegistry, WritingTypeCatalog writingTypeCatalog,
                            PolicyChatService chatService,
                            @Qualifier("inputGuard") ObjectProvider<InputGuard> guard,
                            KbAccessService kbAccess, QaMetricsRepository metricsRepository,
                            AgentStepRepository stepRepository,
                            PublicAiRateLimiter rateLimiter,
                            RunMetricsRecorder runMetrics,
                            ModelQuotaGuard modelQuotaGuard) {
        this(policyApp, runs, modelRegistry, writingTypeCatalog, chatService, guard, kbAccess,
                metricsRepository, stepRepository, rateLimiter, runMetrics, modelQuotaGuard,
                AgentTraceRecorder.disabled());
    }

    @Autowired
    public PolicyController(PolicyApp policyApp, SseRunCoordinator runs,
                            ChatModelRegistry modelRegistry, WritingTypeCatalog writingTypeCatalog,
                            PolicyChatService chatService,
                            @Qualifier("inputGuard") ObjectProvider<InputGuard> guard,
                            KbAccessService kbAccess, QaMetricsRepository metricsRepository,
                            AgentStepRepository stepRepository,
                            PublicAiRateLimiter rateLimiter,
                            RunMetricsRecorder runMetrics,
                            ModelQuotaGuard modelQuotaGuard,
                            AgentTraceRecorder traceRecorder) {
        this.policyApp = policyApp; this.runs = runs;
        this.modelRegistry = modelRegistry; this.writingTypeCatalog = writingTypeCatalog;
        this.chatService = chatService; this.guard = guard.getIfAvailable();
        this.kbAccess = kbAccess;
        this.metricsRepository = metricsRepository;
        this.stepRepository = stepRepository;
        this.rateLimiter = rateLimiter;
        this.runMetrics = runMetrics;
        this.modelQuotaGuard = modelQuotaGuard;
        this.traceRecorder = traceRecorder == null ? AgentTraceRecorder.disabled() : traceRecorder;
    }

    @GetMapping("/models")
    public ChatModelRegistry.View models() { return modelRegistry.view(); }

    @GetMapping("/writing/types")
    public List<WritingTypeCatalog.TypeView> writingTypes() { return writingTypeCatalog.list(); }

    @GetMapping(value = "/policy_app/chat/sse", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter doChatWithPolicyAppBySse(String message, String chatId, String model, String asOf,
                                               @RequestParam(required = false) String kbIds,
                                               @RequestParam(defaultValue = "false") boolean enableWebSearch,
                                               HttpServletRequest request) {
        validateMessage(message);
        LocalDate requestDate = parseAsOf(asOf);
        var selected = resolveModel(model);
        String rawChatId = conversationId(chatId);
        String scope = GuestConversationIdentity.scope(request, rawChatId);
        KbScope kbScope = resolveKbScope(kbIds, request);
        String memoryKey = scope + "|" + kbScope.kbIds().stream().sorted().toList();
        var diagnostics = new java.util.concurrent.atomic.AtomicReference<java.util.Map<String, Object>>();
        long started = System.nanoTime();
        return runChat(message, request, rawChatId, scope, "qa", "/ai/policy_app/chat/sse", selected,
                Map.of("enableWebSearch", Boolean.toString(enableWebSearch)),
                memory -> policyApp.streamAnswer(message, memoryKey, selected.chatModel(), memory, selected.options(),
                        requestDate, kbScope, diagnostics::set, enableWebSearch, model == null || model.isBlank()),
                kbScope, diagnostics, started);
    }

    @GetMapping(value = "/research/chat", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter doChatWithResearchAgent(String message, String model, String chatId, String asOf,
                                              @RequestParam(required = false) String kbIds,
                                              @RequestParam(defaultValue = "false") boolean enableWebSearch,
                                              HttpServletRequest request) {
        validateMessage(message);
        LocalDate requestDate = parseAsOf(asOf);
        var selected = resolveModel(model);
        String rawChatId = conversationId(chatId);
        String scope = GuestConversationIdentity.scope(request, rawChatId);
        KbScope kbScope = resolveKbScope(kbIds, request);
        var diagnostics = new java.util.concurrent.atomic.AtomicReference<java.util.Map<String, Object>>();
        long started = System.nanoTime();
        return runChat(message, request, rawChatId, scope, "research", "/ai/research/chat", selected,
                Map.of("enableWebSearch", Boolean.toString(enableWebSearch)),
                memory -> policyApp.streamAnalysis(message, scope, selected.chatModel(), memory, selected.options(),
                        requestDate, kbScope, diagnostics::set, enableWebSearch, model == null || model.isBlank()),
                kbScope, diagnostics, started);
    }

    @GetMapping(value = "/writing/chat/sse", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter doChatWithWriting(String message, String model, String chatId, String writingType,
                                        HttpServletRequest request) {
        validateMessage(message);
        var selected = resolveModel(model);
        String typeLabel = resolveWritingType(writingType);
        String rawChatId = conversationId(chatId);
        String scope = GuestConversationIdentity.scope(request, rawChatId);
        Map<String, String> extra = new HashMap<>();
        if (typeLabel != null) extra.put("writingType", writingType == null ? "unknown" : writingType.trim().toLowerCase(Locale.ROOT));
        return runChat(message, request, rawChatId, scope, "writing", "/ai/writing/chat/sse", selected, extra,
                memory -> policyApp.streamWriting(message, scope, selected.chatModel(), memory, selected.options(), typeLabel),
                null, null, System.nanoTime());
    }

    @SuppressWarnings("unchecked")
    private SseEmitter runChat(String message, HttpServletRequest request, String rawChatId, String scope,
                               String mode, String endpoint, ChatModelRegistry.Resolved selected,
                               Map<String, String> extraAttributes,
                               Function<org.springframework.ai.chat.memory.ChatMemory, Flux<PolicyApp.StreamEvent>> producer,
                               KbScope kbScope, java.util.concurrent.atomic.AtomicReference<java.util.Map<String, Object>> diagnosticsRef,
                               long startedAtNanos) {
        UUID userId = currentUserId(request);
        if (rateLimiter != null) {
            var decision = rateLimiter.check(userId, request);
            if (!decision.allowed()) {
                Map<String, Object> extra = decision.retryAfterSeconds() > 0
                        ? Map.of("retryAfterSeconds", decision.retryAfterSeconds()) : null;
                return runs.rejectNow(decision.code(), decision.message(), extra);
            }
        }
        if (modelQuotaGuard != null && "writing".equals(mode)) {
            var quotaBlocked = modelQuotaGuard.precheck(selected.id());
            if (quotaBlocked != null) {
                Map<String, Object> extra = quotaBlocked.retryAfterSeconds() > 0
                        ? Map.of("retryAfterSeconds", quotaBlocked.retryAfterSeconds()) : null;
                return runs.rejectNow(quotaBlocked.code(), quotaBlocked.userMessage(), extra);
            }
        }
        var attributes = new HashMap<String, String>();
        attributes.put("mode", mode);
        attributes.put("model", selected.id());
        attributes.put("endpoint", endpoint);
        if (extraAttributes != null) attributes.putAll(extraAttributes);
        var outputChars = new AtomicLong();
        return runs.open(scope, Duration.ofMinutes(3), attributes, context -> {
            if (blocked(message, context)) return "REJECTED";
            boolean quickAnswer = "qa".equals(mode);
            var memory = quickAnswer
                    ? (userId == null ? guestQuickAnswerMemory : chatService.quickAnswerMemoryFor(userId, rawChatId, kbScope))
                    : (userId == null ? guestMemory : chatService.memoryFor(userId, rawChatId));
            var answer = new StringBuilder();
            var sourcesRef = new AtomicReference<List<Object>>(List.of());
            var timings = new RunTimings();
            var trace = traceRecorder.start(context.runId(), mode, selected.id(), rawChatId,
                    traceUser(request, userId), message);
            String traceStatus = "FAILED";
            Throwable traceError = null;
            context.attribute("stage", "quick".equals(mode) || "qa".equals(mode) ? "rewrite" : "research");
            try {
                Flux<PolicyApp.StreamEvent> stream = Flux.defer(() -> producer.apply(memory));
                if (modelQuotaGuard != null && "writing".equals(mode)) {
                    stream = stream.onErrorMap(error -> modelQuotaGuard.classify(selected.id(), error));
                }
                stream.doOnNext(event -> {
                    context.emit(event.event(), event.data());
                    long now = System.nanoTime();
                    if ("sources".equals(event.event()) && event.data() instanceof List<?> list) {
                        sourcesRef.set((List<Object>) list);
                        trace.onSources(list.size());
                        timings.markSources(now, startedAtNanos);
                        if (!"qa".equals(mode)) context.attribute("stage", "generation");
                    } else if ("step".equals(event.event()) && event.data() instanceof Map<?, ?> step) {
                        trace.onStep(step);
                        if (stepRepository != null) {
                            @SuppressWarnings("unchecked") Map<String, Object> stepMap = (Map<String, Object>) step;
                            stepRepository.upsert(context.runId(), rawChatId, userId, mode, stepMap);
                        }
                        if (runMetrics != null && "FAILED".equals(String.valueOf(step.get("status")))) {
                            Object toolName = step.get("name");
                            Object summary = step.get("outputSummary");
                            runMetrics.recordToolFailure(toolName == null ? "unknown" : toolName.toString(),
                                    summary == null ? "" : summary.toString());
                        }
                    } else if (event.event() == null && event.data() != null) {
                        String chunk = event.data().toString();
                        answer.append(chunk);
                        outputChars.addAndGet(chunk.length());
                        timings.markText(now, startedAtNanos);
                        context.attribute("stage", "generation");
                    }
                    var diagnostics = diagnosticsRef == null ? null : diagnosticsRef.get();
                    if (diagnostics != null) {
                        diagnostics.put("runId", context.runId());
                        diagnostics.put("remainingBudgetMs", context.remainingMillis());
                    }
                }).doFinally(signal -> context.attribute("outputChars", String.valueOf(outputChars.get()))).blockLast();
                context.checkActive();
                context.attribute("stage", "persistence");
                emitAndPersistMetrics(context, userId, rawChatId, mode, selected.id(), kbScope, diagnosticsRef,
                        startedAtNanos, message.length(), answer.length(), sourcesRef.get().size(), answer.toString(),
                        timings, null);
                persistTurn(context, userId, rawChatId, mode, message, answer, sourcesRef, quickAnswer, kbScope, startedAtNanos);
                traceStatus = "COMPLETED";
                return "COMPLETED";
            } catch (PolicyApp.GenerationTimeoutException e) {
                // 模型生成超时：已有正文时保留并标记未完成，不自动重跑；尚未产出正文时由上层重试或标记 TIMED_OUT。
                context.failureReason(e.reason());
                context.attribute("outputChars", String.valueOf(outputChars.get()));
                context.attribute("stage", "generation");
                emitAndPersistMetrics(context, userId, rawChatId, mode, selected.id(), kbScope, diagnosticsRef,
                        startedAtNanos, message.length(), answer.length(), sourcesRef.get().size(), answer.toString(),
                        timings, e.reason());
                // 超时的半截回答也写入历史，刷新或重新打开会话后仍能看到已生成内容。
                try {
                    persistTurn(context, userId, rawChatId, mode, message, answer, sourcesRef, quickAnswer, kbScope, startedAtNanos);
                } catch (RuntimeException persistError) {
                    log.warn("超时回答持久化失败 traceId={} mode={}：{}", context.runId(), mode, persistError.getClass().getSimpleName());
                }
                traceStatus = outputChars.get() > 0 ? "INCOMPLETE" : "TIMED_OUT";
                traceError = e;
                return traceStatus;
            } catch (RuntimeException | Error traceFailure) {
                traceError = traceFailure;
                throw traceFailure;
            } finally {
                trace.recordUsage(diagnosticsRef == null ? null : diagnosticsRef.get());
                trace.finish(answer.toString(), sourcesRef.get().size(), traceStatus, traceError);
            }
        });
    }

    private static String traceUser(HttpServletRequest request, UUID userId) {
        var principal = request == null ? null : request.getUserPrincipal();
        if (principal != null && principal.getName() != null && !principal.getName().isBlank()) {
            return principal.getName();
        }
        return userId == null ? "guest" : userId.toString();
    }

    /** 保存用户问题与助手回答（含超时保留的半截内容），并把回答路径步骤关联到消息。 */
    private void persistTurn(SseRunCoordinator.RunContext context, UUID userId, String rawChatId, String mode,
                             String message, StringBuilder answer, AtomicReference<List<Object>> sourcesRef,
                             boolean quickAnswer, KbScope kbScope, long startedAtNanos) {
        if (userId == null) return;
        int elapsedMs = (int) Math.min(Integer.MAX_VALUE, Math.max(0L, (System.nanoTime() - startedAtNanos) / 1_000_000));
        var saved = chatService.saveTurn(userId, rawChatId, mode, message, answer.toString(), sourcesRef.get(),
                quickAnswer ? kbScope : null, elapsedMs,
                context.attribute("enableWebSearch") == null ? null : Boolean.valueOf(context.attribute("enableWebSearch")));
        if (stepRepository != null && saved != null && saved.assistantMessageId() != null) {
            try {
                stepRepository.attachToMessage(context.runId(), UUID.fromString(saved.assistantMessageId()));
            } catch (IllegalArgumentException ignored) { }
        }
        context.emit("persisted", saved);
    }

    /** 记录本轮关键阶段时间，便于区分查证、模型首块、用户首段与收尾耗时。 */
    private static final class RunTimings {
        Long sourcesAtMs;
        Long firstTextAtMs;
        Long lastTextAtMs;

        void markSources(long nowNanos, long startedAtNanos) {
            if (sourcesAtMs == null) sourcesAtMs = (nowNanos - startedAtNanos) / 1_000_000;
        }
        void markText(long nowNanos, long startedAtNanos) {
            long elapsed = (nowNanos - startedAtNanos) / 1_000_000;
            if (firstTextAtMs == null) firstTextAtMs = elapsed;
            lastTextAtMs = elapsed;
        }
    }

    private void emitAndPersistMetrics(SseRunCoordinator.RunContext context, UUID userId, String rawChatId,
                                       String mode, String model, KbScope kbScope,
                                       java.util.concurrent.atomic.AtomicReference<java.util.Map<String, Object>> diagnosticsRef,
                                       long startedAtNanos, int questionChars, int answerChars, int sourceCount,
                                       String answer, RunTimings timings, String failureReason) {
        try {
            Map<String, Object> diagnostics = diagnosticsRef == null || diagnosticsRef.get() == null
                    ? Map.of() : new LinkedHashMap<>(diagnosticsRef.get());
            long totalMs = Math.max(0, (System.nanoTime() - startedAtNanos) / 1_000_000);
            long retrievalMs = diagnostics.get("retrievalMs") instanceof Number n ? n.longValue() : 0L;
            long researchMs = diagnostics.get("researchMs") instanceof Number n ? n.longValue() : 0L;
            long quickRewriteMs = "qa".equals(mode) && diagnostics.get("rewriteMs") instanceof Number n ? n.longValue() : 0L;
            // 模型生成耗时由 PolicyApp 显式记录（含首块等待与流式输出）；没有生成阶段时退化为总耗时扣减。
            long generationMs = diagnostics.get("generationMs") instanceof Number n ? n.longValue()
                    : Math.max(0L, totalMs - retrievalMs - quickRewriteMs - researchMs);
            Long lastTextAt = timings == null ? null : timings.lastTextAtMs;
            long tailMs = lastTextAt == null ? 0L : Math.max(0L, totalMs - lastTextAt);
            int citationCount = 0;
            var matcher = java.util.regex.Pattern.compile("[\\[［](E\\d+)[\\]］]").matcher(answer == null ? "" : answer);
            while (matcher.find()) citationCount++;
            long evidenceChars = diagnostics.get("evidenceChars") instanceof Number n ? n.longValue() : 0L;
            int estimatedInput = (int) Math.min(Integer.MAX_VALUE, (questionChars + evidenceChars + 80) / 2);
            int estimatedOutput = (int) Math.max(0, (answerChars + 1) / 2);
            List<String> kbIds = kbScope == null ? List.of()
                    : kbScope.kbIds().stream().map(UUID::toString).toList();
            Map<String, Object> metrics = new LinkedHashMap<>();
            metrics.put("runId", context.runId());
            metrics.put("mode", mode);
            metrics.put("model", model);
            metrics.put("kbIds", kbIds);
            metrics.put("retrievalMs", retrievalMs);
            metrics.put("researchMs", researchMs);
            metrics.put("generationMs", generationMs);
            metrics.put("totalMs", totalMs);
            metrics.put("sourcesMs", timings == null ? null : timings.sourcesAtMs);
            metrics.put("modelFirstChunkMs", diagnostics.get("modelFirstChunkMs"));
            metrics.put("userFirstTextMs", diagnostics.get("userFirstTextMs"));
            metrics.put("firstTextAtMs", timings == null ? null : timings.firstTextAtMs);
            metrics.put("lastTextAtMs", lastTextAt);
            metrics.put("tailMs", tailMs);
            metrics.put("failureReason", failureReason);
            String queueWaitRaw = context.attribute("queueWaitMs");
            if (queueWaitRaw != null && !queueWaitRaw.isBlank()) {
                try { metrics.put("queueWaitMs", Long.parseLong(queueWaitRaw)); }
                catch (NumberFormatException ignored) { }
            }
            metrics.put("sourceCount", sourceCount);
            metrics.put("citationCount", citationCount);
            metrics.put("estimatedInputTokens", estimatedInput);
            metrics.put("estimatedOutputTokens", estimatedOutput);
            metrics.put("tokenEstimateMethod", "chars/2");
            metrics.put("diagnostics", diagnostics);
            context.emit("metrics", metrics);
            if (metricsRepository != null) {
                metricsRepository.record(userId, rawChatId, mode, model, kbIds, questionChars, retrievalMs,
                        generationMs, totalMs, sourceCount, citationCount, estimatedInput, estimatedOutput, diagnostics);
            }
        } catch (RuntimeException ignored) {
            // 指标采集失败不影响问答响应
        }
    }

    private static UUID currentUserId(HttpServletRequest request) {
        if (request.getUserPrincipal() instanceof AuthPrincipal auth) {
            try { return UUID.fromString(auth.id()); } catch (IllegalArgumentException ignored) { }
        }
        return null;
    }

    /** 解析并校验本轮知识库范围：不传时默认公开政策库，传了无权限知识库直接拒绝。 */
    private KbScope resolveKbScope(String rawKbIds, HttpServletRequest request) {
        if (rawKbIds == null || rawKbIds.isBlank()) {
            if (kbAccess == null) return KbScope.defaultPolicy();
            try { return kbAccess.retrievalScope(KnowledgeBaseController.caller(request), List.of()); }
            catch (java.sql.SQLException e) { throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "知识库范围校验失败"); }
        }
        if (kbAccess == null) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "知识库服务暂不可用");
        List<UUID> ids = new java.util.ArrayList<>();
        for (String part : rawKbIds.split(",")) {
            String value = part.trim();
            if (value.isEmpty()) continue;
            try { ids.add(UUID.fromString(value)); }
            catch (IllegalArgumentException e) { throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "知识库标识无效"); }
        }
        try { return kbAccess.retrievalScope(KnowledgeBaseController.caller(request), ids.isEmpty() ? List.of() : ids); }
        catch (java.sql.SQLException e) { throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "知识库范围校验失败"); }
    }

    @ExceptionHandler(KbException.class)
    public ResponseEntity<Map<String, Object>> handleKbException(KbException e) {
        return ResponseEntity.status(e.status()).body(Map.of("code", e.code(), "message", e.getMessage()));
    }

    private String resolveWritingType(String writingType) {
        if (writingType == null || writingType.isBlank()) return null;
        return writingTypeCatalog.find(writingType)
                .map(WritingTypeCatalog.TypeView::label)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "所选写作类型不存在"));
    }

    private boolean blocked(String message, SseRunCoordinator.RunContext context) {
        context.checkActive();
        if (guard == null) return false;
        var result = guard.check(message);
        context.checkActive();
        if (!result.isBlocked()) return false;
        context.emit(null, cn.hutool.json.JSONUtil.toJsonStr(Map.of("type", "error", "message", result.getMessage())));
        return true;
    }

    private ChatModelRegistry.Resolved resolveModel(String name) {
        try { return modelRegistry.resolve(name); }
        catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage());
        }
    }

    private static LocalDate parseAsOf(String asOf) {
        if (asOf == null || asOf.isBlank()) return null;
        try { return LocalDate.parse(asOf.trim()); }
        catch (DateTimeParseException e) { throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "基准日格式需为 YYYY-MM-DD"); }
    }

    private static void validateMessage(String message) {
        if (message == null || message.isBlank() || message.length() > 8_000)
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "问题长度需为 1 至 8000 字符");
    }

    private static String conversationId(String id) {
        if (id == null || id.isBlank()) return UUID.randomUUID().toString();
        if (!id.matches("[A-Za-z0-9_:-]{1,128}"))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "会话编号不符合要求");
        return id;
    }

    @GetMapping("/files/{*filename}")
    public ResponseEntity<org.springframework.core.io.Resource> downloadFile(@PathVariable String filename) {
        try {
            String name = filename.startsWith("/") ? filename.substring(1) : filename;
            Path root = Path.of(System.getProperty("user.dir"), "tmp", "pdf").toRealPath();
            Path candidate = root.resolve(name).normalize();
            if (!candidate.startsWith(root) || !Files.isRegularFile(candidate)) return ResponseEntity.notFound().build();
            Path real = candidate.toRealPath();
            if (!real.startsWith(root)) return ResponseEntity.notFound().build();
            String encoded = URLEncoder.encode(real.getFileName().toString(), StandardCharsets.UTF_8).replace("+", "%20");
            return ResponseEntity.ok().contentType(MediaType.APPLICATION_PDF)
                    .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"download.pdf\"; filename*=UTF-8''" + encoded)
                    .body(new UrlResource(real.toUri()));
        } catch (IOException | IllegalArgumentException e) { return ResponseEntity.notFound().build(); }
    }
}

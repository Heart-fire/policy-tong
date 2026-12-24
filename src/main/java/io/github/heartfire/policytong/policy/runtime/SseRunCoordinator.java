package io.github.heartfire.policytong.policy.runtime;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PreDestroy;
import io.github.heartfire.policytong.policy.model.ModelCallException;
import io.github.heartfire.policytong.policy.observability.RunMetricsRecorder;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

/**
 * 统一管理问答和研究的准入、排队、执行与清理。
 * 全局并发名额满时，通过 Redis 共享队列排队；队列沿同一条 SSE 连接回报排队位置，
 * 轮到队首且有名额后自动领取名额并开始生成。
 */
public final class SseRunCoordinator {
    private static final Logger log = LoggerFactory.getLogger(SseRunCoordinator.class);
    private static final Duration QUEUE_HEARTBEAT_INTERVAL = Duration.ofSeconds(15);

    private final RedisRunGate gate;
    private final RunMetricsRecorder metrics;
    private final ObjectMapper mapper = new ObjectMapper();
    private final ThreadPoolExecutor executor;
    private final ScheduledExecutorService scheduler = Executors.newScheduledThreadPool(2);
    private final Duration maxQueueWait;
    private final Duration pollInterval;
    private final ConcurrentHashMap<String, QueuedRequest> pending = new ConcurrentHashMap<>();
    private ScheduledFuture<?> queuePoller;

    public SseRunCoordinator(RedisRunGate gate, int localThreads) { this(gate, localThreads, null); }

    public SseRunCoordinator(RedisRunGate gate, int localThreads, RunMetricsRecorder metrics) {
        this(gate, localThreads, metrics, Duration.ofSeconds(120), Duration.ofMillis(200));
    }

    public SseRunCoordinator(RedisRunGate gate, int localThreads, RunMetricsRecorder metrics,
                             Duration maxQueueWait, Duration pollInterval) {
        if (maxQueueWait == null || maxQueueWait.isNegative() || pollInterval == null || pollInterval.toMillis() < 1) {
            throw new IllegalArgumentException("排队等待时长不能为负，轮询间隔需为正数");
        }
        this.gate = gate;
        this.metrics = metrics;
        this.maxQueueWait = maxQueueWait;
        this.pollInterval = pollInterval;
        this.executor = new ThreadPoolExecutor(localThreads, localThreads, 0, TimeUnit.SECONDS,
                new SynchronousQueue<>(), new ThreadPoolExecutor.AbortPolicy());
        if (gate.maxQueuedRuns() > 0) {
            this.queuePoller = scheduler.scheduleWithFixedDelay(this::pollQueued,
                    pollInterval.toMillis(), pollInterval.toMillis(), TimeUnit.MILLISECONDS);
        }
    }

    public SseEmitter open(String conversationId, Duration timeout, Function<RunContext, String> work) {
        return open(conversationId, timeout, Map.of(), work);
    }

    public SseEmitter open(String conversationId, Duration timeout, Map<String, String> attributes,
                           Function<RunContext, String> work) {
        var emitter = new SseEmitter(queueTimeoutMillis(timeout));
        RedisRunGate.Admission admission;
        try {
            admission = gate.submit(conversationId);
        } catch (RedisRunGate.Busy e) {
            return reject(emitter, e.code(), busyMessage(e.code()), null);
        } catch (RuntimeException e) {
            return reject(emitter, "RUNTIME_UNAVAILABLE", "运行控制暂不可用，请稍后重试。", null);
        }
        if (admission instanceof RedisRunGate.Running running) {
            return startRunning(emitter, running.lease(), timeout, attributes, work);
        }
        RedisRunGate.Queued queued = (RedisRunGate.Queued) admission;
        var request = new QueuedRequest(emitter, queued.runId(), queued.sessionKey(), timeout, attributes, work);
        emitter.onTimeout(() -> cancelQueuedRequest(request, "TIMED_OUT", true));
        emitter.onError(error -> cancelQueuedRequest(request, "CANCELLED", true));
        emitter.onCompletion(() -> cancelQueuedRequest(request, "CANCELLED", true));
        pending.put(request.runId, request);
        request.emitQueue(queued.ahead());
        return emitter;
    }

    /** 在准入前直接返回一条 SSE 错误事件（如公网频率限流），复用统一的错误格式与拒绝计数。 */
    public SseEmitter rejectNow(String code, String message, Map<String, Object> extra) {
        return reject(new SseEmitter(), code, message, extra);
    }

    private SseEmitter startRunning(SseEmitter emitter, RedisRunGate.Lease lease, Duration timeout,
                                    Map<String, String> attributes, Function<RunContext, String> work) {
        var context = new RunContext(emitter, lease);
        if (attributes != null) context.attributes.putAll(attributes);
        emitter.onTimeout(() -> context.cancel("TIMED_OUT"));
        emitter.onError(error -> context.cancel("CANCELLED"));
        emitter.onCompletion(() -> { if (!context.finished.get()) context.cancel("CANCELLED"); });
        try {
            executor.execute(() -> execute(context, timeout, work));
        } catch (RejectedExecutionException e) {
            finishLease(lease, "CAPACITY_REACHED");
            return reject(emitter, "CAPACITY_REACHED", "服务繁忙，请稍后重试。", null);
        }
        return emitter;
    }

    private long queueTimeoutMillis(Duration timeout) {
        try {
            return Math.addExact(Math.addExact(maxQueueWait.toMillis(), timeout.toMillis()), 5_000L);
        } catch (ArithmeticException e) {
            return Long.MAX_VALUE;
        }
    }

    private void pollQueued() {
        try {
            for (QueuedRequest request : pending.values()) {
                try {
                    pollOne(request);
                } catch (RuntimeException e) {
                    log.warn("排队轮询失败 runId={} reason={}", request.runId, e.getClass().getSimpleName());
                }
            }
        } catch (Throwable e) {
            log.warn("排队轮询线程异常 reason={}", e.getClass().getSimpleName());
        }
    }

    private void pollOne(QueuedRequest request) {
        synchronized (request.lock) {
            if (request.state != QueueState.QUEUED) return;
        }
        long elapsedMs = (System.nanoTime() - request.enqueuedNanos) / 1_000_000L;
        if (elapsedMs >= maxQueueWait.toMillis()) {
            failQueued(request, "QUEUE_TIMEOUT", "排队等待超时，请稍后重试。", "QUEUE_TIMEOUT");
            return;
        }
        RedisRunGate.QueuePoll poll;
        try {
            poll = gate.pollQueued(request.runId, request.sessionKey);
        } catch (RuntimeException e) {
            failQueued(request, "RUNTIME_UNAVAILABLE", "运行控制暂不可用，请稍后重试。", "RUNTIME_UNAVAILABLE");
            return;
        }
        switch (poll.state()) {
            case RUNNING -> promoteQueued(request, poll.lease(), elapsedMs);
            case QUEUED -> updateQueuedPosition(request, poll.ahead());
            case LOST, LOCK_LOST -> failQueued(request, "QUEUE_EXPIRED", "排队已失效，请重新发起。", "QUEUE_EXPIRED");
        }
    }

    private void updateQueuedPosition(QueuedRequest request, int ahead) {
        boolean failed = false;
        synchronized (request.lock) {
            if (request.state != QueueState.QUEUED) return;
            long now = System.nanoTime();
            boolean changed = ahead != request.lastAhead;
            boolean ping = !changed && now - request.lastHeartbeatNanos >= QUEUE_HEARTBEAT_INTERVAL.toNanos();
            if (changed) {
                request.lastAhead = ahead;
                request.lastHeartbeatNanos = now;
            } else if (ping) {
                request.lastHeartbeatNanos = now;
            }
            if (!changed && !ping) return;
            try {
                if (changed) {
                    request.emitter.send(SseEmitter.event().name("queue").data(queuePayload(ahead)));
                } else {
                    request.emitter.send(SseEmitter.event().comment("ping"));
                }
            } catch (IOException | IllegalStateException e) {
                failed = true;
            }
        }
        if (failed) cancelQueuedRequest(request, "CANCELLED", true);
    }

    private void promoteQueued(QueuedRequest request, RedisRunGate.Lease lease, long elapsedMs) {
        RunContext context = null;
        boolean release = false;
        synchronized (request.lock) {
            if (request.state != QueueState.QUEUED) {
                release = true;
            } else {
                request.state = QueueState.RUNNING;
                context = new RunContext(request.emitter, lease);
                if (request.attributes != null) context.attributes.putAll(request.attributes);
                context.attribute("queueWaitMs", String.valueOf(elapsedMs));
                request.context = context;
            }
        }
        pending.remove(request.runId, request);
        if (release) {
            finishLease(lease, "CANCELLED");
            return;
        }
        final RunContext runContext = context;
        try {
            executor.execute(() -> execute(runContext, request.timeout, request.work));
        } catch (RejectedExecutionException e) {
            context.finished.set(true);
            finishLease(lease, "CAPACITY_REACHED");
            reject(request.emitter, "CAPACITY_REACHED", "服务繁忙，请稍后重试。", null);
        }
    }

    private void failQueued(QueuedRequest request, String code, String message, String status) {
        synchronized (request.lock) {
            if (request.state != QueueState.QUEUED) return;
            request.state = QueueState.DONE;
        }
        pending.remove(request.runId, request);
        try {
            gate.cancelQueued(request.runId, request.sessionKey, status);
        } catch (RuntimeException e) {
            log.warn("清理排队请求失败 runId={} reason={}", request.runId, e.getClass().getSimpleName());
        }
        reject(request.emitter, code, message, null);
    }

    private void cancelQueuedRequest(QueuedRequest request, String reason, boolean quiet) {
        RunContext context = null;
        boolean cancelRedis = false;
        synchronized (request.lock) {
            if (request.state == QueueState.DONE) return;
            if (request.state == QueueState.QUEUED) {
                request.state = QueueState.DONE;
                cancelRedis = true;
            } else if (request.state == QueueState.RUNNING) {
                context = request.context;
            }
        }
        pending.remove(request.runId, request);
        if (cancelRedis) {
            try {
                gate.cancelQueued(request.runId, request.sessionKey, reason);
            } catch (RuntimeException e) {
                log.warn("取消排队请求失败 runId={} reason={}", request.runId, e.getClass().getSimpleName());
            }
            if (quiet) {
                try { request.emitter.complete(); } catch (RuntimeException ignored) { }
            }
        }
        if (context != null) context.cancel(reason);
    }

    private void execute(RunContext context, Duration timeout, Function<RunContext, String> work) {
        long startedNanos = System.nanoTime();
        context.deadlineNanos = startedNanos + timeout.toNanos();
        context.thread.set(Thread.currentThread());
        var renewal = scheduler.scheduleWithFixedDelay(() -> {
            try {
                if (!gate.renew(context.lease)) context.cancel("LEASE_LOST");
            } catch (RuntimeException e) {
                context.cancel("LEASE_LOST");
            }
        }, gate.heartbeatMillis(), gate.heartbeatMillis(), TimeUnit.MILLISECONDS);
        var deadline = scheduler.schedule(() -> context.cancel("TIMED_OUT"), timeout.toMillis(), TimeUnit.MILLISECONDS);
        String outcome = "FAILED";
        try {
            context.checkActive();
            context.emit("run", Map.of("runId", context.lease.runId(), "type", "RUNNING"));
            outcome = work.apply(context);
            context.checkActive();
        } catch (CancellationException e) {
            outcome = context.cancelReason.get();
        } catch (Exception e) {
            if (context.cancelled.get() || Thread.currentThread().isInterrupted()) {
                outcome = context.cancelReason.get();
            } else {
                outcome = "FAILED";
                Map<String, Object> errorPayload;
                if (e instanceof ModelCallException modelError) {
                    context.failureReason.compareAndSet(null, modelError.code());
                    errorPayload = modelError.toSseError();
                } else {
                    context.failureReason.compareAndSet(null, e.getClass().getSimpleName());
                    errorPayload = Map.of("type", "error", "message", "本次处理失败，请稍后重试。");
                }
                if (metrics != null) metrics.recordFailure(e);
                log.warn("运行 {} 失败 stage={} outcome=FAILED：{}", context.lease.runId(), context.stage(), describeFailure(e));
                try { context.emit(null, json(errorPayload)); }
                catch (RuntimeException ignored) { }
            }
        } finally {
            renewal.cancel(false);
            deadline.cancel(false);
            context.finished.set(true);
            long durationMs = (System.nanoTime() - startedNanos) / 1_000_000;
            long outputChars = context.outputChars();
            // 终态：已输出正文的超时/中断统一记为 INCOMPLETE，保留用户已看到的内容；从未输出正文的记为 TIMED_OUT。
            String doneStatus = outcome;
            if ("TIMED_OUT".equals(outcome) && outputChars > 0) doneStatus = "INCOMPLETE";
            if (!"COMPLETED".equals(outcome)) {
                context.attribute("stage", context.stage());
                if (context.failureReason.get() != null) context.attribute("failureReason", context.failureReason.get());
                log.warn("run.finish traceId={} mode={} outcome={} stage={} durationMs={} outputChars={} reason={}",
                        context.lease.runId(), context.attributes.getOrDefault("mode", "unknown"), doneStatus,
                        context.stage(), durationMs, outputChars, context.failureReason.get() == null ? context.cancelReason.get() : context.failureReason.get());
            }
            // 工作已停止，清除中断标记后释放名额。
            Thread.interrupted();
            // 等执行者退出再释放名额，避免断开后并发超限。
            finishLease(context.lease, outcome);
            recordMetrics(context, outcome, durationMs);
            try {
                Map<String, Object> done = new LinkedHashMap<>();
                done.put("status", doneStatus);
                done.put("runId", context.lease.runId());
                done.put("elapsedMs", durationMs);
                if (!"COMPLETED".equals(doneStatus)) {
                    String reason = context.failureReason.get() != null ? context.failureReason.get() : context.cancelReason.get();
                    if (reason != null) done.put("reason", reason);
                    done.put("stage", context.stage());
                }
                context.emitter.send(SseEmitter.event().name("done").data(done));
                context.emitter.send("[DONE]");
            } catch (IOException | RuntimeException ignored) { }
            try { context.emitter.complete(); } catch (RuntimeException ignored) { }
            context.thread.set(null);
            Thread.interrupted();
        }
    }

    public final class RunContext {
        private final SseEmitter emitter;
        private final RedisRunGate.Lease lease;
        private final AtomicBoolean cancelled = new AtomicBoolean();
        private final AtomicBoolean finished = new AtomicBoolean();
        private final AtomicReference<String> cancelReason = new AtomicReference<>("CANCELLED");
        private final AtomicReference<Thread> thread = new AtomicReference<>();
        private final Map<String, String> attributes = new ConcurrentHashMap<>();
        private final AtomicReference<String> failureReason = new AtomicReference<>();
        private volatile long deadlineNanos = Long.MAX_VALUE;

        public void attribute(String key, String value) {
            if (key != null && value != null) attributes.put(key, value);
        }
        public void failureReason(String reason) {
            if (reason != null && !reason.isBlank()) failureReason.compareAndSet(null, reason);
        }
        public String stage() {
            return attributes.getOrDefault("stage", "unknown");
        }
        public String attribute(String key) {
            return key == null ? null : attributes.get(key);
        }
        /** 当前运行剩余总预算毫秒；预算未知时返回 0 表示未知。 */
        public long remainingMillis() {
            if (deadlineNanos == Long.MAX_VALUE) return 0L;
            return Math.max(0L, (deadlineNanos - System.nanoTime()) / 1_000_000);
        }
        private long outputChars() {
            try { return Long.parseLong(attributes.getOrDefault("outputChars", "0")); }
            catch (NumberFormatException ignored) { return 0L; }
        }
        private volatile Runnable cancellationHook = () -> { };

        private RunContext(SseEmitter emitter, RedisRunGate.Lease lease) { this.emitter = emitter; this.lease = lease; }
        public SseEmitter emitter() { return emitter; }
        public String runId() { return lease.runId(); }
        public void onCancel(Runnable hook) { cancellationHook = hook; if (cancelled.get()) hook.run(); }
        public void checkActive() { if (cancelled.get() || Thread.currentThread().isInterrupted()) throw new CancellationException(); }
        public void emit(String event, Object data) {
            checkActive();
            try {
                if (event == null) emitter.send(data);
                else emitter.send(SseEmitter.event().name(event).data(data));
            } catch (IOException | IllegalStateException e) {
                cancel("CANCELLED");
                throw new CancellationException();
            }
        }
        private void cancel(String reason) {
            if (finished.get() || !cancelled.compareAndSet(false, true)) return;
            cancelReason.set(reason);
            cancellationHook.run();
            Thread running = thread.get();
            if (running != null) running.interrupt();
            // 不在这里立即 complete；执行线程退出时统一发送带 status/reason 的 done 终态再关闭连接。
        }
    }

    private Object queuePayload(int ahead) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("type", "QUEUED");
        payload.put("ahead", ahead);
        payload.put("position", ahead + 1);
        payload.put("waitLimitSeconds", maxQueueWait.toSeconds());
        return payload;
    }

    private enum QueueState { QUEUED, RUNNING, DONE }

    private final class QueuedRequest {
        final SseEmitter emitter;
        final String runId;
        final String sessionKey;
        final Duration timeout;
        final Map<String, String> attributes;
        final Function<RunContext, String> work;
        final long enqueuedNanos = System.nanoTime();
        final Object lock = new Object();
        QueueState state = QueueState.QUEUED;
        RunContext context;
        int lastAhead = -1;
        long lastHeartbeatNanos = System.nanoTime();

        QueuedRequest(SseEmitter emitter, String runId, String sessionKey, Duration timeout,
                      Map<String, String> attributes, Function<RunContext, String> work) {
            this.emitter = emitter;
            this.runId = runId;
            this.sessionKey = sessionKey;
            this.timeout = timeout;
            this.attributes = attributes;
            this.work = work;
        }

        void emitQueue(int ahead) {
            boolean failed = false;
            synchronized (lock) {
                if (state != QueueState.QUEUED) return;
                lastAhead = ahead;
                lastHeartbeatNanos = System.nanoTime();
                try {
                    emitter.send(SseEmitter.event().name("queue").data(queuePayload(ahead)));
                } catch (IOException | IllegalStateException e) {
                    failed = true;
                }
            }
            if (failed) cancelQueuedRequest(this, "CANCELLED", true);
        }
    }

    private static String describeFailure(Throwable error) {
        StringBuilder text = new StringBuilder();
        Throwable current = error;
        for (int depth = 0; current != null && depth < 4; depth++, current = current.getCause()) {
            if (depth > 0) text.append(" <- ");
            text.append(current.getClass().getSimpleName());
            if (current.getMessage() != null && !current.getMessage().isBlank()) {
                text.append(": ").append(current.getMessage());
            }
        }
        return text.toString();
    }

    private String json(Object value) {
        try { return mapper.writeValueAsString(value); }
        catch (IOException e) { throw new IllegalStateException(e); }
    }
    private void recordMetrics(RunContext context, String outcome, long durationMs) {
        if (metrics == null) return;
        try {
            long outputChars = 0;
            try { outputChars = Long.parseLong(context.attributes.getOrDefault("outputChars", "0")); }
            catch (NumberFormatException ignored) { }
            context.attributes.put("stage", context.stage());
            metrics.record(new RunMetricsRecorder.RunObservation(
                    context.lease.runId(), Map.copyOf(context.attributes), outcome, durationMs, outputChars));
        } catch (RuntimeException ignored) { }
    }

    private SseEmitter reject(SseEmitter emitter, String code, String message, Map<String, Object> extra) {
        if (metrics != null) metrics.recordRejected(code);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("type", "error");
        body.put("code", code);
        body.put("message", message);
        if (extra != null) body.putAll(extra);
        try { emitter.send(json(body)); emitter.send("[DONE]"); emitter.complete(); }
        catch (IOException | IllegalStateException e) { emitter.completeWithError(e); }
        return emitter;
    }

    private static String busyMessage(String code) {
        return switch (code) {
            case "CONVERSATION_BUSY" -> "当前会话正在处理，请稍后重试。";
            case "QUEUE_FULL" -> "当前排队已满，请稍后重试。";
            default -> "服务繁忙，请稍后重试。";
        };
    }

    private void finishLease(RedisRunGate.Lease lease, String outcome) {
        try { gate.release(lease, outcome); }
        catch (RuntimeException e) { log.warn("运行 {} 释放名额失败，等待租约到期", lease.runId()); }
    }
    @PreDestroy
    public void close() {
        if (queuePoller != null) queuePoller.cancel(false);
        for (QueuedRequest request : pending.values()) {
            cancelQueuedRequest(request, "CANCELLED", true);
        }
        pending.clear();
        executor.shutdown();
        try { if (!executor.awaitTermination(5, TimeUnit.SECONDS)) executor.shutdownNow(); }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        scheduler.shutdownNow();
    }
}

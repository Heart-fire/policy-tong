package io.github.heartfire.policytong.policy.runtime;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import io.github.heartfire.policytong.policy.observability.RunMetricsRecorder;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

/** 统一管理问答和研究的准入、执行与清理。 */
public final class SseRunCoordinator {
    private static final Logger log = LoggerFactory.getLogger(SseRunCoordinator.class);
    private final RedisRunGate gate;
    private final RunMetricsRecorder metrics;
    private final ObjectMapper mapper = new ObjectMapper();
    private final ThreadPoolExecutor executor;
    private final ScheduledExecutorService scheduler = Executors.newScheduledThreadPool(2);

    public SseRunCoordinator(RedisRunGate gate, int localThreads) { this(gate, localThreads, null); }

    public SseRunCoordinator(RedisRunGate gate, int localThreads, RunMetricsRecorder metrics) {
        this.gate = gate; this.metrics = metrics;
        this.executor = new ThreadPoolExecutor(localThreads, localThreads, 0, TimeUnit.SECONDS,
                new SynchronousQueue<>(), new ThreadPoolExecutor.AbortPolicy());
    }

    public SseEmitter open(String conversationId, Duration timeout, Function<RunContext, String> work) {
        return open(conversationId, timeout, java.util.Map.of(), work);
    }

    public SseEmitter open(String conversationId, Duration timeout, java.util.Map<String, String> attributes,
                           Function<RunContext, String> work) {
        var emitter = new SseEmitter(timeout.toMillis() + 5_000);
        RedisRunGate.Lease lease;
        try {
            lease = gate.acquire(conversationId);
        } catch (RedisRunGate.Busy e) {
            reject(emitter, e.code(), "当前会话正在处理，或服务繁忙，请稍后重试。");
            return emitter;
        } catch (RuntimeException e) {
            reject(emitter, "RUNTIME_UNAVAILABLE", "运行控制暂不可用，请稍后重试。");
            return emitter;
        }
        var context = new RunContext(emitter, lease);
        if (attributes != null) context.attributes.putAll(attributes);
        emitter.onTimeout(() -> context.cancel("TIMED_OUT"));
        emitter.onError(error -> context.cancel("CANCELLED"));
        emitter.onCompletion(() -> { if (!context.finished.get()) context.cancel("CANCELLED"); });
        try {
            executor.execute(() -> execute(context, timeout, work));
        } catch (RejectedExecutionException e) {
            finishLease(lease, "CAPACITY_REACHED");
            reject(emitter, "CAPACITY_REACHED", "服务繁忙，请稍后重试。");
        }
        return emitter;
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
            context.emit("run", Map.of("runId", context.lease.runId()));
            outcome = work.apply(context);
            context.checkActive();
        } catch (CancellationException e) {
            outcome = context.cancelReason.get();
        } catch (Exception e) {
            if (context.cancelled.get() || Thread.currentThread().isInterrupted()) {
                outcome = context.cancelReason.get();
            } else {
                outcome = "FAILED";
                context.failureReason.compareAndSet(null, e.getClass().getSimpleName());
                log.warn("运行 {} 失败 stage={} outcome=FAILED：{}", context.lease.runId(), context.stage(), e.getClass().getSimpleName());
                try { context.emit(null, json(Map.of("type", "error", "message", "本次处理失败，请稍后重试。"))); }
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
                Map<String, Object> done = new java.util.LinkedHashMap<>();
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
        private final java.util.Map<String, String> attributes = new java.util.concurrent.ConcurrentHashMap<>();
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
                    context.lease.runId(), java.util.Map.copyOf(context.attributes), outcome, durationMs, outputChars));
        } catch (RuntimeException ignored) { }
    }

    private void reject(SseEmitter emitter, String code, String message) {
        if (metrics != null) metrics.recordRejected(code);
        try { emitter.send(json(Map.of("type", "error", "code", code, "message", message))); emitter.send("[DONE]"); emitter.complete(); }
        catch (IOException | IllegalStateException e) { emitter.completeWithError(e); }
    }
    private void finishLease(RedisRunGate.Lease lease, String outcome) {
        try { gate.release(lease, outcome); }
        catch (RuntimeException e) { log.warn("运行 {} 释放名额失败，等待租约到期", lease.runId()); }
    }
    @PreDestroy
    public void close() {
        executor.shutdown();
        try { if (!executor.awaitTermination(5, TimeUnit.SECONDS)) executor.shutdownNow(); }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        scheduler.shutdownNow();
    }
}

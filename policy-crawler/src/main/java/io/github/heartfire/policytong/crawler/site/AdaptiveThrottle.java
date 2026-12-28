package io.github.heartfire.policytong.crawler.site;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.LongSupplier;

/**
 * 按域名自适应限速（AIMD + 抖动）：
 * 成功时逐步回落延迟（×0.8），被封锁/429/5xx/网络异常时延迟翻倍，上限 30s。
 */
public final class AdaptiveThrottle {
    private static final long DEFAULT_MAX_DELAY_MS = 30_000;
    private static final long JITTER_CAP_MS = 5_000;

    private final LongSupplier baseDelayMs;
    private final long maxDelayMs;
    private final ConcurrentHashMap<String, HostState> hosts = new ConcurrentHashMap<>();

    public AdaptiveThrottle(LongSupplier baseDelayMs) {
        this(baseDelayMs, DEFAULT_MAX_DELAY_MS);
    }

    public AdaptiveThrottle(LongSupplier baseDelayMs, long maxDelayMs) {
        this.baseDelayMs = baseDelayMs;
        this.maxDelayMs = Math.max(1, maxDelayMs);
    }

    /** 请求前按域名等待当前自适应延迟（带 ±20% 抖动）。 */
    public void acquire(String host) throws InterruptedException {
        long base = currentBase();
        if (base <= 0) return;
        HostState state = state(host);
        long waitMs;
        synchronized (state) {
            if (state.delayMs < base) state.delayMs = base;
            long target = state.delayMs;
            long jitter = Math.round(Math.min(JITTER_CAP_MS, target) * 0.2
                    * (ThreadLocalRandom.current().nextDouble() * 2 - 1));
            long waitTarget = Math.max(base, target + jitter);
            long now = System.nanoTime();
            long waitNanos = waitTarget * 1_000_000L - (state.lastRequestNanos == 0 ? 0 : now - state.lastRequestNanos);
            waitMs = waitNanos > 0 ? waitNanos / 1_000_000L : 0;
            if (state.lastRequestNanos == 0) state.lastRequestNanos = now;
        }
        if (waitMs > 0) Thread.sleep(waitMs);
        synchronized (state) {
            state.lastRequestNanos = System.nanoTime();
        }
    }

    public void onResponse(String host, int status) {
        if (status == 403 || status == 429 || status >= 500) {
            onBlocked(host);
        } else if (status >= 200 && status < 300) {
            onSuccess(host);
        }
    }

    public void onError(String host) {
        onBlocked(host);
    }

    public void onBlocked(String host) {
        long base = currentBase();
        HostState state = state(host);
        synchronized (state) {
            long current = Math.max(state.delayMs, base);
            state.delayMs = Math.min(maxDelayMs, Math.max(base, current * 2));
            state.blocked++;
        }
    }

    public void onSuccess(String host) {
        long base = currentBase();
        HostState state = state(host);
        synchronized (state) {
            long current = Math.max(state.delayMs, base);
            state.delayMs = Math.max(base, Math.round(current * 0.8));
            state.success++;
        }
    }

    public long currentDelayMs(String host) {
        long base = currentBase();
        HostState state = hosts.get(host);
        if (state == null) return base;
        synchronized (state) {
            return Math.max(base, state.delayMs);
        }
    }

    public Map<String, Object> snapshot() {
        Map<String, Object> result = new LinkedHashMap<>();
        for (var e : hosts.entrySet()) {
            Map<String, Object> view = new LinkedHashMap<>();
            synchronized (e.getValue()) {
                view.put("currentDelayMs", Math.max(currentBase(), e.getValue().delayMs));
                view.put("blocked", e.getValue().blocked);
                view.put("success", e.getValue().success);
            }
            result.put(e.getKey(), view);
        }
        return result;
    }

    private long currentBase() {
        return Math.max(0, baseDelayMs.getAsLong());
    }

    private HostState state(String host) {
        return hosts.computeIfAbsent(host == null || host.isBlank() ? "unknown" : host.toLowerCase(java.util.Locale.ROOT),
                k -> new HostState());
    }

    private static final class HostState {
        long delayMs;
        long lastRequestNanos;
        long blocked;
        long success;
    }
}

package io.github.heartfire.policytong.controller;

import io.github.heartfire.policytong.policy.runtime.SseRunCoordinator;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.context.annotation.Profile;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.time.Duration;
import java.util.Map;

/**
 * 仅 loadtest profile 启用的容量压测入口：绕过真实模型，用可控时长的 SSE 工作负载
 * 验证 Redis 并发门禁、线程池、SSE 流式与拒绝语义。仅允许本机回环地址访问。
 */
@RestController
@Profile("loadtest")
@RequestMapping("/ai/loadtest")
public class LoadtestController {
    private final SseRunCoordinator runs;

    public LoadtestController(SseRunCoordinator runs) {
        this.runs = runs;
    }

    @GetMapping(value = "/sse", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter sse(@RequestParam(defaultValue = "loadtest-chat") String conversationId,
                          @RequestParam(defaultValue = "1000") long workMs,
                          @RequestParam(defaultValue = "10") int chunks,
                          HttpServletRequest request) {
        if (!isLoopback(request.getRemoteAddr())) {
            throw new IllegalArgumentException("loadtest 入口仅允许本机访问");
        }
        long durationMs = Math.max(0L, Math.min(workMs, 120_000L));
        int count = Math.max(1, Math.min(chunks, 200));
        long intervalNanos = durationMs * 1_000_000L / count;
        Duration timeout = Duration.ofMillis(Math.min(300_000L, durationMs + 30_000L));
        var attributes = Map.of("mode", "loadtest", "endpoint", "/ai/loadtest/sse");
        return runs.open(conversationId, timeout, attributes, context -> {
            long started = System.nanoTime();
            for (int i = 1; i <= count; i++) {
                context.checkActive();
                long sleepNanos = started + intervalNanos * i - System.nanoTime();
                if (sleepNanos > 0) {
                    try {
                        Thread.sleep(sleepNanos / 1_000_000L, (int) (sleepNanos % 1_000_000L));
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        context.checkActive();
                    }
                }
                context.checkActive();
                context.emit(null, "chunk-" + i + " ");
            }
            return "COMPLETED";
        });
    }

    private static boolean isLoopback(String address) {
        return "127.0.0.1".equals(address) || "0:0:0:0:0:0:0:1".equals(address) || "::1".equals(address);
    }
}

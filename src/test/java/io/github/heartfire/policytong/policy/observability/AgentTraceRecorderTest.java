package io.github.heartfire.policytong.policy.observability;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class AgentTraceRecorderTest {
    @Test void disabledRecorderIsNoop() {
        var recorder = AgentTraceRecorder.disabled();
        assertFalse(recorder.enabled());
        var trace = recorder.start("run", "research", "deepseek-flash", "chat-1", "admin", "问题");
        trace.onSources(1);
        trace.onStep(Map.of("id", "s1", "type", "TOOL", "name", "search_knowledge", "status", "COMPLETED",
                "inputSummary", "q", "outputSummary", "r", "durationMs", 10));
        trace.finish("回答", 1, "COMPLETED", null);
    }

    @Test void exportsLangfuseCompatibleOtlpTraceWithMcpAttributes() throws Exception {
        AtomicReference<String> auth = new AtomicReference<>();
        AtomicReference<String> path = new AtomicReference<>();
        AtomicReference<byte[]> body = new AtomicReference<>();
        AtomicReference<String> contentType = new AtomicReference<>();
        CountDownLatch received = new CountDownLatch(1);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/public/otel/v1/traces", exchange -> {
            path.set(exchange.getRequestURI().getPath());
            auth.set(exchange.getRequestHeaders().getFirst("Authorization"));
            contentType.set(exchange.getRequestHeaders().getFirst("Content-Type"));
            body.set(exchange.getRequestBody().readAllBytes());
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
            received.countDown();
        });
        // 允许任意路径被捕获（只关心前缀）
        server.createContext("/", exchange -> {
            path.set(exchange.getRequestURI().getPath());
            auth.set(exchange.getRequestHeaders().getFirst("Authorization"));
            contentType.set(exchange.getRequestHeaders().getFirst("Content-Type"));
            body.set(exchange.getRequestBody().readAllBytes());
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
            received.countDown();
        });
        server.start();
        String base = "http://127.0.0.1:" + server.getAddress().getPort();
        AgentTraceRecorder recorder = new AgentTraceRecorder(true, base, "agent-uuid", "sk-test");
        try {
            assertTrue(recorder.enabled());
            var trace = recorder.start("run-1", "research", "deepseek-flash", "chat-session-1", "admin", "北京今天天气");
            trace.onSources(3);
            trace.onStep(Map.of("id", "step-1", "type", "TOOL", "name", "mcp_load_tools",
                    "status", "RUNNING", "inputSummary", "service=amap-maps"));
            Map<String, Object> done = new LinkedHashMap<>(Map.of("id", "step-1", "type", "TOOL", "name", "mcp_load_tools",
                    "status", "COMPLETED", "inputSummary", "service=amap-maps", "outputSummary", "已加载工具",
                    "durationMs", 15));
            trace.onStep(done);
            Map<String, Object> mcp = new LinkedHashMap<>();
            mcp.put("id", "step-2");
            mcp.put("type", "TOOL");
            mcp.put("name", "mcp_amap_maps_maps_weather");
            mcp.put("status", "COMPLETED");
            mcp.put("inputSummary", "{\"city\":\"北京\"}");
            mcp.put("outputSummary", "{\"weather\":\"晴\"}");
            mcp.put("durationMs", 88);
            mcp.put("details", Map.of("kind", "mcp_tool", "service", "amap-maps", "tool", "maps_weather"));
            trace.onStep(mcp);
            Map<String, Object> failed = new LinkedHashMap<>();
            failed.put("id", "step-3");
            failed.put("type", "TOOL");
            failed.put("name", "web_search");
            failed.put("status", "FAILED");
            failed.put("inputSummary", "query=test");
            failed.put("outputSummary", "失败：超时");
            trace.onStep(failed);
            trace.finish("今天晴，5℃。", 3, "COMPLETED", null);

            assertTrue(received.await(8, TimeUnit.SECONDS), "OTLP 上报请求应在 forceFlush 后到达");
            assertEquals("/api/public/otel/v1/traces", path.get());
            String expected = "Basic " + Base64.getEncoder().encodeToString("agent-uuid:sk-test".getBytes(StandardCharsets.UTF_8));
            assertEquals(expected, auth.get());
            byte[] payload = body.get();
            assertNotNull(payload);
            assertTrue(payload.length > 100, "protobuf 负载不应为空");
            assertNotNull(contentType.get());
            String text = new String(payload, StandardCharsets.ISO_8859_1);
            assertTrue(text.contains("langfuse.observation.type"));
            assertTrue(text.contains("mcp__amap-maps__maps_weather"));
            assertTrue(text.contains("agentic.tool.type"));
            assertTrue(text.contains("policy-tong/research"));
            assertTrue(text.contains("langfuse.trace.input"));
        } finally {
            recorder.close();
            server.stop(0);
        }
    }
}

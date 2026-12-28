package io.github.heartfire.policytong.policy.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.modelcontextprotocol.client.transport.HttpClientSseClientTransport;
import io.modelcontextprotocol.client.transport.HttpClientStreamableHttpTransport;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/** 用本地 Streamable HTTP 模拟端点验证官方 MCP SDK 传输层的真实握手、工具发现与调用。 */
class SdkMcpClientFactoryTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private HttpServer server;
    private final AtomicReference<String> authHeader = new AtomicReference<>();

    @BeforeEach void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/mcp", this::handle);
        server.start();
    }

    @AfterEach void stop() {
        server.stop(0);
    }

    @Test void sdkClientPerformsRealStreamableHttpHandshakeAndToolCall() throws Exception {
        String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/mcp";
        McpService service = new McpService(UUID.randomUUID(), "stub", "", McpTransportType.STREAMABLE_HTTP, url,
                McpAuthType.BEARER, "", "test-token", 5000, 0, true, "", List.of(), "", null, true, "", "test",
                null, null);
        var manager = new McpClientManager(new SdkMcpClientFactory());
        try {
            McpClientManager.McpDiscovery discovery = manager.probe(service);
            assertEquals("stub-mcp", discovery.serverInfo().name());
            assertEquals("0.1.0", discovery.serverInfo().version());
            assertEquals("stub usage", discovery.serverInfo().instructions());
            assertEquals(1, discovery.tools().size());
            McpToolDescriptor tool = discovery.tools().getFirst();
            assertEquals("echo", tool.name());
            assertEquals("回显文本", tool.description());
            assertEquals("object", tool.inputSchema().get("type"));
            assertEquals("Bearer test-token", authHeader.get());

            // 真实调用：同一连接缓存并复用
            McpCallResult result = manager.callTool(service, "echo", Map.of("text", "北京"));
            assertTrue(result.success(), result.error());
            assertEquals("echo:北京", result.output());
        } finally {
            manager.close();
        }
    }

    @Test void transportBuilderSplitsBaseUrlAndPathForBothTransports() {
        McpService streamable = new McpService(UUID.randomUUID(), "s", "", McpTransportType.STREAMABLE_HTTP,
                "https://mcp.example.com:8443/api/v2/mcp?x=1", McpAuthType.NONE, "", "", 5000, 0, true, "",
                List.of(), "", null, true, "", "", null, null);
        assertInstanceOf(HttpClientStreamableHttpTransport.class, SdkMcpClientFactory.buildTransport(streamable));
        McpService sse = new McpService(UUID.randomUUID(), "s", "", McpTransportType.SSE,
                "https://mcp.example.com/sse", McpAuthType.HEADER, "X-Api-Key", "secret", 5000, 0, true, "",
                List.of(), "", null, true, "", "", null, null);
        assertInstanceOf(HttpClientSseClientTransport.class, SdkMcpClientFactory.buildTransport(sse));
    }

    private void handle(HttpExchange exchange) throws IOException {
        String method = exchange.getRequestMethod();
        if ("DELETE".equals(method)) {
            exchange.sendResponseHeaders(204, -1);
            exchange.close();
            return;
        }
        authHeader.set(exchange.getRequestHeaders().getFirst("Authorization"));
        if (!"Bearer test-token".equals(authHeader.get())) {
            respond(exchange, 401, "{\"error\":\"unauthorized\"}");
            return;
        }
        byte[] body = exchange.getRequestBody().readAllBytes();
        JsonNode request;
        try {
            request = JSON.readTree(body);
        } catch (Exception e) {
            respond(exchange, 400, "{}");
            return;
        }
        String rpcMethod = request.path("method").asText();
        JsonNode id = request.get("id");
        if (id == null) {
            // notifications/initialized 等通知：202 无响应体
            exchange.sendResponseHeaders(202, -1);
            exchange.close();
            return;
        }
        String result;
        switch (rpcMethod) {
            case "initialize" -> result = """
                    {"protocolVersion":"2025-03-26","capabilities":{"tools":{}},
                     "serverInfo":{"name":"stub-mcp","version":"0.1.0"},"instructions":"stub usage"}
                    """;
            case "tools/list" -> result = """
                    {"tools":[{"name":"echo","description":"回显文本",
                      "inputSchema":{"type":"object","properties":{"text":{"type":"string"}},"required":["text"]}}]}
                    """;
            case "tools/call" -> {
                String text = request.path("params").path("arguments").path("text").asText("");
                result = "{\"content\":[{\"type\":\"text\",\"text\":\"echo:" + text + "\"}],\"isError\":false}";
            }
            default -> result = "{}";
        }
        respond(exchange, 200, "{\"jsonrpc\":\"2.0\",\"id\":" + id + ",\"result\":" + result + "}");
    }

    private static void respond(HttpExchange exchange, int status, String json) throws IOException {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }
}

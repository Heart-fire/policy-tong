package io.github.heartfire.policytong.policy.mcp;

import io.modelcontextprotocol.client.McpClient;
import io.modelcontextprotocol.client.McpSyncClient;
import io.modelcontextprotocol.client.transport.HttpClientSseClientTransport;
import io.modelcontextprotocol.client.transport.HttpClientStreamableHttpTransport;
import io.modelcontextprotocol.spec.McpClientTransport;
import io.modelcontextprotocol.spec.McpSchema;

import java.net.URI;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 基于官方 MCP Java SDK 创建外部服务连接：Streamable HTTP / SSE，禁用重定向，静态认证头。 */
public final class SdkMcpClientFactory implements McpClientFactory {
    @Override
    public McpProtocolClient open(McpService service) {
        McpClientTransport transport = buildTransport(service);
        McpSyncClient client = McpClient.sync(transport)
                .requestTimeout(Duration.ofMillis(service.timeoutMs()))
                .initializationTimeout(Duration.ofMillis(service.timeoutMs()))
                .clientInfo(new McpSchema.Implementation("policy-tong", "1.0.0"))
                .build();
        return new SdkMcpProtocolClient(client);
    }

    static McpClientTransport buildTransport(McpService service) {
        URI uri = URI.create(service.url());
        if (uri.getHost() == null) throw new IllegalArgumentException("服务 URL 缺少主机名");
        String base = uri.getScheme() + "://" + uri.getRawAuthority();
        String path = uri.getRawPath();
        if (path == null || path.isBlank()) {
            path = service.transport() == McpTransportType.SSE ? "/sse" : "/mcp";
        }
        if (uri.getRawQuery() != null) path += "?" + uri.getRawQuery();
        Duration connectTimeout = Duration.ofMillis(Math.max(1_000, Math.min(service.timeoutMs(), 60_000)));
        String headerName = service.credentialHeaderName();
        String headerValue = service.credentialHeaderValue();
        if (service.transport() == McpTransportType.STREAMABLE_HTTP) {
            var builder = HttpClientStreamableHttpTransport.builder(base)
                    .endpoint(path)
                    .connectTimeout(connectTimeout)
                    .customizeClient(client -> client.followRedirects(HttpClient.Redirect.NEVER));
            if (!headerName.isBlank()) {
                builder.customizeRequest(request -> request.header(headerName, headerValue));
            }
            return builder.build();
        }
        var builder = HttpClientSseClientTransport.builder(base)
                .sseEndpoint(path)
                .connectTimeout(connectTimeout)
                .customizeClient(client -> client.followRedirects(HttpClient.Redirect.NEVER));
        if (!headerName.isBlank()) {
            builder.customizeRequest(request -> request.header(headerName, headerValue));
        }
        return builder.build();
    }

    private static final class SdkMcpProtocolClient implements McpProtocolClient {
        private final McpSyncClient client;

        private SdkMcpProtocolClient(McpSyncClient client) {
            this.client = client;
        }

        @Override
        public McpServerInfo initialize() {
            McpSchema.InitializeResult result = client.initialize();
            McpSchema.Implementation info = result == null ? null : result.serverInfo();
            return new McpServerInfo(info == null ? "" : info.name(), info == null ? "" : info.version(),
                    result == null || result.instructions() == null ? "" : result.instructions(),
                    result == null ? "" : result.protocolVersion());
        }

        @Override
        public List<McpToolDescriptor> listTools() {
            List<McpToolDescriptor> tools = new ArrayList<>();
            String cursor = null;
            int pages = 0;
            do {
                McpSchema.ListToolsResult result = cursor == null ? client.listTools() : client.listTools(cursor);
                if (result == null) break;
                if (result.tools() != null) {
                    for (McpSchema.Tool tool : result.tools()) {
                        if (tool == null || tool.name() == null || tool.name().isBlank()) continue;
                        tools.add(toDescriptor(tool));
                    }
                }
                cursor = result.nextCursor();
                pages++;
            } while (cursor != null && !cursor.isBlank() && pages < 10);
            return List.copyOf(tools);
        }

        @Override
        public McpCallResult callTool(String toolName, Map<String, Object> arguments) {
            McpSchema.CallToolResult result = client.callTool(new McpSchema.CallToolRequest(
                    toolName, arguments == null ? Map.of() : arguments));
            String text = extractText(result);
            boolean error = result != null && Boolean.TRUE.equals(result.isError());
            if (error) return McpCallResult.fail(text.isBlank() ? "上游工具返回错误" : text, 0L);
            return McpCallResult.ok(text, 0L);
        }

        private static String extractText(McpSchema.CallToolResult result) {
            if (result == null) return "";
            StringBuilder text = new StringBuilder();
            if (result.content() != null) {
                for (McpSchema.Content content : result.content()) {
                    if (content instanceof McpSchema.TextContent tc) {
                        if (tc.text() != null) text.append(tc.text());
                    } else if (content instanceof McpSchema.EmbeddedResource er) {
                        if (er.resource() instanceof McpSchema.TextResourceContents trc && trc.text() != null) {
                            text.append(trc.text());
                        } else {
                            text.append("[资源内容:").append(er.resource() == null ? "" : er.resource().uri()).append("]");
                        }
                    } else if (content instanceof McpSchema.ImageContent) {
                        text.append("[图片内容已省略]");
                    } else if (content instanceof McpSchema.ResourceLink link) {
                        text.append("[资源链接:").append(link.uri() == null ? "" : link.uri()).append("]");
                    } else if (content != null) {
                        text.append("[").append(content.type()).append(" 内容已省略]");
                    }
                }
            }
            if (text.isEmpty() && result.structuredContent() != null) {
                try {
                    text.append(io.github.heartfire.policytong.policy.document.CorpusFiles.JSON
                            .writeValueAsString(result.structuredContent()));
                } catch (Exception ignored) {
                    // 保持空输出
                }
            }
            return text.toString();
        }

        private static McpToolDescriptor toDescriptor(McpSchema.Tool tool) {
            Map<String, Object> schema = new LinkedHashMap<>();
            McpSchema.JsonSchema input = tool.inputSchema();
            if (input != null) {
                if (input.type() != null) schema.put("type", input.type());
                if (input.properties() != null) schema.put("properties", input.properties());
                if (input.required() != null && !input.required().isEmpty()) schema.put("required", input.required());
                if (input.additionalProperties() != null) schema.put("additionalProperties", input.additionalProperties());
                if (input.defs() != null && !input.defs().isEmpty()) schema.put("$defs", input.defs());
                if (input.definitions() != null && !input.definitions().isEmpty()) {
                    schema.put("definitions", input.definitions());
                }
            }
            if (!schema.containsKey("type")) schema.put("type", "object");
            String description = tool.description() == null ? "" : tool.description();
            if (description.length() > 2_000) description = description.substring(0, 2_000) + "…";
            String title = tool.title() == null ? "" : tool.title();
            if (title.length() > 200) title = title.substring(0, 200);
            return new McpToolDescriptor(tool.name().trim(), title, description, schema);
        }

        @Override
        public void close() {
            try {
                client.closeGracefully();
            } catch (Exception ignored) {
                try {
                    client.close();
                } catch (Exception ignoredAgain) {
                    // 忽略关闭失败
                }
            }
        }
    }
}

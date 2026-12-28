package io.github.heartfire.policytong.policy.mcp;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 外部 MCP 连接管理：按服务缓存连接、懒连接（首次使用时握手）、配置变更自动重建、
 * 会话失效（Invalid session ID / 404）自愈重连一次。
 * 工具调用本身不自动重试：远端可能已执行但响应丢失，交由模型确认后再决定是否重新调用。
 */
public final class McpClientManager implements AutoCloseable {
    private static final class Connection {
        final Object lock = new Object();
        McpProtocolClient client;
        String fingerprint = "";
        boolean initialized;
    }

    private final McpClientFactory factory;
    private final ConcurrentHashMap<UUID, Connection> connections = new ConcurrentHashMap<>();

    public McpClientManager(McpClientFactory factory) {
        this.factory = factory == null ? new SdkMcpClientFactory() : factory;
    }

    /** 测试/管理端「测试连接」：新建独立连接执行握手并拉取工具，完成后关闭，不复用缓存。 */
    public McpDiscovery probe(McpService service) {
        McpProtocolClient client = factory.open(service);
        try {
            McpServerInfo info = client.initialize();
            List<McpToolDescriptor> tools = client.listTools();
            return new McpDiscovery(info, tools);
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException(safeMessage(e), e);
        } finally {
            client.close();
        }
    }

    public record McpDiscovery(McpServerInfo serverInfo, List<McpToolDescriptor> tools) { }

    public List<McpToolDescriptor> listTools(McpService service) throws Exception {
        Connection connection = connection(service);
        synchronized (connection.lock) {
            syncClient(connection, service);
            try {
                return connection.client.listTools();
            } catch (Exception e) {
                if (!sessionInvalid(e)) throw e;
                reset(connection, service);
                return connection.client.listTools();
            }
        }
    }

    public McpCallResult callTool(McpService service, String toolName, Map<String, Object> arguments) {
        long started = System.nanoTime();
        try {
            Connection connection = connection(service);
            synchronized (connection.lock) {
                syncClient(connection, service);
                try {
                    return withDuration(connection.client.callTool(toolName, arguments), started);
                } catch (Exception e) {
                    if (!sessionInvalid(e)) {
                        return McpCallResult.fail(uncertainError(e), elapsedMs(started));
                    }
                    reset(connection, service);
                    try {
                        return withDuration(connection.client.callTool(toolName, arguments), started);
                    } catch (Exception retryError) {
                        return McpCallResult.fail(uncertainError(retryError), elapsedMs(started));
                    }
                }
            }
        } catch (Exception e) {
            return McpCallResult.fail("连接外部 MCP 服务失败：" + safeMessage(e), elapsedMs(started));
        }
    }

    /** 管理端更新/删除服务或手动刷新后强制下次调用重建连接。 */
    public void evict(UUID serviceId) {
        if (serviceId == null) return;
        Connection connection = connections.remove(serviceId);
        if (connection == null) return;
        synchronized (connection.lock) {
            closeQuietly(connection.client);
            connection.client = null;
            connection.initialized = false;
            connection.fingerprint = "";
        }
    }

    private Connection connection(McpService service) {
        return connections.computeIfAbsent(service.id(), id -> new Connection());
    }

    private void syncClient(Connection connection, McpService service) throws Exception {
        String fingerprint = fingerprint(service);
        if (connection.client == null || !connection.fingerprint.equals(fingerprint)) {
            closeQuietly(connection.client);
            connection.client = null;
            connection.initialized = false;
            connection.fingerprint = fingerprint;
        }
        if (connection.client == null) {
            connection.client = factory.open(service);
        }
        if (!connection.initialized) {
            connection.client.initialize();
            connection.initialized = true;
        }
    }

    private void reset(Connection connection, McpService service) throws Exception {
        closeQuietly(connection.client);
        connection.client = factory.open(service);
        connection.client.initialize();
        connection.initialized = true;
        connection.fingerprint = fingerprint(service);
    }

    private static String fingerprint(McpService service) {
        return service.transport() + "|" + service.url() + "|" + service.authType() + "|"
                + service.authHeaderName() + "|" + service.authSecret() + "|" + service.timeoutMs()
                + "|" + service.retryCount();
    }

    /** 仅当连接/会话本身失效时允许一次重建重试；工具业务错误与超时不重试。 */
    static boolean sessionInvalid(Throwable error) {
        Throwable current = error;
        int depth = 0;
        while (current != null && depth++ < 8) {
            String message = current.getMessage();
            if (message != null) {
                String lower = message.toLowerCase(Locale.ROOT);
                if (lower.contains("invalid session") || lower.contains("no active connection")
                        || lower.contains("session not found") || lower.contains("session expired")
                        || lower.contains("unknown session")) {
                    return true;
                }
            }
            current = current.getCause();
        }
        return false;
    }

    private static McpCallResult withDuration(McpCallResult result, long startedNanos) {
        return new McpCallResult(result.success(), result.output(), result.error(), elapsedMs(startedNanos));
    }

    private static String uncertainError(Exception error) {
        String message = safeMessage(error);
        return "外部工具调用失败，执行结果不确定（远端可能已执行），请先核实远端状态再决定是否重试：" + message;
    }

    private static long elapsedMs(long startedNanos) {
        return Math.max(0L, (System.nanoTime() - startedNanos) / 1_000_000L);
    }

    private static String safeMessage(Throwable error) {
        String message = error == null ? "" : String.valueOf(error.getMessage());
        if (message.isBlank()) message = error == null ? "未知错误" : error.getClass().getSimpleName();
        return message.length() > 300 ? message.substring(0, 300) + "…" : message;
    }

    private static void closeQuietly(McpProtocolClient client) {
        if (client == null) return;
        try {
            client.close();
        } catch (Exception ignored) {
            // 忽略关闭失败
        }
    }

    @Override
    public void close() {
        for (UUID id : connections.keySet()) evict(id);
    }
}

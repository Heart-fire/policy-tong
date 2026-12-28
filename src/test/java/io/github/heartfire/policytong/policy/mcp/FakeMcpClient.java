package io.github.heartfire.policytong.policy.mcp;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** MCP 单测用伪协议客户端，可配置握手失败/会话失效/调用失败。 */
final class FakeMcpClient implements McpProtocolClient {
    final List<McpToolDescriptor> tools;
    final List<String> calls = new ArrayList<>();
    int initCount;
    int listCount;
    int closeCount;
    int failInitTimes;
    int failCallTimes;
    boolean sessionInvalidOnce;
    String reply = "ok";

    FakeMcpClient(List<McpToolDescriptor> tools) {
        this.tools = tools;
    }

    @Override public McpServerInfo initialize() {
        initCount++;
        if (failInitTimes > 0) {
            failInitTimes--;
            throw new IllegalStateException("connect timeout");
        }
        return new McpServerInfo("fake-mcp", "1.2", "服务端使用说明：仅处理示例任务", "2025-03-26");
    }

    @Override public List<McpToolDescriptor> listTools() {
        listCount++;
        return tools;
    }

    @Override public McpCallResult callTool(String toolName, Map<String, Object> arguments) {
        calls.add(toolName);
        if (sessionInvalidOnce) {
            sessionInvalidOnce = false;
            throw new IllegalStateException("Invalid session ID");
        }
        if (failCallTimes > 0) {
            failCallTimes--;
            throw new IllegalStateException("upstream error after execution");
        }
        return McpCallResult.ok(reply + ":" + toolName + ":" + arguments, 0L);
    }

    @Override public void close() {
        closeCount++;
    }
}

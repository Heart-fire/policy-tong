package io.github.heartfire.policytong.policy.mcp;

/** 创建尚未握手的 MCP 协议客户端；测试可替换为伪实现。 */
@FunctionalInterface
public interface McpClientFactory {
    McpProtocolClient open(McpService service);
}

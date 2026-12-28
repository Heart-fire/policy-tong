package io.github.heartfire.policytong.policy.agent;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.List;

/**
 * 可在执行成功后向后续轮次动态加载工具定义的 AgentTool（用于 MCP 工具按需懒加载）。
 * 引擎在收集工具结果时调用 toolsLoaded，把返回的工具并入当前运行的注册表，下一轮模型即可看到并直接调用。
 */
public interface DynamicToolProvider {
    List<AgentTool> toolsLoaded(ToolContext context, JsonNode arguments, ToolResult result);
}

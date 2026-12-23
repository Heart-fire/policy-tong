package io.github.heartfire.policytong.policy.agent;

import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.DefaultToolDefinition;
import org.springframework.ai.tool.definition.ToolDefinition;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 工具注册表：同名 first-wins，生成 function calling 定义；实际执行由 Agent 引擎手动控制。 */
public final class ToolRegistry {
    private final Map<String, AgentTool> tools = new LinkedHashMap<>();

    public ToolRegistry(List<AgentTool> tools) {
        if (tools == null) return;
        for (AgentTool tool : tools) {
            if (tool == null || tool.name() == null || tool.name().isBlank()) continue;
            this.tools.putIfAbsent(tool.name(), tool);
        }
    }

    public AgentTool get(String name) {
        return name == null ? null : tools.get(name);
    }

    public List<AgentTool> all() {
        return List.copyOf(tools.values());
    }

    public boolean isEmpty() {
        return tools.isEmpty();
    }

    public List<ToolCallback> callbacks() {
        var callbacks = new ArrayList<ToolCallback>();
        for (AgentTool tool : tools.values()) {
            ToolDefinition definition = DefaultToolDefinition.builder()
                    .name(tool.name())
                    .description(tool.description())
                    .inputSchema(tool.inputSchema())
                    .build();
            callbacks.add(new ToolCallback() {
                @Override
                public ToolDefinition getToolDefinition() {
                    return definition;
                }

                @Override
                public String call(String toolInput) {
                    // 关闭框架内置自动执行，由 PolicyAgentEngine 统一解析参数、执行、超时与记录事件。
                    throw new UnsupportedOperationException("工具由 PolicyAgentEngine 手动执行：" + definition.name());
                }
            });
        }
        return List.copyOf(callbacks);
    }
}

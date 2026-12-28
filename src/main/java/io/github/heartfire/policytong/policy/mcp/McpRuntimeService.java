package io.github.heartfire.policytong.policy.mcp;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Agent 运行时访问外部 MCP 服务的入口：只暴露已启用、目录可用、工具已启用的只读调用。 */
public final class McpRuntimeService {
    private final McpStore store;
    private final McpClientManager manager;
    private final boolean enabled;
    private final int maxOutputChars;

    public McpRuntimeService(McpStore store, McpClientManager manager, boolean enabled, int maxOutputChars) {
        this.store = store;
        this.manager = manager;
        this.enabled = enabled;
        this.maxOutputChars = Math.max(1_000, maxOutputChars);
    }

    public boolean enabled() {
        return enabled;
    }

    /** 当前可供 Agent 使用的服务（已启用且目录已同步、未过期）。 */
    public List<McpService> usableServices() {
        if (!enabled) return List.of();
        return store.listAll().stream().filter(McpService::catalogUsable).toList();
    }

    public Map<String, McpToolSetting> toolSettings(UUID serviceId) {
        Map<String, McpToolSetting> map = new LinkedHashMap<>();
        for (McpToolSetting setting : store.listToolSettings(serviceId)) map.put(setting.toolName(), setting);
        return map;
    }

    public boolean toolAvailable(McpService service, McpToolDescriptor tool) {
        if (service == null || tool == null || !service.catalogUsable()) return false;
        McpToolSetting setting = toolSettings(service.id()).get(tool.name());
        if (setting == null) return true;
        return setting.enabled() && !setting.requireApproval();
    }

    public McpCallResult call(UUID serviceId, String toolName, Map<String, Object> arguments, String actor) {
        long started = System.nanoTime();
        if (!enabled) return failWithoutLog(serviceId, toolName, actor, "外部 MCP 工具未启用", started);
        if (serviceId == null) return failWithoutLog(null, toolName, actor, "缺少 MCP 服务标识", started);
        McpService service = store.findById(serviceId).orElse(null);
        if (service == null) return failWithoutLog(serviceId, toolName, actor, "MCP 服务不存在", started);
        if (!service.enabled()) return failWithoutLog(serviceId, toolName, actor, "MCP 服务已停用", started);
        if (service.stale() || service.toolsFetchedAt() == null) {
            return failWithoutLog(serviceId, toolName, actor, "MCP 服务目录已过期，请管理员重新同步工具", started);
        }
        boolean inCatalog = service.tools().stream().anyMatch(tool -> tool.name().equals(toolName));
        if (!inCatalog) return failWithoutLog(serviceId, toolName, actor, "工具不在已同步目录中：" + toolName, started);
        McpToolSetting setting = toolSettings(serviceId).get(toolName);
        if (setting != null && !setting.enabled()) {
            return failWithoutLog(serviceId, toolName, actor, "工具已被停用：" + toolName, started);
        }
        if (setting != null && setting.requireApproval()) {
            return failWithoutLog(serviceId, toolName, actor, "工具需要人工审批，当前不能由 Agent 自动调用：" + toolName, started);
        }
        McpCallResult result;
        try {
            result = manager.callTool(service, toolName, arguments == null ? Map.of() : arguments);
        } catch (RuntimeException e) {
            String message = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            result = new McpCallResult(false, "", "外部 MCP 调用异常：" + message, elapsed(started));
        }
        String output = result.output();
        if (output.length() > maxOutputChars) {
            output = output.substring(0, maxOutputChars) + "\n…（外部工具输出过长，已截断）";
        }
        McpCallResult capped = new McpCallResult(result.success(), output, result.error(), elapsed(started));
        store.insertCallLog(serviceId, toolName, capped.success(), capped.durationMs(), capped.error(), actor);
        return capped;
    }

    private McpCallResult failWithoutLog(UUID serviceId, String toolName, String actor, String message, long started) {
        long duration = elapsed(started);
        if (serviceId != null) store.insertCallLog(serviceId, toolName, false, duration, message, actor);
        return McpCallResult.fail(message, duration);
    }

    private static long elapsed(long startedNanos) {
        return Math.max(0L, (System.nanoTime() - startedNanos) / 1_000_000L);
    }
}

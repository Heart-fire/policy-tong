package io.github.heartfire.policytong.policy.mcp;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/** MCP 单测用的内存存储。 */
final class InMemoryStore implements McpStore {
    final Map<UUID, McpService> services = new LinkedHashMap<>();
    final Map<String, McpToolSetting> settings = new LinkedHashMap<>();
    final List<Map<String, Object>> logs = new ArrayList<>();
    private long logSeq;

    @Override public List<McpService> listAll() { return List.copyOf(services.values()); }

    @Override public Optional<McpService> findById(UUID id) { return Optional.ofNullable(services.get(id)); }

    @Override public Optional<McpService> findByName(String name) {
        return services.values().stream().filter(s -> s.name().equals(name)).findFirst();
    }

    @Override public McpService insert(McpService service) {
        if (findByName(service.name()).isPresent()) throw McpException.conflict("服务名称已存在");
        services.put(service.id(), service);
        return service;
    }

    @Override public McpService updateConfig(McpService service) {
        if (!services.containsKey(service.id())) throw McpException.notFound("MCP 服务不存在");
        services.put(service.id(), service);
        return service;
    }

    @Override public void delete(UUID id) {
        if (services.remove(id) == null) throw McpException.notFound("MCP 服务不存在");
        settings.keySet().removeIf(key -> key.startsWith(id + "/"));
    }

    @Override public void saveCatalog(UUID id, List<McpToolDescriptor> tools, String serverInfoJson,
                                      OffsetDateTime fetchedAt, String usageInstructions, String description) {
        McpService s = services.get(id);
        if (s == null) throw McpException.notFound("MCP 服务不存在");
        services.put(id, new McpService(s.id(), s.name(), description, s.transport(), s.url(), s.authType(),
                s.authHeaderName(), s.authSecret(), s.timeoutMs(), s.retryCount(), s.enabled(), usageInstructions,
                tools, serverInfoJson, fetchedAt, false, "", s.createdBy(), s.createdAt(), OffsetDateTime.now(ZoneOffset.UTC)));
    }

    @Override public void markCatalogError(UUID id, String error, boolean stale) {
        McpService s = services.get(id);
        if (s == null) return;
        services.put(id, new McpService(s.id(), s.name(), s.description(), s.transport(), s.url(), s.authType(),
                s.authHeaderName(), s.authSecret(), s.timeoutMs(), s.retryCount(), s.enabled(), s.usageInstructions(),
                s.tools(), s.serverInfoJson(), s.toolsFetchedAt(), stale, error, s.createdBy(), s.createdAt(),
                OffsetDateTime.now(ZoneOffset.UTC)));
    }

    @Override public void updateStale(UUID id, boolean stale, String error) { markCatalogError(id, error, stale); }

    @Override public void updateUsageInstructions(UUID id, String usageInstructions) {
        McpService s = services.get(id);
        if (s == null) throw McpException.notFound("MCP 服务不存在");
        services.put(id, new McpService(s.id(), s.name(), s.description(), s.transport(), s.url(), s.authType(),
                s.authHeaderName(), s.authSecret(), s.timeoutMs(), s.retryCount(), s.enabled(), usageInstructions,
                s.tools(), s.serverInfoJson(), s.toolsFetchedAt(), s.stale(), s.lastError(), s.createdBy(),
                s.createdAt(), OffsetDateTime.now(ZoneOffset.UTC)));
    }

    @Override public List<McpToolSetting> listToolSettings(UUID serviceId) {
        return settings.values().stream().filter(s -> s.serviceId().equals(serviceId)).toList();
    }

    @Override public List<McpToolSetting> listAllToolSettings() { return List.copyOf(settings.values()); }

    @Override public void upsertToolSetting(UUID serviceId, String toolName, boolean enabled, boolean requireApproval) {
        if (!services.containsKey(serviceId)) throw McpException.notFound("MCP 服务不存在");
        settings.put(serviceId + "/" + toolName, new McpToolSetting(serviceId, toolName, enabled, requireApproval,
                OffsetDateTime.now(ZoneOffset.UTC)));
    }

    @Override public void insertCallLog(UUID serviceId, String toolName, boolean success, long durationMs,
                                        String error, String calledBy) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("id", ++logSeq);
        row.put("serviceId", serviceId);
        row.put("toolName", toolName);
        row.put("success", success);
        row.put("durationMs", durationMs);
        row.put("error", error);
        row.put("calledBy", calledBy);
        logs.add(row);
    }

    @Override public List<Map<String, Object>> recentCallLogs(UUID serviceId, int limit) {
        List<Map<String, Object>> filtered = new ArrayList<>();
        for (int i = logs.size() - 1; i >= 0 && filtered.size() < limit; i--) {
            Map<String, Object> row = logs.get(i);
            if (serviceId == null || serviceId.equals(row.get("serviceId"))) filtered.add(row);
        }
        return List.copyOf(filtered);
    }
}

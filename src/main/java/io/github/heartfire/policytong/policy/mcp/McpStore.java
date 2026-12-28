package io.github.heartfire.policytong.policy.mcp;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/** MCP 服务、工具设置与调用审计的持久化契约；便于无数据库单元测试。 */
public interface McpStore {
    List<McpService> listAll();

    Optional<McpService> findById(UUID id);

    Optional<McpService> findByName(String name);

    McpService insert(McpService service);

    McpService updateConfig(McpService service);

    void delete(UUID id);

    /** 完整拉取工具目录成功后原子覆盖快照。 */
    void saveCatalog(UUID id, List<McpToolDescriptor> tools, String serverInfoJson, OffsetDateTime fetchedAt,
                     String usageInstructions, String description);

    /** 拉取失败时保留旧快照，只记录错误与过期状态。 */
    void markCatalogError(UUID id, String error, boolean stale);

    void updateStale(UUID id, boolean stale, String error);

    void updateUsageInstructions(UUID id, String usageInstructions);

    List<McpToolSetting> listToolSettings(UUID serviceId);

    List<McpToolSetting> listAllToolSettings();

    void upsertToolSetting(UUID serviceId, String toolName, boolean enabled, boolean requireApproval);

    void insertCallLog(UUID serviceId, String toolName, boolean success, long durationMs, String error, String calledBy);

    List<Map<String, Object>> recentCallLogs(UUID serviceId, int limit);
}

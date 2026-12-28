package io.github.heartfire.policytong.policy.mcp;

import java.time.OffsetDateTime;
import java.util.UUID;

/** 工具粒度设置：是否启用、调用是否需要人工审批；与目录快照分离。 */
public record McpToolSetting(UUID serviceId, String toolName, boolean enabled, boolean requireApproval,
                             OffsetDateTime updatedAt) {
}

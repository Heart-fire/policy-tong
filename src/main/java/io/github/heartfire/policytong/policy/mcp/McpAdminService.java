package io.github.heartfire.policytong.policy.mcp;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;

/** 管理后台：外部 MCP 服务配置、连接测试、工具目录同步、工具启停/审批与调用审计。 */
public final class McpAdminService {
    private static final Pattern HEADER_NAME = Pattern.compile("^[A-Za-z0-9!#$%&'*+.^_`|~-]{1,80}$");

    private final McpStore store;
    private final McpClientManager manager;
    private final McpUrlValidator urlValidator;

    public McpAdminService(McpStore store, McpClientManager manager, McpUrlValidator urlValidator) {
        if (store == null) throw new IllegalArgumentException("store 不能为空");
        if (manager == null) throw new IllegalArgumentException("manager 不能为空");
        if (urlValidator == null) throw new IllegalArgumentException("urlValidator 不能为空");
        this.store = store;
        this.manager = manager;
        this.urlValidator = urlValidator;
    }

    public List<Map<String, Object>> list() {
        List<McpToolSetting> settings = store.listAllToolSettings();
        Map<UUID, Map<String, McpToolSetting>> grouped = new LinkedHashMap<>();
        for (McpToolSetting setting : settings) {
            grouped.computeIfAbsent(setting.serviceId(), id -> new LinkedHashMap<>()).put(setting.toolName(), setting);
        }
        List<Map<String, Object>> result = new ArrayList<>();
        for (McpService service : store.listAll()) {
            result.add(view(service, grouped.getOrDefault(service.id(), Map.of())));
        }
        return result;
    }

    public Map<String, Object> get(UUID id) {
        McpService service = require(id);
        return view(service, settingsByTool(id));
    }

    public Map<String, Object> create(McpServiceCommand command, String actor) {
        McpService draft = normalize(null, command, actor);
        McpService created = store.insert(draft);
        return view(created, Map.of());
    }

    public Map<String, Object> update(UUID id, McpServiceCommand command, String actor) {
        McpService existing = require(id);
        McpService next = normalize(existing, command, actor);
        boolean connectionChanged = connectionChanged(existing, next);
        McpService saved;
        if (connectionChanged) {
            manager.evict(id);
            McpService marked = new McpService(next.id(), next.name(), next.description(), next.transport(),
                    next.url(), next.authType(), next.authHeaderName(), next.authSecret(), next.timeoutMs(),
                    next.retryCount(), next.enabled(), next.usageInstructions(), existing.tools(),
                    existing.serverInfoJson(), existing.toolsFetchedAt(), true,
                    "连接配置已变更，请重新同步工具目录", existing.createdBy(), existing.createdAt(),
                    OffsetDateTime.now(ZoneOffset.UTC));
            saved = store.updateConfig(marked);
        } else {
            saved = store.updateConfig(next);
        }
        return view(saved, settingsByTool(id));
    }

    public void delete(UUID id) {
        require(id);
        manager.evict(id);
        store.delete(id);
    }

    /** 仅测试连接与拉取工具，不写快照。 */
    public Map<String, Object> testConnection(UUID id) {
        McpService service = require(id);
        McpClientManager.McpDiscovery discovery = probe(service);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("ok", true);
        result.put("serverInfo", serverInfoView(discovery.serverInfo()));
        result.put("toolCount", discovery.tools().size());
        result.put("tools", discovery.tools().stream().map(McpAdminService::toolView).toList());
        return result;
    }

    /** 同步工具目录：成功原子覆盖快照；失败保留旧快照并标记错误。 */
    public Map<String, Object> refresh(UUID id) {
        McpService service = require(id);
        McpClientManager.McpDiscovery discovery;
        try {
            discovery = probe(service);
        } catch (RuntimeException e) {
            // 刷新失败保留旧快照与既有 stale 状态（未同步过的服务仍为 stale），仅记录错误
            store.markCatalogError(id, "同步工具目录失败：" + safeMessage(e), service.stale());
            throw new McpException(502, "MCP_SYNC_FAILED", "同步工具目录失败：" + safeMessage(e));
        }
        String usage = service.usageInstructions().isBlank()
                ? safeText(discovery.serverInfo().instructions(), 2000) : service.usageInstructions();
        String description = service.description().isBlank()
                ? safeText(discovery.serverInfo().name(), 200) : service.description();
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        store.saveCatalog(id, discovery.tools(), discovery.serverInfo().toJson(), now, usage, description);
        manager.evict(id);
        McpService saved = require(id);
        return view(saved, settingsByTool(id));
    }

    public void updateUsageInstructions(UUID id, String usageInstructions) {
        require(id);
        String text = usageInstructions == null ? "" : usageInstructions.trim();
        if (text.length() > 4000) throw McpException.badRequest("使用说明过长（最多 4000 字）");
        store.updateUsageInstructions(id, text);
    }

    public Map<String, Object> setToolSetting(UUID id, String toolName, Boolean enabled, Boolean requireApproval) {
        McpService service = require(id);
        String name = toolName == null ? "" : toolName.trim();
        boolean exists = service.tools().stream().anyMatch(tool -> tool.name().equals(name));
        if (!exists) throw McpException.badRequest("工具不在目录中，请先同步工具目录：" + name);
        Map<String, McpToolSetting> current = settingsByTool(id);
        McpToolSetting previous = current.get(name);
        boolean nextEnabled = enabled == null ? previous == null || previous.enabled() : enabled;
        boolean nextApproval = requireApproval == null ? previous != null && previous.requireApproval() : requireApproval;
        store.upsertToolSetting(id, name, nextEnabled, nextApproval);
        return view(require(id), settingsByTool(id));
    }

    public List<Map<String, Object>> callLogs(UUID serviceId, int limit) {
        if (serviceId != null) require(serviceId);
        return store.recentCallLogs(serviceId, limit);
    }

    private McpClientManager.McpDiscovery probe(McpService service) {
        try {
            return manager.probe(service);
        } catch (RuntimeException e) {
            throw e;
        }
    }

    private Map<String, McpToolSetting> settingsByTool(UUID id) {
        Map<String, McpToolSetting> map = new LinkedHashMap<>();
        for (McpToolSetting setting : store.listToolSettings(id)) map.put(setting.toolName(), setting);
        return map;
    }

    private McpService require(UUID id) {
        return store.findById(id).orElseThrow(() -> McpException.notFound("MCP 服务不存在：" + id));
    }

    private McpService normalize(McpService existing, McpServiceCommand cmd, String actor) {
        if (cmd == null) throw McpException.badRequest("请求体不能为空");
        String name = trim(cmd.name());
        if (name.isEmpty() || name.length() > 80) throw McpException.badRequest("服务名称不能为空且不超过 80 字");
        String description = trim(cmd.description());
        if (description.length() > 500) throw McpException.badRequest("描述不超过 500 字");
        String usage = cmd.usageInstructions() == null
                ? existing == null ? "" : existing.usageInstructions() : trim(cmd.usageInstructions());
        if (usage.length() > 4000) throw McpException.badRequest("使用说明不超过 4000 字");

        McpTransportType transport;
        try {
            transport = McpTransportType.parse(cmd.transport());
        } catch (IllegalArgumentException e) {
            throw McpException.badRequest(e.getMessage());
        }
        String rawUrl = trim(cmd.url());
        // 编辑页回显的是脱敏 URL（query 参数为 ***）；未改 URL 时沿用已保存的真实 URL
        if (existing != null && rawUrl.contains("***") && maskUrl(existing.url()).equals(rawUrl)) {
            rawUrl = existing.url();
        }
        try {
            urlValidator.validate(rawUrl);
        } catch (IllegalArgumentException e) {
            throw McpException.badRequest(e.getMessage());
        }

        McpAuthType authType;
        try {
            authType = McpAuthType.parse(cmd.authType());
        } catch (IllegalArgumentException e) {
            throw McpException.badRequest(e.getMessage());
        }
        String headerName = trim(cmd.authHeaderName());
        String secret = cmd.authSecret() == null ? "" : cmd.authSecret().trim();
        if (existing != null && secret.isEmpty() && authType == existing.authType()) {
            secret = existing.authSecret();
        }
        if (authType == McpAuthType.HEADER) {
            if (headerName.isEmpty()) headerName = "X-API-Key";
            if (!HEADER_NAME.matcher(headerName).matches()) throw McpException.badRequest("自定义请求头名称不合法");
            if (secret.isEmpty()) throw McpException.badRequest("自定义 Header 认证需要填写凭据");
            if (secret.contains("\r") || secret.contains("\n")) throw McpException.badRequest("凭据不能包含换行");
        } else if (authType == McpAuthType.BEARER) {
            if (secret.isEmpty()) throw McpException.badRequest("Bearer 认证需要填写令牌");
            if (secret.contains("\r") || secret.contains("\n")) throw McpException.badRequest("令牌不能包含换行");
            headerName = "Authorization";
        } else {
            headerName = "";
            secret = "";
        }

        int timeoutMs = cmd.timeoutMs() == null ? existing == null ? 15_000 : existing.timeoutMs() : cmd.timeoutMs();
        if (timeoutMs < 1_000 || timeoutMs > 120_000) throw McpException.badRequest("超时时间需在 1000–120000 毫秒之间");
        int retryCount = cmd.retryCount() == null ? existing == null ? 0 : existing.retryCount() : cmd.retryCount();
        if (retryCount < 0 || retryCount > 3) throw McpException.badRequest("重试次数需在 0–3 之间");
        boolean enabled = cmd.enabled() == null ? existing == null || existing.enabled() : cmd.enabled();

        if (existing == null) {
            return new McpService(UUID.randomUUID(), name, description, transport, rawUrl, authType, headerName,
                    secret, timeoutMs, retryCount, enabled, usage, List.of(), "", null, true, "",
                    actor == null ? "" : actor, OffsetDateTime.now(ZoneOffset.UTC), OffsetDateTime.now(ZoneOffset.UTC));
        }
        return new McpService(existing.id(), name, description, transport, rawUrl, authType, headerName, secret,
                timeoutMs, retryCount, enabled, usage, existing.tools(), existing.serverInfoJson(),
                existing.toolsFetchedAt(), existing.stale(), existing.lastError(), existing.createdBy(),
                existing.createdAt(), OffsetDateTime.now(ZoneOffset.UTC));
    }

    /** 管理接口输出前隐藏 URL 查询参数值（如高德 MCP 的 ?key=）；数据库内仍保存完整 URL 供运行时调用。 */
    static String maskUrl(String url) {
        if (url == null) return "";
        int query = url.indexOf('?');
        if (query < 0) return url;
        String prefix = url.substring(0, query + 1);
        String rest = url.substring(query + 1);
        String fragment = "";
        int hash = rest.indexOf('#');
        if (hash >= 0) {
            fragment = rest.substring(hash);
            rest = rest.substring(0, hash);
        }
        StringBuilder masked = new StringBuilder(prefix);
        String[] pairs = rest.split("&");
        for (int i = 0; i < pairs.length; i++) {
            if (i > 0) masked.append('&');
            String pair = pairs[i];
            int eq = pair.indexOf('=');
            masked.append(eq >= 0 ? pair.substring(0, eq + 1) + "***" : pair);
        }
        return masked.append(fragment).toString();
    }

    private static boolean connectionChanged(McpService a, McpService b) {
        return a.transport() != b.transport() || !a.url().equals(b.url()) || a.authType() != b.authType()
                || !a.authHeaderName().equals(b.authHeaderName()) || !a.authSecret().equals(b.authSecret())
                || a.timeoutMs() != b.timeoutMs() || a.retryCount() != b.retryCount();
    }

    private static Map<String, Object> view(McpService service, Map<String, McpToolSetting> settings) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("id", service.id().toString());
        map.put("name", service.name());
        map.put("description", service.description());
        map.put("transport", service.transport().name());
        map.put("url", maskUrl(service.url()));
        map.put("authType", service.authType().name());
        map.put("authHeaderName", service.authHeaderName());
        map.put("hasSecret", service.hasSecret());
        map.put("timeoutMs", service.timeoutMs());
        map.put("retryCount", service.retryCount());
        map.put("enabled", service.enabled());
        map.put("usageInstructions", service.usageInstructions());
        map.put("catalogUsable", service.catalogUsable());
        map.put("stale", service.stale());
        map.put("lastError", service.lastError());
        map.put("toolsFetchedAt", service.toolsFetchedAt() == null ? null : service.toolsFetchedAt().toString());
        map.put("serverInfo", parseJsonObject(service.serverInfoJson()));
        map.put("createdBy", service.createdBy());
        map.put("createdAt", service.createdAt() == null ? null : service.createdAt().toString());
        map.put("updatedAt", service.updatedAt() == null ? null : service.updatedAt().toString());
        List<Map<String, Object>> tools = new ArrayList<>();
        for (McpToolDescriptor tool : service.tools()) {
            Map<String, Object> row = toolView(tool);
            McpToolSetting setting = settings.get(tool.name());
            row.put("enabled", setting == null || setting.enabled());
            row.put("requireApproval", setting != null && setting.requireApproval());
            tools.add(row);
        }
        map.put("tools", tools);
        return map;
    }

    private static Map<String, Object> toolView(McpToolDescriptor tool) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("name", tool.name());
        row.put("title", tool.title());
        row.put("description", tool.description());
        row.put("inputSchema", tool.inputSchema());
        return row;
    }

    private static Map<String, Object> serverInfoView(McpServerInfo info) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("name", info.name());
        map.put("version", info.version());
        map.put("protocolVersion", info.protocolVersion());
        map.put("instructions", info.instructions());
        return map;
    }

    private static Map<String, Object> parseJsonObject(String json) {
        if (json == null || json.isBlank()) return Map.of();
        try {
            var node = io.github.heartfire.policytong.policy.document.CorpusFiles.JSON.readTree(json);
            if (node == null || !node.isObject()) return Map.of();
            @SuppressWarnings("unchecked")
            Map<String, Object> map = io.github.heartfire.policytong.policy.document.CorpusFiles.JSON
                    .convertValue(node, LinkedHashMap.class);
            return map;
        } catch (Exception e) {
            return Map.of();
        }
    }

    private static String trim(String value) {
        return value == null ? "" : value.trim();
    }

    private static String safeText(String value, int max) {
        String text = value == null ? "" : value.trim();
        return text.length() <= max ? text : text.substring(0, max) + "…";
    }

    private static String safeMessage(Throwable error) {
        String message = error == null ? "" : String.valueOf(error.getMessage());
        if (message.isBlank()) message = error == null ? "未知错误" : error.getClass().getSimpleName();
        return message.length() > 300 ? message.substring(0, 300) + "…" : message;
    }
}

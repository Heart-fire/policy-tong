package io.github.heartfire.policytong.policy.mcp;

import io.github.heartfire.policytong.policy.document.CorpusFiles;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class McpManagementFlowTest {
    static final List<McpToolDescriptor> TOOLS = List.of(
            new McpToolDescriptor("search_poi", "搜索地点", "按关键词搜索地点",
                    Map.of("type", "object", "properties", Map.of("query", Map.of("type", "string")),
                            "required", List.of("query"))),
            new McpToolDescriptor("delete_poi", "删除地点", "删除一个收藏地点",
                    Map.of("type", "object", "properties", Map.of())));

    private static McpServiceCommand command(String url) {
        return new McpServiceCommand("demo", "演示服务", "STREAMABLE_HTTP", url, "BEARER", "", "top-secret",
                8000, 0, true, "仅用于查询地点");
    }

    @Test void createRefreshToolSettingsAndGatewaySelection() throws Exception {
        var store = new InMemoryStore();
        var clients = new ArrayList<FakeMcpClient>();
        McpClientFactory factory = service -> {
            var client = new FakeMcpClient(TOOLS);
            clients.add(client);
            return client;
        };
        var manager = new McpClientManager(factory);
        var admin = new McpAdminService(store, manager, new McpUrlValidator(true));
        var runtime = new McpRuntimeService(store, manager, true, 4000);
        var gateway = new McpLoadToolsTool(runtime, 1);

        var created = admin.create(command("http://127.0.0.1:9000/mcp"), "admin");
        UUID id = UUID.fromString(String.valueOf(created.get("id")));
        assertFalse(created.toString().contains("top-secret"), "管理接口返回值不得包含凭据原文");
        assertEquals(true, created.get("hasSecret"));
        assertEquals(false, created.get("catalogUsable"));
        assertEquals(true, created.get("stale"));
        assertTrue(runtime.usableServices().isEmpty());

        var refreshed = admin.refresh(id);
        assertEquals(2, ((List<?>) refreshed.get("tools")).size());
        assertEquals(true, refreshed.get("catalogUsable"));
        assertEquals("仅用于查询地点", refreshed.get("usageInstructions"), "人工使用说明不被刷新覆盖");
        assertTrue(clients.stream().allMatch(client -> client.closeCount >= 1), "探活连接用后即关");

        admin.setToolSetting(id, "delete_poi", false, null);
        admin.setToolSetting(id, "search_poi", null, true);
        admin.refresh(id);
        var view = admin.get(id);
        @SuppressWarnings("unchecked")
        var tools = (List<Map<String, Object>>) view.get("tools");
        Map<String, Object> deleted = tools.stream().filter(t -> "delete_poi".equals(t.get("name"))).findFirst().orElseThrow();
        assertEquals(false, deleted.get("enabled"), "刷新目录不得覆盖工具停用设置");
        Map<String, Object> search = tools.stream().filter(t -> "search_poi".equals(t.get("name"))).findFirst().orElseThrow();
        assertEquals(true, search.get("requireApproval"));

        // 需要人工审批的工具不加载
        var approvalBlocked = gateway.select(CorpusFiles.JSON.readTree(
                "{\"service\":\"demo\",\"tools\":[\"search_poi\"]}"));
        assertFalse(approvalBlocked.error().isEmpty());
        var disabledBlocked = gateway.select(CorpusFiles.JSON.readTree(
                "{\"service\":\"demo\",\"tools\":[\"delete_poi\"]}"));
        assertFalse(disabledBlocked.error().isEmpty());

        // 恢复普通可用状态后走懒加载与调用
        admin.setToolSetting(id, "search_poi", true, false);
        admin.setToolSetting(id, "delete_poi", false, false);
        var selection = gateway.select(CorpusFiles.JSON.readTree("{\"service\":\"demo\",\"query\":\"地点\"}"));
        assertEquals(1, selection.selected().size());
        assertEquals("mcp_demo_search_poi", selection.selected().getFirst().exposedName());
        var loadResult = gateway.execute(null, CorpusFiles.JSON.readTree("{\"service\":\"demo\",\"query\":\"地点\"}"));
        assertTrue(loadResult.success());
        assertTrue(loadResult.output().contains("mcp_demo_search_poi"));

        var call = runtime.call(id, "search_poi", Map.of("query", "北京"), "test");
        assertTrue(call.success(), call.error());
        assertTrue(call.output().contains("search_poi"));
        assertEquals(1, store.logs.size());
        var blocked = runtime.call(id, "delete_poi", Map.of(), "test");
        assertFalse(blocked.success());
        assertTrue(blocked.error().contains("停用"));
    }

    @Test void configChangeMarksCatalogStaleAndSyncFailureKeepsOldSnapshot() {
        var store = new InMemoryStore();
        var clients = new ArrayList<FakeMcpClient>();
        var failNextProbe = new boolean[]{false};
        McpClientFactory factory = service -> {
            var client = new FakeMcpClient(TOOLS);
            if (failNextProbe[0]) {
                client.failInitTimes = 1;
                failNextProbe[0] = false;
            }
            clients.add(client);
            return client;
        };
        var manager = new McpClientManager(factory);
        var admin = new McpAdminService(store, manager, new McpUrlValidator(true));
        var runtime = new McpRuntimeService(store, manager, true, 4000);
        UUID id = UUID.fromString(String.valueOf(admin.create(command("http://127.0.0.1:9000/mcp"), "admin").get("id")));
        admin.refresh(id);
        assertTrue(runtime.call(id, "search_poi", Map.of("query", "x"), "test").success());

        // 同步失败：保留旧快照，标记错误
        failNextProbe[0] = true;
        var error = assertThrows(McpException.class, () -> admin.refresh(id));
        assertEquals(502, error.status());
        var failedView = admin.get(id);
        assertEquals(2, ((List<?>) failedView.get("tools")).size(), "同步失败不得清空旧工具快照");
        assertEquals(false, failedView.get("stale"), "已同步的有效目录不因一次刷新失败被标记过期");
        assertTrue(String.valueOf(failedView.get("lastError")).contains("同步工具目录失败"));

        // 改 URL 视为连接变更：旧目录过期，运行时拒绝且不泄露原凭据
        var updated = admin.update(id, new McpServiceCommand("demo", "演示服务", "STREAMABLE_HTTP",
                "http://127.0.0.1:9001/mcp", "BEARER", "", "", 8000, 0, true, "仅用于查询地点"), "admin");
        assertEquals(true, updated.get("stale"));
        assertEquals(true, updated.get("hasSecret"), "凭据留空时沿用旧凭据");
        var blocked = runtime.call(id, "search_poi", Map.of("query", "x"), "test");
        assertFalse(blocked.success());
        assertTrue(blocked.error().contains("过期"));
    }

    @Test void rejectsStdioInsecureUrlAndMissingCredential() {
        var store = new InMemoryStore();
        var admin = new McpAdminService(store, new McpClientManager(service -> new FakeMcpClient(TOOLS)),
                new McpUrlValidator(false));
        assertThrows(McpException.class, () -> admin.create(new McpServiceCommand("x", "", "STDIO",
                "http://93.184.216.34/mcp", "NONE", "", "", 8000, 0, true, ""), "admin"));
        assertThrows(McpException.class, () -> admin.create(new McpServiceCommand("x", "", "STREAMABLE_HTTP",
                "http://169.254.169.254/mcp", "NONE", "", "", 8000, 0, true, ""), "admin"));
        assertThrows(McpException.class, () -> admin.create(new McpServiceCommand("x", "", "STREAMABLE_HTTP",
                "http://93.184.216.34/mcp", "BEARER", "", "", 8000, 0, true, ""), "admin"));
        assertThrows(McpException.class, () -> admin.create(new McpServiceCommand("x", "", "STREAMABLE_HTTP",
                "http://93.184.216.34/mcp", "HEADER", "Bad Header", "v", 8000, 0, true, ""), "admin"));
    }

    @Test void masksUrlQueryParametersAndKeepsRealUrlWhenEditingMaskedValue() {
        assertEquals("https://mcp.amap.com/mcp?key=***", McpAdminService.maskUrl("https://mcp.amap.com/mcp?key=abc123"));
        assertEquals("https://x.example.com/mcp", McpAdminService.maskUrl("https://x.example.com/mcp"));
        assertEquals("https://x.example.com/mcp?a=***&b=***#frag",
                McpAdminService.maskUrl("https://x.example.com/mcp?a=1&b=2#frag"));

        var store = new InMemoryStore();
        var manager = new McpClientManager(service -> new FakeMcpClient(TOOLS));
        var admin = new McpAdminService(store, manager, new McpUrlValidator(true));
        var created = admin.create(new McpServiceCommand("amap", "", "STREAMABLE_HTTP",
                "http://127.0.0.1:9000/mcp?key=top-secret", "NONE", "", "", 8000, 0, true, ""), "admin");
        UUID id = UUID.fromString(String.valueOf(created.get("id")));
        assertEquals("http://127.0.0.1:9000/mcp?key=***", created.get("url"));
        assertFalse(created.toString().contains("top-secret"));
        assertEquals("http://127.0.0.1:9000/mcp?key=top-secret", store.findById(id).orElseThrow().url());

        // 前端原样提交脱敏 URL：视为未改连接，不标 stale 且保留真实 URL
        admin.refresh(id);
        var updated = admin.update(id, new McpServiceCommand("amap", "改名", "STREAMABLE_HTTP",
                "http://127.0.0.1:9000/mcp?key=***", "NONE", "", "", 8000, 0, true, "说明"), "admin");
        McpService saved = store.findById(id).orElseThrow();
        assertEquals("http://127.0.0.1:9000/mcp?key=top-secret", saved.url());
        assertEquals(false, updated.get("stale"), "仅改描述和说明不应使目录过期");
        assertEquals("说明", saved.usageInstructions());
    }

    @Test void sessionInvalidSelfHealsOnceButOrdinaryFailureIsNotRetried() {
        var store = new InMemoryStore();
        var clients = new ArrayList<FakeMcpClient>();
        McpClientFactory factory = service -> {
            var client = new FakeMcpClient(TOOLS);
            clients.add(client);
            return client;
        };
        var manager = new McpClientManager(factory);
        var admin = new McpAdminService(store, manager, new McpUrlValidator(true));
        UUID id = UUID.fromString(String.valueOf(admin.create(command("http://127.0.0.1:9000/mcp"), "admin").get("id")));
        admin.refresh(id);
        McpService service = store.findById(id).orElseThrow();

        // 首次调用：新建连接 + 握手
        assertTrue(manager.callTool(service, "search_poi", Map.of("query", "a")).success());
        int createdAfterFirst = clients.size();
        // 正常复用同一连接
        assertTrue(manager.callTool(service, "search_poi", Map.of("query", "b")).success());
        assertEquals(createdAfterFirst, clients.size(), "已建立的连接应缓存复用");

        // 会话失效：断开重建并重试一次
        clients.getLast().sessionInvalidOnce = true;
        var healed = manager.callTool(service, "search_poi", Map.of("query", "c"));
        assertTrue(healed.success(), healed.error());
        assertEquals(createdAfterFirst + 1, clients.size(), "会话失效应重建连接一次");
        assertTrue(clients.getLast().calls.contains("search_poi"));

        // 普通失败（远端可能已执行）不自动重试
        clients.getLast().failCallTimes = 1;
        int callsBefore = clients.getLast().calls.size();
        var failed = manager.callTool(service, "search_poi", Map.of("query", "d"));
        assertFalse(failed.success());
        assertTrue(failed.error().contains("执行结果不确定"));
        assertEquals(callsBefore + 1, clients.getLast().calls.size(), "不确定是否执行的调用不得自动重试");
    }
}

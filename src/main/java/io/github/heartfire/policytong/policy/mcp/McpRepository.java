package io.github.heartfire.policytong.policy.mcp;

import io.github.heartfire.policytong.policy.document.CorpusFiles;
import io.github.heartfire.policytong.policy.ingestion.IngestTaskRepository.Connections;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/** 外部 MCP 服务管理持久层（policy_mcp schema）；建表按既有迁移方式惰性执行。 */
public final class McpRepository implements McpStore {
    private static final String[] MIGRATIONS = {
            "/db/policy-mcp/V001__create_mcp.sql"
    };
    private static final String SELECT_COLUMNS = """
            id,name,description,transport,url,auth_type,auth_header_name,auth_secret,timeout_ms,retry_count,
            enabled,usage_instructions,tools_json,server_info_json,tools_fetched_at,stale,last_error,
            created_by,created_at,updated_at
            """;

    private final Connections connections;
    private volatile boolean schemaReady;

    public McpRepository(Connections connections) {
        this.connections = connections;
    }

    private void ensureSchema() {
        if (schemaReady) return;
        synchronized (this) {
            if (schemaReady) return;
            try {
                initializeSchema();
                schemaReady = true;
            } catch (SQLException | IOException e) {
                throw McpException.unavailable("MCP 管理存储暂时不可用：" + e.getMessage());
            }
        }
    }

    /** 显式执行迁移；已执行脚本校验 checksum，禁止修改历史脚本。 */
    public void initializeSchema() throws SQLException, IOException {
        for (int i = 0; i < MIGRATIONS.length; i++) {
            applyMigration(i + 1, MIGRATIONS[i]);
        }
    }

    private void applyMigration(int version, String resource) throws SQLException, IOException {
        String script;
        try (var input = getClass().getResourceAsStream(resource)) {
            if (input == null) throw new IOException("未找到 MCP 迁移脚本：" + resource);
            script = new String(input.readAllBytes(), StandardCharsets.UTF_8).replace("\r\n", "\n");
        }
        String checksum = CorpusFiles.hash(script.getBytes(StandardCharsets.UTF_8));
        try (Connection connection = connections.open()) {
            connection.setAutoCommit(false);
            try {
                execute(connection, "SELECT pg_advisory_xact_lock(71420261152)");
                execute(connection, "CREATE SCHEMA IF NOT EXISTS policy_mcp");
                execute(connection, """
                        CREATE TABLE IF NOT EXISTS policy_mcp.schema_migration
                        (version INTEGER PRIMARY KEY, checksum CHAR(64) NOT NULL,
                         applied_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp())
                        """);
                try (var statement = connection.prepareStatement(
                        "SELECT checksum FROM policy_mcp.schema_migration WHERE version=?")) {
                    statement.setInt(1, version);
                    try (var result = statement.executeQuery()) {
                        if (result.next()) {
                            if (!checksum.equals(result.getString(1))) {
                                throw new IllegalStateException("已执行脚本不可修改，请新增迁移");
                            }
                            connection.commit();
                            return;
                        }
                    }
                }
                execute(connection, script);
                try (var statement = connection.prepareStatement(
                        "INSERT INTO policy_mcp.schema_migration(version,checksum) VALUES(?,?)")) {
                    statement.setInt(1, version);
                    statement.setString(2, checksum);
                    statement.executeUpdate();
                }
                connection.commit();
            } catch (SQLException | RuntimeException e) {
                connection.rollback();
                throw e;
            }
        }
    }

    private static void execute(Connection connection, String sql) throws SQLException {
        try (var statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }

    @Override
    public List<McpService> listAll() {
        ensureSchema();
        try (Connection connection = connections.open();
             var statement = connection.prepareStatement(
                     "SELECT " + SELECT_COLUMNS + " FROM policy_mcp.t_service ORDER BY created_at ASC, id ASC");
             var result = statement.executeQuery()) {
            List<McpService> list = new ArrayList<>();
            while (result.next()) list.add(mapService(result));
            return List.copyOf(list);
        } catch (SQLException e) {
            throw storageError(e);
        }
    }

    @Override
    public Optional<McpService> findById(UUID id) {
        ensureSchema();
        try (Connection connection = connections.open();
             var statement = connection.prepareStatement(
                     "SELECT " + SELECT_COLUMNS + " FROM policy_mcp.t_service WHERE id=?")) {
            statement.setObject(1, id);
            try (var result = statement.executeQuery()) {
                return result.next() ? Optional.of(mapService(result)) : Optional.empty();
            }
        } catch (SQLException e) {
            throw storageError(e);
        }
    }

    @Override
    public Optional<McpService> findByName(String name) {
        ensureSchema();
        try (Connection connection = connections.open();
             var statement = connection.prepareStatement(
                     "SELECT " + SELECT_COLUMNS + " FROM policy_mcp.t_service WHERE name=?")) {
            statement.setString(1, name);
            try (var result = statement.executeQuery()) {
                return result.next() ? Optional.of(mapService(result)) : Optional.empty();
            }
        } catch (SQLException e) {
            throw storageError(e);
        }
    }

    @Override
    public McpService insert(McpService service) {
        ensureSchema();
        try (Connection connection = connections.open();
             var statement = connection.prepareStatement("""
                     INSERT INTO policy_mcp.t_service (
                       id,name,description,transport,url,auth_type,auth_header_name,auth_secret,timeout_ms,retry_count,
                       enabled,usage_instructions,tools_json,server_info_json,tools_fetched_at,stale,last_error,
                       created_by,created_at,updated_at
                     ) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,clock_timestamp(),clock_timestamp())
                     """ + " RETURNING " + SELECT_COLUMNS)) {
            statement.setObject(1, service.id());
            statement.setString(2, service.name());
            statement.setString(3, service.description());
            statement.setString(4, service.transport().name());
            statement.setString(5, service.url());
            statement.setString(6, service.authType().name());
            statement.setString(7, service.authHeaderName());
            statement.setString(8, service.authSecret());
            statement.setInt(9, service.timeoutMs());
            statement.setInt(10, service.retryCount());
            statement.setBoolean(11, service.enabled());
            statement.setString(12, service.usageInstructions());
            statement.setString(13, toolsJson(service.tools()));
            statement.setString(14, service.serverInfoJson());
            statement.setObject(15, service.toolsFetchedAt());
            statement.setBoolean(16, service.stale());
            statement.setString(17, service.lastError());
            statement.setString(18, service.createdBy());
            try (var result = statement.executeQuery()) {
                result.next();
                return mapService(result);
            }
        } catch (SQLException e) {
            if ("23505".equals(e.getSQLState())) throw McpException.conflict("服务名称已存在");
            throw storageError(e);
        }
    }

    @Override
    public McpService updateConfig(McpService service) {
        ensureSchema();
        try (Connection connection = connections.open();
             var statement = connection.prepareStatement("""
                     UPDATE policy_mcp.t_service SET
                       name=?,description=?,transport=?,url=?,auth_type=?,auth_header_name=?,auth_secret=?,
                       timeout_ms=?,retry_count=?,enabled=?,usage_instructions=?,stale=?,last_error=?,
                       updated_at=clock_timestamp()
                     WHERE id=?
                     """ + " RETURNING " + SELECT_COLUMNS)) {
            statement.setString(1, service.name());
            statement.setString(2, service.description());
            statement.setString(3, service.transport().name());
            statement.setString(4, service.url());
            statement.setString(5, service.authType().name());
            statement.setString(6, service.authHeaderName());
            statement.setString(7, service.authSecret());
            statement.setInt(8, service.timeoutMs());
            statement.setInt(9, service.retryCount());
            statement.setBoolean(10, service.enabled());
            statement.setString(11, service.usageInstructions());
            statement.setBoolean(12, service.stale());
            statement.setString(13, service.lastError());
            statement.setObject(14, service.id());
            try (var result = statement.executeQuery()) {
                if (!result.next()) throw McpException.notFound("MCP 服务不存在：" + service.id());
                return mapService(result);
            }
        } catch (SQLException e) {
            if ("23505".equals(e.getSQLState())) throw McpException.conflict("服务名称已存在");
            throw storageError(e);
        }
    }

    @Override
    public void delete(UUID id) {
        ensureSchema();
        try (Connection connection = connections.open();
             var statement = connection.prepareStatement("DELETE FROM policy_mcp.t_service WHERE id=?")) {
            statement.setObject(1, id);
            if (statement.executeUpdate() == 0) throw McpException.notFound("MCP 服务不存在：" + id);
        } catch (SQLException e) {
            throw storageError(e);
        }
    }

    @Override
    public void saveCatalog(UUID id, List<McpToolDescriptor> tools, String serverInfoJson, OffsetDateTime fetchedAt,
                            String usageInstructions, String description) {
        ensureSchema();
        try (Connection connection = connections.open();
             var statement = connection.prepareStatement("""
                     UPDATE policy_mcp.t_service SET
                       tools_json=?,server_info_json=?,tools_fetched_at=?,stale=FALSE,last_error='',
                       usage_instructions=?,description=?,updated_at=clock_timestamp()
                     WHERE id=?
                     """)) {
            statement.setString(1, toolsJson(tools));
            statement.setString(2, serverInfoJson == null ? "" : serverInfoJson);
            statement.setTimestamp(3, Timestamp.from(fetchedAt.toInstant()));
            statement.setString(4, usageInstructions == null ? "" : usageInstructions);
            statement.setString(5, description == null ? "" : description);
            statement.setObject(6, id);
            if (statement.executeUpdate() == 0) throw McpException.notFound("MCP 服务不存在：" + id);
        } catch (SQLException e) {
            throw storageError(e);
        }
    }

    @Override
    public void markCatalogError(UUID id, String error, boolean stale) {
        ensureSchema();
        try (Connection connection = connections.open();
             var statement = connection.prepareStatement("""
                     UPDATE policy_mcp.t_service SET stale=?,last_error=?,updated_at=clock_timestamp() WHERE id=?
                     """)) {
            statement.setBoolean(1, stale);
            statement.setString(2, error == null ? "" : error);
            statement.setObject(3, id);
            statement.executeUpdate();
        } catch (SQLException e) {
            throw storageError(e);
        }
    }

    @Override
    public void updateStale(UUID id, boolean stale, String error) {
        markCatalogError(id, error, stale);
    }

    @Override
    public void updateUsageInstructions(UUID id, String usageInstructions) {
        ensureSchema();
        try (Connection connection = connections.open();
             var statement = connection.prepareStatement("""
                     UPDATE policy_mcp.t_service SET usage_instructions=?,updated_at=clock_timestamp() WHERE id=?
                     """)) {
            statement.setString(1, usageInstructions == null ? "" : usageInstructions);
            statement.setObject(2, id);
            if (statement.executeUpdate() == 0) throw McpException.notFound("MCP 服务不存在：" + id);
        } catch (SQLException e) {
            throw storageError(e);
        }
    }

    @Override
    public List<McpToolSetting> listToolSettings(UUID serviceId) {
        ensureSchema();
        try (Connection connection = connections.open();
             var statement = connection.prepareStatement("""
                     SELECT service_id,tool_name,enabled,require_approval,updated_at
                     FROM policy_mcp.t_tool_setting WHERE service_id=? ORDER BY tool_name
                     """)) {
            statement.setObject(1, serviceId);
            try (var result = statement.executeQuery()) {
                List<McpToolSetting> list = new ArrayList<>();
                while (result.next()) list.add(mapSetting(result));
                return List.copyOf(list);
            }
        } catch (SQLException e) {
            throw storageError(e);
        }
    }

    @Override
    public List<McpToolSetting> listAllToolSettings() {
        ensureSchema();
        try (Connection connection = connections.open();
             var statement = connection.prepareStatement("""
                     SELECT service_id,tool_name,enabled,require_approval,updated_at
                     FROM policy_mcp.t_tool_setting ORDER BY service_id, tool_name
                     """);
             var result = statement.executeQuery()) {
            List<McpToolSetting> list = new ArrayList<>();
            while (result.next()) list.add(mapSetting(result));
            return List.copyOf(list);
        } catch (SQLException e) {
            throw storageError(e);
        }
    }

    @Override
    public void upsertToolSetting(UUID serviceId, String toolName, boolean enabled, boolean requireApproval) {
        ensureSchema();
        try (Connection connection = connections.open();
             var statement = connection.prepareStatement("""
                     INSERT INTO policy_mcp.t_tool_setting(service_id,tool_name,enabled,require_approval,updated_at)
                     VALUES (?,?,?,?,clock_timestamp())
                     ON CONFLICT (service_id,tool_name) DO UPDATE SET
                       enabled=EXCLUDED.enabled,require_approval=EXCLUDED.require_approval,updated_at=clock_timestamp()
                     """)) {
            statement.setObject(1, serviceId);
            statement.setString(2, toolName);
            statement.setBoolean(3, enabled);
            statement.setBoolean(4, requireApproval);
            statement.executeUpdate();
        } catch (SQLException e) {
            if ("23503".equals(e.getSQLState())) throw McpException.notFound("MCP 服务不存在：" + serviceId);
            throw storageError(e);
        }
    }

    @Override
    public void insertCallLog(UUID serviceId, String toolName, boolean success, long durationMs, String error,
                              String calledBy) {
        if (!schemaReady) {
            try {
                ensureSchema();
            } catch (RuntimeException ignored) {
                // 审计日志失败不影响主调用链
            }
        }
        try (Connection connection = connections.open();
             var statement = connection.prepareStatement("""
                     INSERT INTO policy_mcp.t_call_log(service_id,tool_name,success,duration_ms,error,called_by)
                     VALUES (?,?,?,?,?,?)
                     """)) {
            statement.setObject(1, serviceId);
            statement.setString(2, toolName);
            statement.setBoolean(3, success);
            statement.setInt(4, (int) Math.min(Integer.MAX_VALUE, Math.max(0, durationMs)));
            statement.setString(5, error == null ? "" : error);
            statement.setString(6, calledBy == null ? "" : calledBy);
            statement.executeUpdate();
        } catch (SQLException ignored) {
            // 审计日志失败不阻断工具调用
        }
    }

    @Override
    public List<Map<String, Object>> recentCallLogs(UUID serviceId, int limit) {
        ensureSchema();
        int capped = Math.max(1, Math.min(limit, 100));
        String sql = serviceId == null
                ? "SELECT id,service_id,tool_name,success,duration_ms,error,called_by,called_at "
                + "FROM policy_mcp.t_call_log ORDER BY called_at DESC, id DESC LIMIT ?"
                : "SELECT id,service_id,tool_name,success,duration_ms,error,called_by,called_at "
                + "FROM policy_mcp.t_call_log WHERE service_id=? ORDER BY called_at DESC, id DESC LIMIT ?";
        try (Connection connection = connections.open();
             var statement = connection.prepareStatement(sql)) {
            if (serviceId == null) statement.setInt(1, capped);
            else {
                statement.setObject(1, serviceId);
                statement.setInt(2, capped);
            }
            List<Map<String, Object>> list = new ArrayList<>();
            try (var result = statement.executeQuery()) {
                while (result.next()) {
                    Map<String, Object> row = new LinkedHashMap<>();
                    row.put("id", result.getLong("id"));
                    row.put("serviceId", result.getObject("service_id") == null ? null : result.getObject("service_id", UUID.class));
                    row.put("toolName", result.getString("tool_name"));
                    row.put("success", result.getBoolean("success"));
                    row.put("durationMs", result.getInt("duration_ms"));
                    row.put("error", result.getString("error"));
                    row.put("calledBy", result.getString("called_by"));
                    row.put("calledAt", result.getObject("called_at", OffsetDateTime.class).toString());
                    list.add(row);
                }
            }
            return List.copyOf(list);
        } catch (SQLException e) {
            throw storageError(e);
        }
    }

    private static McpService mapService(ResultSet result) throws SQLException {
        return new McpService(
                result.getObject("id", UUID.class),
                result.getString("name"),
                result.getString("description"),
                McpTransportType.parse(result.getString("transport")),
                result.getString("url"),
                McpAuthType.parse(result.getString("auth_type")),
                result.getString("auth_header_name"),
                result.getString("auth_secret"),
                result.getInt("timeout_ms"),
                result.getInt("retry_count"),
                result.getBoolean("enabled"),
                result.getString("usage_instructions"),
                McpToolDescriptor.parseList(result.getString("tools_json")),
                result.getString("server_info_json"),
                toOffsetDateTime(result.getObject("tools_fetched_at", OffsetDateTime.class)),
                result.getBoolean("stale"),
                result.getString("last_error"),
                result.getString("created_by"),
                toOffsetDateTime(result.getObject("created_at", OffsetDateTime.class)),
                toOffsetDateTime(result.getObject("updated_at", OffsetDateTime.class)));
    }

    private static OffsetDateTime toOffsetDateTime(OffsetDateTime value) {
        return value == null ? null : value.withOffsetSameInstant(ZoneOffset.UTC);
    }

    private static McpToolSetting mapSetting(ResultSet result) throws SQLException {
        return new McpToolSetting(result.getObject("service_id", UUID.class), result.getString("tool_name"),
                result.getBoolean("enabled"), result.getBoolean("require_approval"),
                toOffsetDateTime(result.getObject("updated_at", OffsetDateTime.class)));
    }

    private static String toolsJson(List<McpToolDescriptor> tools) {
        try {
            var array = CorpusFiles.JSON.createArrayNode();
            for (McpToolDescriptor tool : tools) {
                var node = array.addObject();
                node.put("name", tool.name());
                node.put("title", tool.title());
                node.put("description", tool.description());
                node.set("inputSchema", CorpusFiles.JSON.valueToTree(tool.inputSchema()));
            }
            return CorpusFiles.JSON.writeValueAsString(array);
        } catch (Exception e) {
            return "[]";
        }
    }

    private static McpException storageError(SQLException e) {
        return McpException.unavailable("MCP 管理存储暂时不可用：" + e.getMessage());
    }
}

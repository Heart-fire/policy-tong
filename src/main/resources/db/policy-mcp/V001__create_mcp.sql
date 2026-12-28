CREATE SCHEMA IF NOT EXISTS policy_mcp;

-- 外部 MCP 服务（管理后台接入）：令牌/自定义请求头只存服务端，不下发前端
CREATE TABLE IF NOT EXISTS policy_mcp.t_service (
    id UUID PRIMARY KEY,
    name VARCHAR(80) NOT NULL UNIQUE,
    description TEXT NOT NULL DEFAULT '',
    transport VARCHAR(24) NOT NULL CHECK (transport IN ('STREAMABLE_HTTP', 'SSE')),
    url TEXT NOT NULL,
    auth_type VARCHAR(16) NOT NULL DEFAULT 'NONE' CHECK (auth_type IN ('NONE', 'BEARER', 'HEADER')),
    auth_header_name VARCHAR(80) NOT NULL DEFAULT '',
    auth_secret TEXT NOT NULL DEFAULT '',
    timeout_ms INTEGER NOT NULL DEFAULT 15000 CHECK (timeout_ms BETWEEN 1000 AND 120000),
    retry_count SMALLINT NOT NULL DEFAULT 0 CHECK (retry_count BETWEEN 0 AND 3),
    enabled BOOLEAN NOT NULL DEFAULT TRUE,
    usage_instructions TEXT NOT NULL DEFAULT '',
    tools_json TEXT NOT NULL DEFAULT '[]',
    server_info_json TEXT NOT NULL DEFAULT '',
    tools_fetched_at TIMESTAMPTZ,
    stale BOOLEAN NOT NULL DEFAULT FALSE,
    last_error TEXT NOT NULL DEFAULT '',
    created_by VARCHAR(80) NOT NULL DEFAULT '',
    created_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp()
);

-- 工具粒度启停与人工审批；独立于目录快照，刷新目录不覆盖
CREATE TABLE IF NOT EXISTS policy_mcp.t_tool_setting (
    service_id UUID NOT NULL REFERENCES policy_mcp.t_service(id) ON DELETE CASCADE,
    tool_name VARCHAR(200) NOT NULL,
    enabled BOOLEAN NOT NULL DEFAULT TRUE,
    require_approval BOOLEAN NOT NULL DEFAULT FALSE,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (service_id, tool_name)
);

-- 运行时调用审计：服务、工具、耗时与结果
CREATE TABLE IF NOT EXISTS policy_mcp.t_call_log (
    id BIGSERIAL PRIMARY KEY,
    service_id UUID,
    tool_name VARCHAR(200) NOT NULL,
    success BOOLEAN NOT NULL,
    duration_ms INTEGER NOT NULL DEFAULT 0,
    error TEXT NOT NULL DEFAULT '',
    called_by VARCHAR(80) NOT NULL DEFAULT '',
    called_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp()
);
CREATE INDEX IF NOT EXISTS idx_mcp_call_log_service_time
    ON policy_mcp.t_call_log(service_id, called_at DESC);

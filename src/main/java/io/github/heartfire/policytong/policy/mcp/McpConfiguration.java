package io.github.heartfire.policytong.policy.mcp;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import javax.sql.DataSource;

/** 外部 MCP 管理（客户端侧）装配：服务配置、连接缓存、运行时与按需加载网关工具。 */
@Configuration
public class McpConfiguration {
    @Bean
    McpStore mcpStore(DataSource dataSource) {
        return new McpRepository(dataSource::getConnection);
    }

    @Bean
    McpUrlValidator mcpUrlValidator(@Value("${policy.mcp.allow-loopback:false}") boolean allowLoopback) {
        return new McpUrlValidator(allowLoopback);
    }

    @Bean
    McpClientManager mcpClientManager() {
        return new McpClientManager(new SdkMcpClientFactory());
    }

    @Bean
    McpAdminService mcpAdminService(McpStore store, McpClientManager manager, McpUrlValidator urlValidator) {
        return new McpAdminService(store, manager, urlValidator);
    }

    @Bean
    McpRuntimeService mcpRuntimeService(McpStore store, McpClientManager manager,
                                        @Value("${policy.mcp.enabled:true}") boolean enabled,
                                        @Value("${policy.mcp.max-output-chars:8000}") int maxOutputChars) {
        return new McpRuntimeService(store, manager, enabled, maxOutputChars);
    }

    @Bean
    McpLoadToolsTool mcpLoadToolsTool(McpRuntimeService runtime,
                                      @Value("${policy.mcp.max-tools-per-load:8}") int maxToolsPerLoad) {
        return new McpLoadToolsTool(runtime, maxToolsPerLoad);
    }
}

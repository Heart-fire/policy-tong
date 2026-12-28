package io.github.heartfire.policytong.policy.mcp;

import io.github.heartfire.policytong.policy.document.CorpusFiles;

import java.util.LinkedHashMap;
import java.util.Map;

/** MCP 握手返回的服务端身份与使用说明。 */
public record McpServerInfo(String name, String version, String instructions, String protocolVersion) {
    public String toJson() {
        try {
            Map<String, Object> map = new LinkedHashMap<>();
            map.put("name", name == null ? "" : name);
            map.put("version", version == null ? "" : version);
            map.put("protocolVersion", protocolVersion == null ? "" : protocolVersion);
            map.put("instructions", instructions == null ? "" : instructions);
            return CorpusFiles.JSON.writeValueAsString(map);
        } catch (Exception e) {
            return "{}";
        }
    }
}

package io.github.heartfire.policytong.controller;

import io.github.heartfire.policytong.policy.mcp.McpAdminService;
import io.github.heartfire.policytong.policy.mcp.McpException;
import io.github.heartfire.policytong.policy.mcp.McpServiceCommand;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.ModelAttribute;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.security.Principal;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** 管理后台：外部 MCP 服务管理（/ai/admin/** 由 AdminRequired 拦截器保护，仅 ADMIN）。 */
@RestController
@RequestMapping("/ai/admin/mcp-services")
public class McpAdminController {
    private final McpAdminService service;

    public McpAdminController(McpAdminService service) {
        this.service = service;
    }

    @GetMapping
    public List<Map<String, Object>> list() {
        return service.list();
    }

    @GetMapping("/{id}")
    public Map<String, Object> get(@PathVariable("id") UUID id) {
        return service.get(id);
    }

    @PostMapping
    public Map<String, Object> create(@RequestBody McpServiceCommand command, Principal principal) {
        return service.create(command, actor(principal));
    }

    @PutMapping("/{id}")
    public Map<String, Object> update(@PathVariable("id") UUID id, @RequestBody McpServiceCommand command,
                                      Principal principal) {
        return service.update(id, command, actor(principal));
    }

    @DeleteMapping("/{id}")
    public Map<String, Object> delete(@PathVariable("id") UUID id) {
        service.delete(id);
        return Map.of("ok", true);
    }

    @PostMapping("/{id}/test")
    public Map<String, Object> test(@PathVariable("id") UUID id) {
        return service.testConnection(id);
    }

    @PostMapping("/{id}/refresh")
    public Map<String, Object> refresh(@PathVariable("id") UUID id) {
        return service.refresh(id);
    }

    @PutMapping("/{id}/usage")
    public Map<String, Object> usage(@PathVariable("id") UUID id, @RequestBody Map<String, Object> body) {
        service.updateUsageInstructions(id, body == null ? "" : String.valueOf(body.getOrDefault("usageInstructions", "")));
        return service.get(id);
    }

    @PutMapping("/{id}/tools/settings")
    public Map<String, Object> toolSetting(@PathVariable("id") UUID id, @RequestBody Map<String, Object> body) {
        if (body == null) throw McpException.badRequest("请求体不能为空");
        String toolName = body.get("toolName") == null ? "" : String.valueOf(body.get("toolName"));
        Boolean enabled = body.get("enabled") == null ? null : Boolean.valueOf(String.valueOf(body.get("enabled")));
        Boolean requireApproval = body.get("requireApproval") == null ? null
                : Boolean.valueOf(String.valueOf(body.get("requireApproval")));
        return service.setToolSetting(id, toolName, enabled, requireApproval);
    }

    @GetMapping("/call-logs")
    public Map<String, Object> allCallLogs(@RequestParam(defaultValue = "50") int limit) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("items", service.callLogs(null, limit));
        return result;
    }

    @GetMapping("/{id}/call-logs")
    public Map<String, Object> callLogs(@PathVariable("id") UUID id, @RequestParam(defaultValue = "50") int limit) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("items", service.callLogs(id, limit));
        return result;
    }

    @ModelAttribute
    public void noCache(jakarta.servlet.http.HttpServletResponse response) {
        response.setHeader("Cache-Control", "no-store");
    }

    @ExceptionHandler(McpException.class)
    ResponseEntity<?> failure(McpException failure) {
        return ResponseEntity.status(failure.status()).cacheControl(CacheControl.noStore())
                .body(Map.of("code", failure.code(), "message", failure.getMessage()));
    }

    @ExceptionHandler(IllegalArgumentException.class)
    ResponseEntity<?> badRequest(IllegalArgumentException failure) {
        return ResponseEntity.status(400).cacheControl(CacheControl.noStore())
                .body(Map.of("code", "MCP_INVALID", "message", failure.getMessage() == null ? "请求不合法" : failure.getMessage()));
    }

    private static String actor(Principal principal) {
        return principal == null ? "" : principal.getName();
    }
}

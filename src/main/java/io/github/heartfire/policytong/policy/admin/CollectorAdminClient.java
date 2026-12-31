package io.github.heartfire.policytong.policy.admin;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.heartfire.policytong.policy.auth.AuthFailure;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;

import java.net.http.HttpClient;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;

/** 管理后台访问抓取服务（policy-crawler）的代理客户端；所有接口只经管理员会话暴露给前端。 */
@Component
public class CollectorAdminClient {
    private final RestClient client;
    private final ObjectMapper mapper;

    public CollectorAdminClient(@Value("${policy.collector.base-url:http://127.0.0.1:8124}") String baseUrl,
                                ObjectMapper mapper) {
        this.mapper = mapper;
        var http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
        var factory = new JdkClientHttpRequestFactory(http);
        factory.setReadTimeout(Duration.ofSeconds(10));
        client = RestClient.builder().baseUrl(baseUrl).requestFactory(factory).build();
    }

    public JsonNode sites() {
        var data = read(client.get().uri("/api/collector/sites"));
        if (!data.isArray()) throw unavailable();
        return data;
    }

    public JsonNode createSite(JsonNode body) {
        return send(client.post().uri("/api/collector/sites").contentType(MediaType.APPLICATION_JSON).body(body.toString()));
    }

    public JsonNode updateSite(String siteCode, JsonNode body) {
        return send(client.put().uri("/api/collector/sites/{siteCode}", siteCode(siteCode))
                .contentType(MediaType.APPLICATION_JSON).body(body.toString()));
    }

    /** 批次清单（抓取服务数据库 t_capture_manifest_entry）。 */
    public JsonNode manifest(long runId) {
        return read(client.get().uri("/api/collector/runs/{id}/manifest", runId));
    }

    public JsonNode overview(String siteCode, int policyLimit, int policyOffset) {
        int limit = Math.clamp(policyLimit, 1, 200);
        int offset = Math.max(0, policyOffset);
        return read(client.get().uri(uri -> uri.path("/api/collector/sites/{siteCode}/overview")
                .queryParam("policyLimit", limit)
                .queryParam("policyOffset", offset)
                .build(siteCode(siteCode))));
    }

    public JsonNode batches(String siteCode, int limit, int offset) {
        return read(client.get().uri(uri -> uri.path("/api/collector/sites/{siteCode}/batches")
                .queryParam("limit", Math.clamp(limit, 1, 100))
                .queryParam("offset", Math.max(0, offset))
                .build(siteCode(siteCode))));
    }

    public JsonNode batch(String siteCode, long id) {
        return read(client.get().uri("/api/collector/sites/{siteCode}/batches/{id}", siteCode(siteCode), id));
    }

    public JsonNode startRun(JsonNode request) {
        return send(client.post().uri("/api/collector/runs")
                .contentType(MediaType.APPLICATION_JSON)
                .body(request == null ? mapper.createObjectNode() : request));
    }

    public JsonNode stopRun(long id) {
        return send(client.post().uri("/api/collector/runs/{id}/stop", id));
    }

    public JsonNode resumeRun(long id) {
        return send(client.post().uri("/api/collector/runs/{id}/resume", id));
    }

    public JsonNode guides(String siteCode, Long runId, String changeType, String keyword, int limit, int offset) {
        int safeLimit = Math.clamp(limit, 1, 200);
        int safeOffset = Math.max(0, offset);
        return read(client.get().uri(uri -> {
            uri.path("/api/collector/guides")
                    .queryParam("site", siteCode(siteCode))
                    .queryParam("limit", safeLimit)
                    .queryParam("offset", safeOffset);
            if (runId != null) uri.queryParam("runId", runId);
            Map<String, String> filters = new LinkedHashMap<>();
            if (changeType != null && !changeType.isBlank()) {
                uri.queryParam("changeType", "{changeType}");
                filters.put("changeType", changeType.strip());
            }
            if (keyword != null && !keyword.isBlank()) {
                uri.queryParam("keyword", "{keyword}");
                filters.put("keyword", keyword.strip());
            }
            return uri.build(filters);
        }));
    }

    public JsonNode guide(long id) {
        return read(client.get().uri("/api/collector/guides/{id}", id));
    }

    public JsonNode errors(long runId, int limit, int offset) {
        int safeLimit = Math.clamp(limit, 1, 200);
        int safeOffset = Math.max(0, offset);
        return read(client.get().uri(uri -> uri.path("/api/collector/errors")
                .queryParam("runId", runId)
                .queryParam("limit", safeLimit)
                .queryParam("offset", safeOffset)
                .build()));
    }

    public JsonNode schedule() {
        return read(client.get().uri("/api/collector/schedule"));
    }

    public JsonNode updateSchedule(JsonNode request) {
        return send(client.put().uri("/api/collector/schedule")
                .contentType(MediaType.APPLICATION_JSON)
                .body(request == null ? mapper.createObjectNode() : request));
    }

    public JsonNode triggerVector(String siteCode, long id) {
        return send(client.post().uri("/api/collector/sites/{siteCode}/batches/{id}/vector-trigger",
                siteCode(siteCode), id));
    }

    private JsonNode read(RestClient.RequestHeadersSpec<?> request) {
        return send(request);
    }

    /** 统一处理抓取服务响应，尽量把下游 400/404/409/503 的业务提示原样返回给管理页面。 */
    private JsonNode send(RestClient.RequestHeadersSpec<?> request) {
        try {
            var data = request.retrieve().body(JsonNode.class);
            if (data == null || data.isNull()) throw unavailable();
            return data;
        } catch (RestClientResponseException e) {
            int status = e.getStatusCode().value();
            String message = downstreamMessage(e.getResponseBodyAsString());
            if (status == 404) {
                throw new AuthFailure(404, "COLLECTOR_NOT_FOUND", message != null ? message : "站点或抓取批次不存在");
            }
            if (status == 400) {
                throw new AuthFailure(400, "COLLECTOR_BAD_REQUEST", message != null ? message : "抓取请求参数无效");
            }
            if (status == 409) {
                throw new AuthFailure(409, "COLLECTOR_CONFLICT", message != null ? message : "抓取服务当前状态不允许该操作");
            }
            if (status == 503) {
                throw new AuthFailure(503, "COLLECTOR_UNAVAILABLE", message != null ? message : "抓取服务暂时不可用");
            }
            throw unavailable();
        } catch (RestClientException e) {
            throw unavailable();
        }
    }

    private String downstreamMessage(String body) {
        if (body == null || body.isBlank()) return null;
        try {
            String message = mapper.readTree(body).path("message").asText(null);
            return message == null || message.isBlank() ? null : message;
        } catch (Exception e) {
            return null;
        }
    }

    private static String siteCode(String code) {
        if (code == null || !code.matches("[A-Za-z0-9_-]{1,64}")) {
            throw new AuthFailure(400, "INVALID_SITE_CODE", "站点编码无效");
        }
        return code;
    }

    private static AuthFailure unavailable() {
        return new AuthFailure(503, "COLLECTOR_UNAVAILABLE", "暂时无法读取抓取服务，请稍后重试");
    }
}

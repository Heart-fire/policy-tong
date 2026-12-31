package io.github.heartfire.policytong.policy.agent.tools;

import io.github.heartfire.policytong.policy.model.UpstreamCircuit;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** DeepSeek 网页搜索与抓取工具 API 客户端：POST /v1/tools/search 与 /v1/tools/fetch。 */
@Component
public class DeepSeekWebClient {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    public record SearchItem(double rerankScore, String title, String url, String snippet, String summary,
                             String content, String siteName, String date, int authority) { }

    public record FetchPage(String title, String content) { }

    public static final class WebToolException extends RuntimeException {
        private final int status;

        public WebToolException(int status, String message) {
            super(message);
            this.status = status;
        }

        public int status() {
            return status;
        }
    }

    private final String apiKey;
    private final String baseUrl;
    private final long searchTimeoutMs;
    private final long fetchTimeoutMs;
    private final HttpClient client;
    private final UpstreamCircuit circuit = new UpstreamCircuit(3, Duration.ofSeconds(30));

    public DeepSeekWebClient(@Value("${spring.ai.deepseek.api-key:}") String apiKey,
                             @Value("${spring.ai.deepseek.base-url:https://api.deepseek.com}") String baseUrl,
                             @Value("${policy.research.web.search-timeout-ms:20000}") long searchTimeoutMs,
                             @Value("${policy.research.web.fetch-timeout-ms:30000}") long fetchTimeoutMs) {
        this.apiKey = apiKey == null ? "" : apiKey.strip();
        this.baseUrl = normalizeBase(baseUrl);
        this.searchTimeoutMs = searchTimeoutMs;
        this.fetchTimeoutMs = fetchTimeoutMs;
        this.client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .followRedirects(HttpClient.Redirect.NORMAL)
                .build();
    }

    public boolean available() {
        return !apiKey.isBlank();
    }

    public List<SearchItem> search(String query, int count, boolean needContent, String oriQuestion) {
        if (!available()) throw new WebToolException(0, "未配置 DeepSeek API Key，联网搜索不可用");
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("query", query);
        body.put("count", count);
        body.put("need_content", needContent);
        if (oriQuestion != null && !oriQuestion.isBlank()) body.put("ori_question", oriQuestion);
        JsonNode root = post(endpoint("search"), body, searchTimeoutMs);
        List<SearchItem> items = new ArrayList<>();
        for (JsonNode item : root.path("results")) {
            items.add(new SearchItem(
                    item.path("rerank_score").asDouble(0),
                    item.path("title").asText(""),
                    item.path("url").asText(""),
                    item.path("snippet").asText(""),
                    item.path("summary").asText(""),
                    item.path("content").asText(""),
                    item.path("site_name").isTextual() ? item.path("site_name").asText() : "",
                    item.path("date").isTextual() ? item.path("date").asText() : "",
                    item.path("authority").asInt(-1)));
        }
        return items;
    }

    public FetchPage fetch(String url) {
        if (!available()) throw new WebToolException(0, "未配置 DeepSeek API Key，网页抓取不可用");
        JsonNode root = post(endpoint("fetch"), Map.of("url", url), fetchTimeoutMs);
        return new FetchPage(root.path("title").asText(""), root.path("content").asText(""));
    }

    private String endpoint(String name) {
        return baseUrl + "/tools/" + name;
    }

    private static String normalizeBase(String value) {
        String base = value == null || value.isBlank() ? "https://api.deepseek.com" : value.strip();
        while (base.endsWith("/")) base = base.substring(0, base.length() - 1);
        if (base.endsWith("/v1")) base = base.substring(0, base.length() - 3);
        return base + "/v1";
    }

    private JsonNode post(String endpoint, Map<String, Object> body, long timeoutMs) {
        var permit = circuit.acquire();
        if (permit == null) throw new WebToolException(503, "公开搜索暂不可用");
        try {
            var response = request(endpoint, body, timeoutMs);
            circuit.finish(permit, true, false);
            return response;
        } catch (WebToolException error) {
            circuit.finish(permit, false, !Thread.currentThread().isInterrupted()
                    && (error.status() == 0 || error.status() == 401 || error.status() == 402
                    || error.status() == 403 || error.status() == 429 || retryable(error.status())));
            throw error;
        } catch (RuntimeException error) {
            circuit.finish(permit, false, false);
            throw error;
        }
    }

    private JsonNode request(String endpoint, Map<String, Object> body, long timeoutMs) {
        String payload;
        try {
            payload = MAPPER.writeValueAsString(body);
        } catch (Exception e) {
            throw new WebToolException(0, "请求序列化失败：" + e.getMessage());
        }
        WebToolException last = null;
        for (int attempt = 0; attempt < 2; attempt++) {
            if (attempt > 0) {
                try {
                    Thread.sleep(500L);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new WebToolException(0, "网页工具调用已取消");
                }
            }
            try {
                HttpRequest request = HttpRequest.newBuilder(URI.create(endpoint))
                        .timeout(Duration.ofMillis(timeoutMs))
                        .header("Authorization", "Bearer " + apiKey)
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(payload, StandardCharsets.UTF_8))
                        .build();
                HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                int status = response.statusCode();
                if (status == 200) return MAPPER.readTree(response.body());
                String message = errorMessage(response.body(), status);
                last = new WebToolException(status, "DeepSeek 网页工具失败（HTTP " + status + "）：" + message);
                if (!retryable(status)) throw last;
            } catch (WebToolException e) {
                if (!retryable(e.status())) throw e;
                last = e;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new WebToolException(0, "网页工具调用已取消");
            } catch (Exception e) {
                last = new WebToolException(0, "DeepSeek 网页工具请求失败：" + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
            }
        }
        throw last == null ? new WebToolException(0, "DeepSeek 网页工具调用失败") : last;
    }

    private static boolean retryable(int status) {
        return status == 408 || status >= 500;
    }

    private static String errorMessage(String body, int status) {
        try {
            JsonNode root = MAPPER.readTree(body == null ? "" : body);
            String message = root.path("error").path("message").asText("");
            if (!message.isBlank()) return message;
        } catch (Exception ignored) {
        }
        return switch (status) {
            case 400 -> "请求参数无效";
            case 401 -> "API Key 缺失或无效";
            case 402 -> "账号余额不足";
            case 403 -> "请求被安全策略拒绝";
            case 404 -> "未能获取可用网页内容";
            case 408 -> "读取请求超时";
            case 413 -> "请求体超过大小限制";
            case 429 -> "超过 QPS 限制";
            default -> status >= 500 ? "服务端错误" : "未知错误";
        };
    }
}

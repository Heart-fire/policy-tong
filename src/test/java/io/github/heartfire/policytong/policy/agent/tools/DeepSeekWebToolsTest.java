package io.github.heartfire.policytong.policy.agent.tools;

import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.HttpServer;
import io.github.heartfire.policytong.policy.agent.ToolContext;
import io.github.heartfire.policytong.policy.kb.KbScope;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class DeepSeekWebToolsTest {
    private static final ToolContext CONTEXT = new ToolContext(KbScope.defaultPolicy(), LocalDate.of(2026, 12, 23), "北京社保补贴政策", null);

    @Test void searchAndFetchParseDeepSeekResponsesAndBuildDocuments() throws Exception {
        var searchBody = new AtomicReference<String>();
        var fetchBody = new AtomicReference<String>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/tools/search", exchange -> {
            searchBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] response = """
                    {"results":[
                      {"rerank_score":9.1,"title":"旧政策解读","url":"https://example.com/old",
                       "snippet":"旧摘要","summary":"","content":"","site_name":"示例旧站","date":"2025-09-16T16:00:00+00:00","authority":2},
                      {"rerank_score":2.4,"title":"社保补贴政策","url":"https://example.gov.cn/a",
                       "snippet":"摘要","summary":"长摘要内容","content":"","site_name":"示例政府","date":"2026-12-01T00:00:00+00:00","authority":3},
                      {"rerank_score":5.0,"title":"未标注日期","url":"https://example.com/nodate",
                       "snippet":"无日期摘要","summary":"","content":"","site_name":"示例无日期","date":"","authority":1}]}
                    """.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        server.createContext("/v1/tools/fetch", exchange -> {
            fetchBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] response = "{\"title\":\"页面标题\",\"content\":\"# 页面标题\\n\\n正文内容\"}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        server.start();
        try {
            String base = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
            var client = new DeepSeekWebClient("test-key", base, 3000, 3000);
            var search = new DeepSeekWebSearchTool(client, true, 5);
            var result = search.execute(CONTEXT, json("{\"query\":\"北京社保补贴\",\"count\":3}"));
            assertTrue(result.success());
            assertEquals(3, result.documents().size());
            // 按发布日期倒序：最新在前，未标注日期的排最后；带时区的日期换算到东八区取日期。
            assertEquals("https://example.gov.cn/a", result.documents().get(0).getMetadata().get("source_url"));
            assertEquals("2026-12-01", result.documents().get(0).getMetadata().get("published_at"));
            assertEquals("2025-09-17", result.documents().get(1).getMetadata().get("published_at"));
            assertEquals("https://example.com/old", result.documents().get(1).getMetadata().get("source_url"));
            assertEquals("https://example.com/nodate", result.documents().get(2).getMetadata().get("source_url"));
            assertEquals("", result.documents().get(2).getMetadata().get("published_at"));
            assertEquals("WEB", result.documents().get(0).getMetadata().get("source_kind"));
            assertEquals("web_search", result.details().get("kind"));
            assertEquals(3, result.details().get("count"));
            var detailItems = (java.util.List<?>) result.details().get("items");
            assertEquals(3, detailItems.size());
            var firstItem = (java.util.Map<?, ?>) detailItems.getFirst();
            assertEquals("社保补贴政策", firstItem.get("title"));
            assertEquals("2026-12-01", firstItem.get("publishedAt"));
            assertTrue(result.output().contains("返回 3 条结果（按发布日期倒序"));
            assertTrue(result.output().contains("发布日期：2026-12-01"));
            assertTrue(result.output().contains("发布日期：2025-09-17"));
            assertTrue(result.output().contains("发布日期：未标注"));
            assertTrue(result.output().indexOf("- [W1] 社保补贴政策") < result.output().indexOf("- [W2] 旧政策解读"));
            assertTrue(result.output().indexOf("- [W2] 旧政策解读") < result.output().indexOf("- [W3] 未标注日期"));
            assertTrue(searchBody.get().contains("\"ori_question\":\"北京社保补贴政策\""));

            var fetch = new DeepSeekWebFetchTool(client, true);
            var fetched = fetch.execute(CONTEXT, json("{\"url\":\"https://example.com/post\"}"));
            assertTrue(fetched.success());
            assertEquals("# 页面标题", fetched.documents().getFirst().getText().split("\\n")[0]);
            assertEquals("https://example.com/post", fetched.documents().getFirst().getMetadata().get("source_url"));
            assertEquals("web_fetch", fetched.details().get("kind"));
            assertEquals("页面标题", fetched.details().get("title"));
            assertTrue(((Number) fetched.details().get("charCount")).intValue() > 0);
            assertTrue(fetchBody.get().contains("\"url\":\"https://example.com/post\""));
        } finally {
            server.stop(0);
        }
    }

    @Test void fetchToolValidatesUrlAndRetriesTransientErrors() throws Exception {
        var attempts = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/tools/fetch", exchange -> {
            int current = attempts.incrementAndGet();
            if (current == 1) {
                byte[] body = "{\"error\":{\"message\":\"too many requests\"}}".getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(429, body.length);
                exchange.getResponseBody().write(body);
            } else {
                byte[] body = "{\"title\":\"ok\",\"content\":\"正文\"}".getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
            exchange.close();
        });
        server.start();
        try {
            String base = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
            var client = new DeepSeekWebClient("test-key", base, 3000, 3000);
            var fetch = new DeepSeekWebFetchTool(client, true);
            assertFalse(fetch.execute(CONTEXT, json("{\"url\":\"ftp://example.com/a\"}")).success());
            assertFalse(fetch.execute(CONTEXT, json("{\"url\":\"https://user:pass@example.com/a\"}")).success());
            assertFalse(fetch.execute(CONTEXT, json("{\"url\":\"https:///no-host\"}")).success());
            var ok = fetch.execute(CONTEXT, json("{\"url\":\"https://example.com/retry\"}"));
            assertTrue(ok.success(), ok.error());
            assertEquals(2, attempts.get());
        } finally {
            server.stop(0);
        }
    }

    @Test void missingKeyReportsUnavailableWithoutNetwork() {
        var client = new DeepSeekWebClient("", "https://api.deepseek.com", 1000, 1000);
        assertFalse(client.available());
        var result = new DeepSeekWebSearchTool(client, true, 5).execute(CONTEXT, json("{\"query\":\"测试\"}"));
        assertFalse(result.success());
        assertTrue(result.error().contains("API Key"));
    }

    @Test void formatsWebDatesToIsoDayInShanghaiTimezone() {
        assertEquals("2025-09-17", DeepSeekWebSearchTool.formatDate("2025-09-16T16:00:00+00:00"));
        assertEquals("2026-12-01", DeepSeekWebSearchTool.formatDate("2026-12-01T00:00:00+00:00"));
        assertEquals("2026-09-23", DeepSeekWebSearchTool.formatDate("2026-09-23"));
        assertEquals("2026-09-23", DeepSeekWebSearchTool.formatDate("2026/9/23"));
    }

    private static JsonNode json(String raw) {
        try {
            return new com.fasterxml.jackson.databind.ObjectMapper().readTree(raw);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}

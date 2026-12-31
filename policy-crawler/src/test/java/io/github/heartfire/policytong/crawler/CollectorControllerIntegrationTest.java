package io.github.heartfire.policytong.crawler;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.heartfire.policytong.crawler.http.HttpTransport;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@EnabledIfEnvironmentVariable(named = "POLICY_CRAWL_TEST_DB", matches = "true")
@SpringBootTest(classes = {PolicyCrawlerApplication.class, CollectorControllerIntegrationTest.TestConfig.class},
        webEnvironment = SpringBootTest.WebEnvironment.MOCK)
@AutoConfigureMockMvc
class CollectorControllerIntegrationTest {
    private static final String LIST_URL = "https://www.beijing.gov.cn/zhengce/ztfl/list";
    private static final String DETAIL_URL = "https://www.beijing.gov.cn/zhengce/zhengcefagui/202601/t20260105_4400940.html";
    private static final String DOC_URL = "https://www.beijing.gov.cn/files/P020.doc";
    private static final Path STORE_DIR = createTempStore();

    static Path createTempStore() {
        try {
            return Files.createTempDirectory("policy-crawler-api-it-");
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    @TestConfiguration
    static class TestConfig {
        @Bean
        @Primary
        ApiFakeTransport apiFakeTransport() {
            return new ApiFakeTransport();
        }
    }

    static final class ApiFakeTransport implements HttpTransport {
        final Map<String, Response> responses = new ConcurrentHashMap<>();

        @Override
        public Response get(String url) throws IOException {
            Response response = responses.get(url);
            if (response == null) throw new IOException("connection failed: " + url);
            return response;
        }

        @Override
        public StreamResponse getStream(String url) throws IOException {
            var response = get(url);
            return new StreamResponse(response.status(), response.contentType(), response.body().length,
                    new ByteArrayInputStream(response.body()));
        }
    }

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) {
        String port = System.getenv().getOrDefault("POLICY_CRAWL_DB_PORT", "55432");
        registry.add("spring.datasource.url", () -> "jdbc:postgresql://127.0.0.1:" + port + "/policy_crawl_test");
        registry.add("spring.datasource.username", () -> System.getenv().getOrDefault("POLICY_CRAWL_DB_USER", "policy_dev"));
        registry.add("spring.datasource.password", () -> System.getenv().getOrDefault("POLICY_CRAWL_DB_PASSWORD", "policy_local_dev"));
        registry.add("crawler.storage.location", STORE_DIR::toString);
        registry.add("crawler.bjpolicy.interval-min-ms", () -> "0");
        registry.add("crawler.bjpolicy.interval-max-ms", () -> "0");
    }

    @Autowired MockMvc mockMvc;
    @Autowired ApiFakeTransport transport;
    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper mapper;

    @BeforeEach
    void setup() {
        jdbc.execute("TRUNCATE policy_crawl.crawl_run CASCADE");
        transport.responses.clear();
        transport.responses.put(LIST_URL + "?page=1", text(200, "application/json",
                """
                {"cpage":1,"totalPage":1,"docList":[
                  {"title":"北京市政策一","url":"https://www.beijing.gov.cn/zhengce/zhengcefagui/202601/t20260105_4400940.html"}]}
                """));
        transport.responses.put(DETAIL_URL, text(200, "text/html; charset=utf-8", """
                <html><head><title>北京市政策一</title></head><body>
                <ul class="doc-info clearfix">
                  <li>[发文机构]<span>北京市人民政府</span></li>
                  <li>[发布日期]<span>2026-01-05</span></li>
                  <li>[有效性]<span>是</span></li>
                </ul>
                <div class="mainTextBox">
                  <h1>北京市政策一</h1>
                  <p>正文第一段，补贴标准为每月 2000 元。</p>
                  <p><a href="/files/P020.doc">附件：补贴标准</a></p>
                </div></body></html>
                """));
        transport.responses.put(DOC_URL, new HttpTransport.Response(200, "application/msword",
                "doc-bytes".getBytes(StandardCharsets.UTF_8)));
    }

    @Test
    void startsRunAsyncAndExposesRunsGuidesObjectsAndPage() throws Exception {
        String started = mockMvc.perform(post("/api/collector/runs")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"siteCode\":\"bjpolicy\",\"limit\":1,\"batchId\":\"api-test-001\",\"triggerType\":\"API\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").isNumber())
                .andExpect(jsonPath("$.batchId").value("api-test-001"))
                .andReturn().getResponse().getContentAsString();
        long runId = mapper.readTree(started).path("id").asLong();

        JsonNode detail = null;
        long deadline = System.currentTimeMillis() + 5_000;
        while (System.currentTimeMillis() < deadline) {
            String body = mockMvc.perform(get("/api/collector/runs/" + runId))
                    .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
            detail = mapper.readTree(body);
            if ("SUCCESS".equals(detail.path("status").asText()) || "FAILED".equals(detail.path("status").asText())) break;
            Thread.sleep(100);
        }
        assertNotNull(detail);
        assertEquals("SUCCESS", detail.path("status").asText());
        assertEquals(1, detail.path("successCount").asInt());
        assertEquals(1, detail.path("indexCount").asInt());
        assertEquals(1, detail.path("roots").size());
        assertEquals(1, detail.path("stats").path("root").path("total").asInt());
        assertEquals(1, detail.path("stats").path("index").path("total").asInt());
        assertEquals(1, detail.path("stats").path("index").path("processed").asInt());
        assertEquals(1, detail.path("stats").path("guide").path("new").asInt());
        assertEquals(0, detail.path("stats").path("guide").path("changed").asInt());
        assertEquals(1, detail.path("stats").path("attachment").path("total").asInt());
        assertEquals(1, detail.path("stats").path("attachment").path("success").asInt());

        mockMvc.perform(get("/api/collector/runs"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].id").value(runId));

        String guidesBody = mockMvc.perform(get("/api/collector/guides")
                        .param("runId", String.valueOf(runId)).param("changeType", "NEW"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(1))
                .andExpect(jsonPath("$.items[0].changeType").value("NEW"))
                .andReturn().getResponse().getContentAsString();
        long guideId = mapper.readTree(guidesBody).path("items").get(0).path("id").asLong();

        mockMvc.perform(get("/api/collector/sites/bjpolicy/overview"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.site.siteCode").value("bjpolicy"))
                .andExpect(jsonPath("$.site.policyCount").value(1))
                .andExpect(jsonPath("$.reports[0].id").value(runId))
                .andExpect(jsonPath("$.reports[0].stats.guide.new").value(1))
                .andExpect(jsonPath("$.policies.total").value(1))
                .andExpect(jsonPath("$.policies.items[0].latestChangeType").value("NEW"))
                .andExpect(jsonPath("$.policies.items[0].latestRunId").value(runId));

        String guideBody = mockMvc.perform(get("/api/collector/guides/" + guideId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.title").value("北京市政策一"))
                .andExpect(jsonPath("$.attachments[0].downloadStatus").value("SUCCESS"))
                .andExpect(jsonPath("$.markdown").exists())
                .andReturn().getResponse().getContentAsString();
        JsonNode guide = mapper.readTree(guideBody);
        assertTrue(guide.path("markdown").asText().contains("2000 元"));
        String rawKey = guide.path("attachments").get(0).path("rawKey").asText();

        mockMvc.perform(get("/api/collector/objects").param("key", rawKey))
                .andExpect(status().isOk())
                .andExpect(content().bytes("doc-bytes".getBytes(StandardCharsets.UTF_8)));
        mockMvc.perform(get("/api/collector/objects").param("key", "../secret"))
                .andExpect(status().isBadRequest());
        mockMvc.perform(get("/api/collector/errors").param("runId", String.valueOf(runId)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items").isEmpty());
        mockMvc.perform(get("/api/collector/sites"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].siteCode").value("bjpolicy"))
                .andExpect(jsonPath("$[0].policyCount").value(1));
    }

    @Test
    void rejectsInvalidRequestsAndMissingResources() throws Exception {
        mockMvc.perform(post("/api/collector/runs")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"siteCode\":\"unknown\",\"limit\":1}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").exists());
        mockMvc.perform(get("/api/collector/runs/999999"))
                .andExpect(status().isNotFound());
        mockMvc.perform(get("/api/collector/guides/999999"))
                .andExpect(status().isNotFound());
        mockMvc.perform(post("/api/collector/runs/999999/stop"))
                .andExpect(status().isNotFound());
    }

    private static HttpTransport.Response text(int status, String contentType, String body) {
        return new HttpTransport.Response(status, contentType, body.getBytes(StandardCharsets.UTF_8));
    }
}

package io.github.heartfire.policytong.crawler;

import io.github.heartfire.policytong.crawler.manifest.CrawlArtifacts;
import io.github.heartfire.policytong.crawler.site.AdaptiveThrottle;
import io.github.heartfire.policytong.crawler.site.CrawlMetricsContext;
import io.github.heartfire.policytong.crawler.site.SiteAdapter;
import io.github.heartfire.policytong.crawler.site.SiteFetchException;
import io.github.heartfire.policytong.crawler.site.bjpersonal.BjPersonalAdapter;
import io.github.heartfire.policytong.crawler.site.bjpersonal.BjPersonalConfig;
import io.github.heartfire.policytong.crawler.site.bjpolicy.HttpTransport;
import io.github.heartfire.policytong.crawler.storage.LocalCrawlObjectStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/** 错误分类、请求级指标与对账摘要的回归测试（不依赖数据库）。 */
class CrawlObservabilityTest {
    @TempDir Path root;
    private static final String LIST_URL = "https://banshi.beijing.gov.cn/subject/minshengfuwu/minshengfuwu.html";
    private static final String API_BASE = "https://www.beijing.gov.cn/so/bjzwfw_window/seek-app-api/";
    private static final String GUIDE_URL =
            "https://banshi.beijing.gov.cn/pubtask/task/1/110101000000/8aeafcf7-4a54-449c-8ada-f2099df211e2.html?locationCode=110101000000";

    @Test
    void adaptiveThrottleBacksOffOnBlockedAndRecoversOnSuccess() {
        AdaptiveThrottle throttle = new AdaptiveThrottle(() -> 10, 1_000);
        assertEquals(10, throttle.currentDelayMs("example.test"));
        throttle.onBlocked("example.test");
        assertEquals(20, throttle.currentDelayMs("example.test"));
        throttle.onResponse("example.test", 429);
        assertEquals(40, throttle.currentDelayMs("example.test"));
        throttle.onSuccess("example.test");
        assertEquals(32, throttle.currentDelayMs("example.test"));
        // 不同域名互不影响
        assertEquals(10, throttle.currentDelayMs("other.test"));
    }

    @Test
    void blockedListRetriesAndRecordsBlockedErrorMetrics() throws Exception {
        FakeTransport transport = new FakeTransport();
        transport.getStatus = 403;
        var adapter = adapter(transport);
        CrawlMetricsContext.start(101L, "bjpersonal");
        try {
            var ex = assertThrows(SiteFetchException.class, () -> adapter.fetchIndex(5));
            assertEquals(SiteFetchException.ErrorType.BLOCKED, ex.errorType());
            assertEquals(3, transport.getCalls.get());
            var summary = CrawlMetricsContext.summary();
            assertEquals(3, summary.get("requests"));
            assertEquals(2, summary.get("retries"));
            @SuppressWarnings("unchecked")
            Map<String, Integer> errors = (Map<String, Integer>) summary.get("errorBreakdown");
            assertEquals(3, errors.get("BLOCKED"));
            var metrics = CrawlMetricsContext.drain();
            assertEquals(3, metrics.size());
            assertEquals("INDEX", metrics.get(0).stage());
            assertEquals("BLOCKED", metrics.get(0).errorType());
            assertEquals(403, metrics.get(0).httpStatus());
        } finally {
            CrawlMetricsContext.stop();
        }
    }

    @Test
    void clientErrorDoesNotRetryAndIsClassified() throws Exception {
        FakeTransport transport = new FakeTransport();
        transport.getStatus = 404;
        var adapter = adapter(transport);
        var ex = assertThrows(SiteFetchException.class, () -> adapter.fetchIndex(5));
        assertEquals(SiteFetchException.ErrorType.HTTP_4XX, ex.errorType());
        assertEquals(1, transport.getCalls.get());
    }

    @Test
    void emptyGuidePageIsClassifiedAsEmpty() throws Exception {
        FakeTransport transport = new FakeTransport();
        transport.getBody = new byte[0];
        var adapter = adapter(transport);
        var ex = assertThrows(SiteFetchException.class, () -> adapter.crawlGuide(guideItem(), "b1"));
        assertEquals(SiteFetchException.ErrorType.EMPTY, ex.errorType());
    }

    @Test
    void malformedGuidePageIsClassifiedAsParse() throws Exception {
        FakeTransport transport = new FakeTransport();
        transport.getBody = "<html><body><script>var x = 1;</script></body></html>".getBytes(StandardCharsets.UTF_8);
        var adapter = adapter(transport);
        var ex = assertThrows(SiteFetchException.class, () -> adapter.crawlGuide(guideItem(), "b1"));
        assertEquals(SiteFetchException.ErrorType.PARSE, ex.errorType());
    }

    @Test
    void collectsRequestMetricsAndReconciliationDuringIndexAndGuide() throws Exception {
        FakeTransport transport = new FakeTransport();
        transport.getBodies.put(LIST_URL, listHtml().getBytes(StandardCharsets.UTF_8));
        transport.getBodies.put(GUIDE_URL, guideHtml().getBytes(StandardCharsets.UTF_8));
        transport.postBodies.put("110000000000",
                "{\"ok\":true,\"data\":{\"total\":0,\"docs\":[],\"aggs\":[{\"dict\":{\"110101000000\":\"东城区\"}}]}}");
        transport.postBodies.put("110101000000", """
                {"ok":true,"data":{"total":1,"docs":[{"titleO":"个人就业登记","url":"%s"}],"aggs":[]}}
                """.formatted(GUIDE_URL));
        transport.postBodies.put("area", """
                {"ok":true,"data":{"code":"110000000000","name":"北京市","childNode":[
                  {"code":"110101000000","name":"东城区","childNode":[
                    {"code":"110101004000","name":"东城区安定门街道","childNode":[]}]}]}}
                """);
        var adapter = adapter(transport);

        CrawlMetricsContext.start(202L, "bjpersonal");
        try {
            List<SiteAdapter.IndexItem> items = adapter.fetchIndex(10);
            assertEquals(1, items.size());
            SiteAdapter.CrawledGuide crawled = adapter.crawlGuide(items.get(0), "batch-metrics");
            assertNotNull(crawled.entry().markdown());
            Map<String, Object> recon = CrawlMetricsContext.reconciliation();
            assertEquals(1, ((Number) recon.get("columnTotal")).intValue());
            assertEquals(1, ((Number) recon.get("filteredSubjects")).intValue());
            assertEquals(1, ((Number) recon.get("modalSubjects")).intValue());
            assertEquals(0, ((Number) recon.get("skippedDirect")).intValue());
            assertEquals(1, ((Number) recon.get("districtTotalSum")).intValue());
            assertEquals(1, ((Number) recon.get("discoveredDocs")).intValue());
            assertEquals(1, ((Number) recon.get("uniqueItems")).intValue());
            assertEquals(0, ((Number) recon.get("duplicateUrls")).intValue());

            Map<String, Object> summary = CrawlMetricsContext.summary();
            assertTrue(((Number) summary.get("requests")).intValue() >= 4);
            assertTrue(summary.containsKey("errorBreakdown"));
            assertTrue(summary.containsKey("latencyMs"));
            @SuppressWarnings("unchecked")
            Map<String, Object> latency = (Map<String, Object>) summary.get("latencyMs");
            assertTrue(latency.containsKey("p95"));
            @SuppressWarnings("unchecked")
            Map<String, Object> perHost = (Map<String, Object>) summary.get("perHost");
            assertTrue(perHost.containsKey("banshi.beijing.gov.cn"));
            assertTrue(perHost.containsKey("www.beijing.gov.cn"));

            var metrics = CrawlMetricsContext.drain();
            assertTrue(metrics.stream().anyMatch(m -> "INDEX".equals(m.stage()) && "http-post".equals(m.strategy())));
            assertTrue(metrics.stream().anyMatch(m -> "GUIDE".equals(m.stage()) && "http-get".equals(m.strategy())));
            assertTrue(metrics.stream().allMatch(m -> m.urlHash().matches("[0-9a-f]{64}")));
            // drain 后清空，summary 归零
            assertEquals(0, CrawlMetricsContext.summary().get("requests"));
        } finally {
            CrawlMetricsContext.stop();
        }
    }

    private BjPersonalAdapter adapter(FakeTransport transport) throws IOException {
        var store = new LocalCrawlObjectStore(root.resolve("store"));
        var config = new BjPersonalConfig(LIST_URL, API_BASE, Set.of("www.beijing.gov.cn", "banshi.beijing.gov.cn"),
                List.of("就业"), 0, 0, 1_000);
        return new BjPersonalAdapter(config, transport, new CrawlArtifacts(store));
    }

    private static SiteAdapter.IndexItem guideItem() {
        return new SiteAdapter.IndexItem("《就业创业证》申领", GUIDE_URL,
                "8aeafcf7-4a54-449c-8ada-f2099df211e2", GUIDE_URL, "b".repeat(64), "就业");
    }

    private static String listHtml() {
        return """
                <html><body>
                <div class="bs-box"><h1><span>就业</span></h1><ul>
                  <li class="item-link show-modal" title="个人就业登记" taskName="个人就业登记" hre="" systemid="sys-1">个人就业登记</li>
                </ul></div>
                </body></html>
                """;
    }

    private static String guideHtml() {
        return """
                <html><head><title>个人就业登记</title></head><body>
                <span class="dtaskName">个人就业登记</span>
                <span class="ddeptName">北京市东城区人民政府安定门街道办事处</span>
                <div class="basic-main"><table><tr><td class="td-name">事项类型</td><td>公共服务</td></tr></table></div>
                <script>
                var dataJsonText = {"VERSION":"20260116"};
                var material = [{"M_INDEX":"一","M_NAME":"居民身份证","G_SUMMARY":"原件1份"}];
                var process = {"CONTENT":"申请→受理→办结","itemProcessSubList":[]};
                var result = []; var law = []; var feeproject = []; var isFee = '0';
                var question = []; var attachment = [];
                var addr = [{"ORG_NAME":"安定门街道政务服务中心","ADDR_CONTENT":"分司厅胡同41号"}];
                </script></body></html>
                """;
    }

    private static final class FakeTransport implements HttpTransport {
        int getStatus = 200;
        byte[] getBody = "<html></html>".getBytes(StandardCharsets.UTF_8);
        final Map<String, byte[]> getBodies = new LinkedHashMap<>();
        final Map<String, String> postBodies = new LinkedHashMap<>();
        final AtomicInteger getCalls = new AtomicInteger();

        @Override
        public Response get(String url) {
            getCalls.incrementAndGet();
            byte[] body = getBodies.getOrDefault(url, getBody);
            return new Response(getStatus, "text/html; charset=utf-8", body);
        }

        @Override
        public Response postForm(String url, String formBody) {
            String key;
            if (url.endsWith("area/query")) {
                key = "area";
            } else {
                key = "unknown";
                for (String pair : formBody.split("&")) {
                    if (pair.startsWith("locationCode=")) key = pair.substring("locationCode=".length());
                }
            }
            String body = postBodies.getOrDefault(key, "{\"ok\":true,\"data\":{\"total\":0,\"docs\":[],\"aggs\":[]}}");
            return new Response(200, "application/json; charset=utf-8", body.getBytes(StandardCharsets.UTF_8));
        }
    }
}

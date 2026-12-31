package io.github.heartfire.policytong.crawler;

import io.github.heartfire.policytong.crawler.manifest.CrawlArtifacts;
import io.github.heartfire.policytong.crawler.service.GuideCaptureService;
import io.github.heartfire.policytong.crawler.site.bjpolicy.BeijingConfig;
import io.github.heartfire.policytong.crawler.site.bjpolicy.BeijingPolicyAdapter;
import io.github.heartfire.policytong.crawler.http.HttpTransport;
import io.github.heartfire.policytong.crawler.storage.LocalCrawlObjectStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class BeijingPolicyAdapterTest {
    @TempDir Path root;
    private static final String LIST_URL = "https://www.beijing.gov.cn/zhengce/ztfl/list";
    private static final String DETAIL_URL = "https://www.beijing.gov.cn/zhengce/zhengcefagui/202601/t20260105_4400940.html";
    private static final String DOC_URL = "https://www.beijing.gov.cn/files/P020.doc";
    private static final String IMAGE_URL = "https://www.beijing.gov.cn/zhengce/zhengcefagui/202601/img/chart.png";
    private static final String MISSING_URL = "https://www.beijing.gov.cn/zhengce/zhengcefagui/202601/files/missing.pdf";

    @Test
    void fetchesLatestAcrossPagesAndRespectsLimit() throws Exception {
        Map<String, HttpTransport.Response> responses = new LinkedHashMap<>();
        responses.put(LIST_URL + "?page=1", json("""
                {"cpage":1,"totalPage":2,"docList":[
                  {"title":"政策一","url":"https://www.beijing.gov.cn/zhengce/zhengcefagui/202601/t20260105_4400940.html"},
                  {"title":"政策二","url":"https://www.beijing.gov.cn/zhengce/zhengcefagui/202601/t20260104_4400800.html"}]}
                """));
        responses.put(LIST_URL + "?page=2", json("""
                {"cpage":2,"totalPage":2,"docList":[
                  {"title":"政策三","url":"https://www.beijing.gov.cn/zhengce/zhengcefagui/202601/t20260103_4400700.html"}]}
                """));
        var transport = new FakeTransport(responses);
        var adapter = adapter(transport);
        var two = adapter.fetchLatest(2);
        assertEquals(2, two.size());
        assertEquals("4400940", two.get(0).externalId());
        assertEquals(0, transport.calls.getOrDefault(LIST_URL + "?page=2", new AtomicInteger()).get());

        var three = adapter.fetchLatest(3);
        assertEquals(3, three.size());
        assertEquals("4400700", three.get(2).externalId());
        assertEquals(1, transport.calls.get(LIST_URL + "?page=2").get());
    }

    @Test
    void crawlsItemUploadsAttachmentsKeepFailuresAndBuildManifestMarkdown() throws Exception {
        String detailHtml = """
                <html><head><title>北京市测试政策</title></head><body>
                <ul class="doc-info clearfix">
                  <li>[主题分类]<span>综合政务</span></li>
                  <li>[发文机构]<span>北京市人民政府</span></li>
                  <li>[成文日期]<span>2026年01月01日</span></li>
                  <li>[发文字号]<span><span class="fwzhdz">京政发</span><span class="fwzhnf">〔2026〕</span><span class="fwzhxh">1号</span></span></li>
                  <li>[发布日期]<span>2026-01-05</span></li>
                  <li>[有效性]<span>是</span></li>
                </ul>
                <div class="mainTextBox">
                  <h1>北京市测试政策</h1>
                  <p>正文第一段，补贴标准为每月 2000 元。</p>
                  <p><a href="/files/P020.doc">附件：补贴标准</a>
                     <a href="./files/missing.pdf">失败附件</a>
                     <a href="https://www.beijing.gov.cn/zhengce/other.html">外部链接</a></p>
                  <img src="./img/chart.png" title="一图读懂">
                </div>
                </body></html>
                """;
        byte[] docBytes = "fake-doc-bytes".getBytes(StandardCharsets.UTF_8);
        byte[] imageBytes = "fake-image-bytes".getBytes(StandardCharsets.UTF_8);
        Map<String, HttpTransport.Response> responses = new LinkedHashMap<>();
        responses.put(LIST_URL + "?page=1", json("""
                {"cpage":1,"totalPage":1,"docList":[
                  {"title":"北京市测试政策","url":"https://www.beijing.gov.cn/zhengce/zhengcefagui/202601/t20260105_4400940.html"}]}
                """));
        responses.put(DETAIL_URL, new HttpTransport.Response(200, "text/html; charset=utf-8",
                detailHtml.getBytes(StandardCharsets.UTF_8)));
        responses.put(DOC_URL, new HttpTransport.Response(200, "application/msword", docBytes));
        responses.put(IMAGE_URL, new HttpTransport.Response(200, "image/png", imageBytes));
        FakeTransport transport = new FakeTransport(responses);
        var adapter = adapter(transport);
        var item = adapter.fetchIndex(1).get(0);
        var store = new LocalCrawlObjectStore(root.resolve("store"));
        var crawled = new GuideCaptureService(new CrawlArtifacts(store)).capture(adapter, item, "bj-test-001");
        var entry = crawled.entry();

        assertEquals("2.0", entry.schema_version());
        assertEquals("beijing-gov-policy", entry.source_id());
        assertEquals("bj-test-001", entry.batch_id());
        assertEquals("4400940", entry.external_id());
        assertEquals("京政发〔2026〕1号", entry.document_no());
        assertEquals(java.util.List.of("北京市人民政府"), entry.issuing_organs());
        assertEquals("2026-01-01", entry.written_time());
        assertEquals("2026-01-05", entry.publish_time());
        assertEquals("VALID", entry.validity_status());
        assertEquals("北京市", entry.region());
        assertEquals(3, entry.links().size());

        var image = entry.links().get(0);
        assertEquals("content_image", image.relation_hint());
        assertEquals("success", image.download_status());
        assertEquals("raw/files/" + CrawlArtifacts.sha256(imageBytes) + ".bin", image.raw_path());
        assertEquals("{{attachment:" + CrawlArtifacts.sha256(imageBytes) + "}}", image.placeholder());
        var doc = entry.links().get(1);
        assertEquals("annex", doc.relation_hint());
        assertEquals("success", doc.download_status());
        assertEquals(CrawlArtifacts.sha256(docBytes), doc.raw_sha256());
        var failed = entry.links().get(2);
        assertEquals("failed", failed.download_status());
        assertNull(failed.raw_path());
        assertNotNull(failed.error_message());
        assertTrue(transport.calls.get(MISSING_URL).get() >= 1);
        assertEquals(3, transport.calls.get(MISSING_URL).get());

        assertTrue(store.exists(entry.raw_page().raw_path()));
        assertNotNull(entry.normalized_html());
        assertNotNull(entry.markdown());
        assertTrue(store.exists(entry.normalized_html().path()));
        assertTrue(store.exists(entry.markdown().path()));
        String normalizedHtml = new String(store.get(entry.normalized_html().path()), StandardCharsets.UTF_8);
        assertTrue(normalizedHtml.contains("<article>"));
        assertTrue(normalizedHtml.contains("正文第一段"));
        String markdown = new String(store.get(entry.markdown().path()), StandardCharsets.UTF_8);
        assertTrue(markdown.contains("正文第一段"));
        assertTrue(markdown.contains("{{attachment:"));
        assertEquals("bjpolicy-detail-v1", entry.extra().get("parserRecipe"));
        assertArrayEquals(docBytes, store.get(doc.raw_path()));
        assertArrayEquals(imageBytes, store.get(image.raw_path()));
    }

    private BeijingPolicyAdapter adapter(FakeTransport transport) {
        var config = new BeijingConfig(LIST_URL, "www.beijing.gov.cn", 0, 0, 1_000, 20, 100_000);
        return new BeijingPolicyAdapter(config, transport, config::intervalMinMs);
    }

    private static HttpTransport.Response json(String text) {
        return new HttpTransport.Response(200, "application/json; charset=utf-8", text.getBytes(StandardCharsets.UTF_8));
    }

    private static final class FakeTransport implements HttpTransport {
        private final Map<String, Response> responses;
        final Map<String, AtomicInteger> calls = new ConcurrentHashMap<>();

        FakeTransport(Map<String, Response> responses) {
            this.responses = responses;
        }

        @Override
        public Response get(String url) throws IOException {
            calls.computeIfAbsent(url, k -> new AtomicInteger()).incrementAndGet();
            Response response = responses.get(url);
            if (response == null) throw new IOException("connection failed: " + url);
            return response;
        }

        @Override
        public StreamResponse getStream(String url) throws IOException {
            calls.computeIfAbsent(url, k -> new AtomicInteger()).incrementAndGet();
            Response response = responses.get(url);
            if (response == null) throw new IOException("connection failed: " + url);
            byte[] body = response.body() == null ? new byte[0] : response.body();
            return new StreamResponse(response.status(), response.contentType(), body.length,
                    new java.io.ByteArrayInputStream(body));
        }
    }
}

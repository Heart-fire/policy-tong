package io.github.heartfire.policytong.crawler;

import io.github.heartfire.policytong.crawler.manifest.CrawlArtifacts;
import io.github.heartfire.policytong.crawler.service.GuideCaptureService;
import io.github.heartfire.policytong.crawler.site.SiteAdapter;
import io.github.heartfire.policytong.crawler.site.bjpersonal.BjPersonalAdapter;
import io.github.heartfire.policytong.crawler.site.bjpersonal.BjPersonalConfig;
import io.github.heartfire.policytong.crawler.site.bjpersonal.BjPersonalGuideParser;
import io.github.heartfire.policytong.crawler.site.bjpersonal.BjPersonalListParser;
import io.github.heartfire.policytong.crawler.transfer.StreamingAttachmentDownloader;
import io.github.heartfire.policytong.crawler.http.HttpTransport;
import io.github.heartfire.policytong.crawler.storage.LocalCrawlObjectStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.jupiter.api.Assertions.*;

class BjPersonalSiteTest {
    @TempDir Path root;

    private static final String LIST_URL = "https://banshi.beijing.gov.cn/subject/minshengfuwu/minshengfuwu.html";
    private static final String API_BASE = "https://www.beijing.gov.cn/so/bjzwfw_window/seek-app-api/";
    private static final String GUIDE_URL =
            "https://banshi.beijing.gov.cn/pubtask/task/1/110101004000/8aeafcf7-4a54-449c-8ada-f2099df211e2.html?locationCode=110101004000";

    @Test
    void listParserFiltersEmploymentAndDistinguishesDirectItems() {
        String html = """
                <html><body>
                <div class="bs-box"><h1><span>就业</span></h1><ul>
                  <li class="item-link show-modal" title="《就业创业证》申领" taskName="《就业创业证》申领" hre="" systemid="sys-1">《就业创业证》申领</li>
                  <li class="item-link direct-link show-modal" title="灵活就业“一件事”" taskName="灵活就业“一件事”" hre="https://banshi.beijing.gov.cn/pubtask/bhyjs/lhjy/lhjyjd.html" systemid="sys-2">灵活就业“一件事”</li>
                </ul></div>
                <div class="bs-box"><h1><span>教育</span></h1><ul>
                  <li class="item-link show-modal" title="小学教师资格认定" taskName="小学教师资格认定" hre="">小学教师资格认定</li>
                </ul></div>
                </body></html>
                """;
        var parser = new BjPersonalListParser();
        var all = parser.parse(html);
        assertEquals(3, all.size());
        var employment = parser.filterCategory(all, List.of("就业"));
        assertEquals(2, employment.size());
        assertFalse(employment.get(0).direct());
        assertEquals("《就业创业证》申领", employment.get(0).taskName());
        assertTrue(employment.get(1).direct());
        assertEquals("https://banshi.beijing.gov.cn/pubtask/bhyjs/lhjy/lhjyjd.html", employment.get(1).directUrl());
    }

    @Test
    void guideParserBuildsMarkdownAndNormalizedHtmlFromEmbeddedData() {
        String html = guideHtml("个人就业登记");
        var parsed = new BjPersonalGuideParser().parse(html, GUIDE_URL, "个人就业登记");
        assertEquals("个人就业登记", parsed.title());
        assertEquals("北京市东城区人民政府安定门街道办事处", parsed.source());
        assertTrue(parsed.normalizedHtml().startsWith("<article>"));
        assertTrue(parsed.normalizedHtml().contains("<h2>申请材料</h2>"));
        String md = parsed.markdown();
        assertTrue(md.startsWith("# 个人就业登记"));
        assertTrue(md.contains("## 受理条件"));
        assertTrue(md.contains("年龄符合要求"));
        assertTrue(md.contains("## 申请材料"));
        assertTrue(md.contains("居民身份证"));
        assertTrue(md.contains("## 办理流程"));
        assertTrue(md.contains("申请→受理→办结"));
        assertTrue(md.contains("## 设定依据"));
        assertTrue(md.contains("《中华人民共和国就业促进法》"));
        assertTrue(md.contains("## 收费依据及标准"));
        assertTrue(md.contains("不收费"));
        assertTrue(md.contains("## 常见问题"));
        assertTrue(md.contains("线上办理"));
        assertTrue(md.contains("## 办理地点"));
        assertTrue(md.contains("安定门街道政务服务中心"));
        assertTrue(md.contains("https://banshi.beijing.gov.cn/pubtask/download/doc1.png"));
        assertEquals(1, parsed.attachments().size());
        assertTrue(md.contains("- 办件类型：承诺件"));
        assertTrue(md.contains("- 到现场次数：0"));
        assertTrue(md.contains("- 法定办结时限：22工作日"));
        assertTrue(md.contains("- 承诺办结时限：22工作日"));
        assertTrue(md.contains("- 承诺办结时限说明：制作时间不超过30个自然日（换算为22个工作日）。"));
        assertTrue(md.contains("- 咨询方式：咨询电话：（010）64067350"));
        assertFalse(md.contains("好差评"));
        assertFalse(md.contains("指南意见征集"));
        assertFalse(md.contains("查看所有评价"));
        assertFalse(md.contains("【展开】"));
        assertFalse(md.contains("查看详情"));
        assertFalse(parsed.normalizedHtml().contains("好差评"));
        assertTrue(parsed.normalizedHtml().contains("办件类型"));
        assertTrue(parsed.normalizedHtml().contains("<h2>收费依据及标准</h2><p>不收费</p>"));
    }

    @Test
    void guideParserKeepsPublicResultAndFeeFieldsInBothFormats() {
        String html = """
                <script>
                var result = [{"ID":123,"TASKGUID":"internal-task","RESULTNAME":"就业创业证",
                  "RESULTTYPE":"05","RESULTTYPE_EXP":"电子证书","RESULT_LIMIT":"9",
                  "EFFECTIVEDATE_EXP":"按证书注明","DOC_NAME":"备用样本.jpg",
                  "systemDocument":{"DOC_ID":"internal-doc","DOC_NAME":"就业创业证.jpg"}}];
                var feeproject = [{"SYSTEM_ID":"internal-system","FEENAME":"证照工本费","FEESTAND":"10元",
                  "DATAJSONTEXT":{"BYLAW":"收费管理规定","CD_BATCH":"internal-batch"},"ISDESC":"1",
                  "FEEREDUCTIONSITUATION":"困难人员","DESCEXPLAIN":"减免规定"},
                  {"FEENAME":"邮寄费","DATAJSONTEXT":"{\\"BYLAW\\":\\"邮寄收费规定\\"}"},
                  {"FEENAME":"补办费","DATAJSONTEXT":"无效 JSON"}];
                var isFee = '1';
                </script>
                """;
        var parsed = new BjPersonalGuideParser().parse(html, GUIDE_URL, "证件申领");
        for (String body : List.of(parsed.markdown(), parsed.normalizedHtml())) {
            assertTrue(body.contains("结果名称：就业创业证"));
            assertTrue(body.contains("结果文书类型：其他（电子证书）"));
            assertTrue(body.contains("结果样本：就业创业证.jpg"));
            assertTrue(body.contains("有效时间：按证书注明"));
            assertTrue(body.contains("收费标准：10元"));
            assertTrue(body.contains("收费依据：收费管理规定"));
            assertTrue(body.contains("收费依据：邮寄收费规定"));
            assertTrue(body.contains("减免收费情形：困难人员"));
            assertTrue(body.contains("收费项目名称：补办费"));
            assertFalse(body.contains("备用样本.jpg"));
            assertFalse(body.contains("internal-"));
            assertFalse(body.contains("DATAJSONTEXT"));
            assertFalse(body.contains("无效 JSON"));
        }
    }

    @Test
    void adapterExpandsDistrictGuidesAndCrawlsMarkdownIntoStore() throws Exception {
        String listHtml = """
                <html><body>
                <div class="bs-box"><h1><span>就业</span></h1><ul>
                  <li class="item-link show-modal" title="个人就业登记" taskName="个人就业登记" hre="" systemid="sys-1">个人就业登记</li>
                  <li class="item-link direct-link show-modal" title="失业服务“一件事”" taskName="失业服务“一件事”" hre="https://banshi.beijing.gov.cn/pubtask/bhyjs/syfw/syfw.html" systemid="sys-2">失业服务“一件事”</li>
                </ul></div>
                <div class="bs-box"><h1><span>教育</span></h1><ul>
                  <li class="item-link show-modal" title="小学教师资格认定" taskName="小学教师资格认定" hre="">小学教师资格认定</li>
                </ul></div>
                </body></html>
                """;
        String md5 = md5Upper("个人就业登记");
        FakeTransport transport = new FakeTransport();
        transport.responses.put(LIST_URL, new HttpTransport.Response(200, "text/html; charset=utf-8",
                listHtml.getBytes(StandardCharsets.UTF_8)));
        transport.responses.put(GUIDE_URL, new HttpTransport.Response(200, "text/html; charset=utf-8",
                guideHtml("个人就业登记").getBytes(StandardCharsets.UTF_8)));
        String attachmentUrl = "https://banshi.beijing.gov.cn/pubtask/download/doc1.png";
        byte[] attachmentBytes = new byte[]{1, 2, 3, 4};
        transport.streams.put(attachmentUrl, attachmentBytes);
        // 市级查询返回区划字典
        transport.forms.put("110000000000", """
                {"ok":true,"data":{"total":0,"docs":[],"aggs":[{"dict":{"110101000000":"东城区"}}]}}
                """);
        // 东城区返回 1 条指南
        transport.forms.put("110101000000", """
                {"ok":true,"data":{"total":1,"docs":[{"titleO":"个人就业登记",
                "url":"%s","myValues":{"prep":{"sx":{"xian":"东城区","xiang":"东城区安定门街道"}}}}],
                "aggs":[]}}
                """.formatted(GUIDE_URL));
        transport.areaJson = """
                {"ok":true,"data":{"code":"110000000000","name":"北京市","childNode":[
                  {"code":"110101000000","name":"东城区","childNode":[
                    {"code":"110101004000","name":"东城区安定门街道","childNode":[]}]}]}}
                """;

        var store = new LocalCrawlObjectStore(root.resolve("store"));
        var config = new BjPersonalConfig(LIST_URL, API_BASE, Set.of("www.beijing.gov.cn", "banshi.beijing.gov.cn"),
                List.of("就业"), 0, 0, 1_000);
        var adapter = new BjPersonalAdapter(config, transport);

        List<SiteAdapter.IndexItem> index = adapter.fetchIndex(10);
        assertEquals(1, index.size());
        SiteAdapter.IndexItem item = index.get(0);
        assertEquals("个人就业登记", item.title());
        assertEquals(GUIDE_URL, item.url());
        assertEquals("就业", item.category());
        assertEquals("8aeafcf7-4a54-449c-8ada-f2099df211e2", item.externalId());
        assertTrue(transport.formBodies.stream().anyMatch(b -> b.contains("md5Title=" + md5)));

        var crawled = new GuideCaptureService(new CrawlArtifacts(store)).capture(adapter, item, "bjpersonal-test-001");
        var entry = crawled.entry();
        assertEquals("beijing-personal-service", entry.source_id());
        assertEquals("bjpersonal", adapter.siteCode());
        assertEquals("个人就业登记", entry.title());
        assertEquals("就业", entry.category());
        assertEquals("北京市^东城区^安定门街道", entry.region());
        assertEquals("北京市东城区人民政府安定门街道办事处", entry.source());
        assertNotNull(entry.normalized_html());
        assertNotNull(entry.markdown());
        assertTrue(store.exists(entry.raw_page().raw_path()));
        assertTrue(store.exists(entry.normalized_html().path()));
        assertTrue(store.exists(entry.markdown().path()));
        String markdown = new String(store.get(entry.markdown().path()), StandardCharsets.UTF_8);
        assertTrue(markdown.contains("## 申请材料"));
        assertTrue(markdown.contains("## 设定依据"));
        assertEquals(1, entry.links().size());
        assertEquals("success", entry.links().get(0).download_status());
        String expectedSha = CrawlArtifacts.sha256(attachmentBytes);
        assertEquals("raw/files/" + expectedSha + ".bin", entry.links().get(0).raw_path());
        assertEquals(expectedSha, entry.links().get(0).raw_sha256());
        assertEquals(4L, entry.links().get(0).raw_bytes());
        assertTrue(store.exists(entry.links().get(0).raw_path()));
        assertTrue(crawled.attachmentErrors().isEmpty());
    }

    @Test
    void adapterOnlyExpandsConfiguredDistrict() throws Exception {
        String listHtml = """
                <html><body>
                <div class="bs-box"><h1><span>就业</span></h1><ul>
                  <li class="item-link show-modal" title="个人就业登记" taskName="个人就业登记" hre="" systemid="sys-1">个人就业登记</li>
                </ul></div>
                </body></html>
                """;
        String haidianUrl = "https://banshi.beijing.gov.cn/pubtask/task/1/110108000000/"
                + "642b5ce2-e6c7-4b32-9925-1bcb85f16762.html?locationCode=110108000000";
        FakeTransport transport = new FakeTransport();
        transport.responses.put(LIST_URL, new HttpTransport.Response(200, "text/html; charset=utf-8",
                listHtml.getBytes(StandardCharsets.UTF_8)));
        transport.forms.put("110000000000", """
                {"ok":true,"data":{"total":0,"docs":[],"aggs":[{"dict":{"110101000000":"东城区","110108000000":"海淀区"}}]}}
                """);
        transport.forms.put("110101000000", """
                {"ok":true,"data":{"total":1,"docs":[{"titleO":"东城区指南","url":"%s"}],"aggs":[]}}
                """.formatted(GUIDE_URL));
        transport.forms.put("110108000000", """
                {"ok":true,"data":{"total":1,"docs":[{"titleO":"海淀区指南","url":"%s"}],"aggs":[]}}
                """.formatted(haidianUrl));

        var config = new BjPersonalConfig(LIST_URL, API_BASE, Set.of("www.beijing.gov.cn", "banshi.beijing.gov.cn"),
                List.of("就业"), List.of("110108000000"), 0, 0, 1_000, 20, 100_000_000L);
        var adapter = new BjPersonalAdapter(config, transport);

        List<SiteAdapter.IndexItem> index = adapter.fetchIndex(50);
        assertEquals(1, index.size());
        assertEquals(haidianUrl, index.get(0).url());
        assertTrue(transport.formBodies.stream().anyMatch(b -> b.contains("locationCode=110108000000")));
        assertFalse(transport.formBodies.stream().anyMatch(b -> b.contains("locationCode=110101000000")));
    }

    @Test
    void attachmentDownloaderStreamsToStoreAndRejectsOversizedAttachment() throws Exception {
        var store = new LocalCrawlObjectStore(root.resolve("stream-store"));
        var artifacts = new CrawlArtifacts(store);
        String url = "https://banshi.beijing.gov.cn/pubtask/download/sample.png";
        byte[] payload = "示例附件内容".getBytes(StandardCharsets.UTF_8);
        FakeTransport transport = new FakeTransport();
        transport.streams.put(url, payload);

        var ok = StreamingAttachmentDownloader.download(transport, artifacts, url, 1024, 0);
        assertTrue(ok.success());
        assertEquals(CrawlArtifacts.sha256(payload), ok.rawSha256());
        assertEquals(payload.length, ok.rawBytes());
        assertTrue(store.exists(ok.rawKey()));
        assertArrayEquals(payload, store.get(ok.rawKey()));
        assertEquals("{{attachment:" + ok.rawSha256() + "}}", ok.placeholder());

        var tooLarge = StreamingAttachmentDownloader.download(transport, artifacts, url, 2, 0);
        assertFalse(tooLarge.success());
        assertTrue(tooLarge.errorMessage().contains("超过大小限制"));
        assertEquals(2, transport.streamCalls.get(url).get());
    }

    @Test
    void uploadRetryReusesTempFileWithoutRedownloading() throws Exception {
        var backing = new LocalCrawlObjectStore(root.resolve("retry-store"));
        var store = new FlakyStore(backing, 1, false);
        var artifacts = new CrawlArtifacts(store);
        String url = "https://banshi.beijing.gov.cn/pubtask/download/retry.png";
        byte[] payload = "上传重试示例".getBytes(StandardCharsets.UTF_8);
        FakeTransport transport = new FakeTransport();
        transport.streams.put(url, payload);

        var result = StreamingAttachmentDownloader.download(transport, artifacts, url, 1024, 0);
        assertTrue(result.success());
        assertEquals(1, transport.streamCalls.get(url).get());
        assertEquals(2, store.putStreamCalls);

        var verifyFail = new FlakyStore(new LocalCrawlObjectStore(root.resolve("verify-store")), 0, true);
        var verifyTransport = new FakeTransport();
        verifyTransport.streams.put(url, payload);
        var failed = StreamingAttachmentDownloader.download(verifyTransport,
                new CrawlArtifacts(verifyFail), url, 1024, 0);
        assertFalse(failed.success());
        assertEquals("VERIFY", failed.errorType());
        assertEquals(1, verifyTransport.streamCalls.get(url).get());
        assertEquals(1, verifyFail.putStreamCalls);
    }

    /** 模拟上传失败/校验失败的存储包装。 */
    private static final class FlakyStore implements io.github.heartfire.policytong.crawler.storage.CrawlObjectStore {
        private final io.github.heartfire.policytong.crawler.storage.CrawlObjectStore delegate;
        private final int failUploads;
        private final boolean failVerify;
        int putStreamCalls;

        FlakyStore(io.github.heartfire.policytong.crawler.storage.CrawlObjectStore delegate,
                   int failUploads, boolean failVerify) {
            this.delegate = delegate;
            this.failUploads = failUploads;
            this.failVerify = failVerify;
        }

        @Override public String location() { return delegate.location(); }
        @Override public boolean exists(String key) throws IOException { return delegate.exists(key); }
        @Override public byte[] get(String key) throws IOException { return delegate.get(key); }
        @Override public long size(String key) throws IOException { return delegate.size(key); }
        @Override public void put(String key, byte[] bytes, String contentType) throws IOException {
            delegate.put(key, bytes, contentType);
        }
        @Override public void putStream(String key, InputStream input, long size, String contentType) throws IOException {
            putStreamCalls++;
            if (putStreamCalls <= failUploads) throw new IOException("模拟上传失败");
            delegate.putStream(key, input, size, contentType);
        }
        @Override public void verify(String key, String expectedSha256, long expectedSize) throws IOException {
            if (failVerify) throw new IOException("模拟校验失败");
            delegate.verify(key, expectedSha256, expectedSize);
        }
    }

    private static String guideHtml(String title) {
        return """
                <html><head><title>%s_办事指南</title></head><body>
                <span class="dtaskName">%s</span>
                <span class="ddeptName">北京市东城区人民政府安定门街道办事处</span>
                <div class="good-or-bad clearfix">
                  <ul class="clearfix evaluateUl">
                    <li><p class="evaluateCon">承诺件</p><p class="orName">办件类型</p></li>
                    <li><p class="evaluateCon"><span>0</span></p><p class="orName">到现场次数</p></li>
                    <li><p class="evaluateCon"><span>22</span>工作日</p><p class="orName">法定办结时限</p></li>
                    <li><p class="evaluateCon"><span> 22</span>工作日</p><p class="orName">承诺办结时限</p></li>
                  </ul>
                  <p class="Promise-title"><span class="Promise-text">办件承诺办结时限说明：制作时间不超过30个自然日（换算为22个工作日）。</span><a class="Promise-detail">【查看详情】</a></p>
                  <div class="evaluate-d"><p>好差评</p><span class="num-span">5.0</span>
                    <div class="evaluate-btn"><a class="zhinan">指南意见征集</a><a class="pingjia">查看所有评价</a></div>
                  </div>
                </div>
                <div class="basic-main"><table>
                  <tr><td class="td-name">实施机构</td><td></td><td class="td-name">服务对象</td><td></td></tr>
                  <tr><td class="td-name">事项类型</td><td>公共服务</td><td class="td-name">办理形式</td><td></td></tr>
                  <tr><td class="td-name">受理条件</td><td>年龄符合要求。</td></tr>
                  <tr><td class="td-name">办理时间和地点</td><td colspan="3">安定门街道政务服务中心<span>查看详情</span></td></tr>
                  <tr><td class="td-name">咨询方式</td><td colspan="3">咨询电话：（010）64067350<span>【展开】</span></td></tr>
                </table></div>
                <script>
                var dataJsonText = {"LCT_DOC_ID":"doc1","VERSION":"20260116"};
                var material = [{"M_INDEX":"一","M_NAME":"居民身份证","G_SUMMARY":"原件1份","CERT_OFFICE":"公安机关","ISNEED":"1","AUDIT_POINT":"证件有效"}];
                var process = {"CONTENT":"申请→受理→办结","itemProcessSubList":[{"PHASE_STD_NAME":"申请与受理","PHASE_NAME":"申报","PHASE_LIMIT":1,"PHASE_LIMIT_TYPE":"1","PHASE_APPROVE":"材料齐全","PHASE_RESULT":"受理"}]};
                var result = [];
                var law = [{"LAW_NAME":"中华人民共和国就业促进法","LAW_CODE":"2007年","LAW_CONTENT":"第三十五条","LAW_URL":"https://www.beijing.gov.cn/zhengce/1.html"}];
                var feeproject = []; var isFee = '0';
                var question = [{"QUESTION":"怎么办？","ANSWER":"线上办理"}];
                var attachment = [{"DOC_ID":"doc1","DOC_NAME":"流程图.png","DOC_EXT":"png"}];
                var addr = [{"ORG_NAME":"安定门街道政务服务中心","ADDR_CONTENT":"分司厅胡同41号","HANDLE_TIME":"工作日","TEL_NUMBER":"64067350"}];
                </script></body></html>
                """.formatted(title, title);
    }

    private static String md5Upper(String text) {
        try {
            return HexFormat.of().withUpperCase().formatHex(
                    MessageDigest.getInstance("MD5").digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static final class FakeTransport implements HttpTransport {
        final Map<String, Response> responses = new ConcurrentHashMap<>();
        final Map<String, String> forms = new ConcurrentHashMap<>();
        final List<String> formBodies = new java.util.concurrent.CopyOnWriteArrayList<>();
        final Map<String, byte[]> streams = new ConcurrentHashMap<>();
        final Map<String, java.util.concurrent.atomic.AtomicInteger> streamCalls = new ConcurrentHashMap<>();
        volatile String areaJson = "{}";

        @Override
        public Response get(String url) throws IOException {
            Response r = responses.get(url);
            if (r == null) throw new IOException("connection failed: " + url);
            return r;
        }

        @Override
        public StreamResponse getStream(String url) throws IOException {
            streamCalls.computeIfAbsent(url, k -> new java.util.concurrent.atomic.AtomicInteger()).incrementAndGet();
            byte[] body = streams.get(url);
            if (body == null) return new StreamResponse(404, "text/plain", 0, new ByteArrayInputStream(new byte[0]));
            return new StreamResponse(200, "image/png", body.length, new ByteArrayInputStream(body));
        }

        @Override
        public Response postForm(String url, String formBody) throws IOException {
            formBodies.add(formBody);
            String body;
            if (url.endsWith("area/query")) {
                body = areaJson;
            } else {
                String location = "";
                for (String pair : formBody.split("&")) {
                    if (pair.startsWith("locationCode=")) location = pair.substring("locationCode=".length());
                }
                body = forms.getOrDefault(location, "{\"ok\":true,\"data\":{\"total\":0,\"docs\":[],\"aggs\":[]}}");
            }
            return new Response(200, "application/json; charset=utf-8", body.getBytes(StandardCharsets.UTF_8));
        }
    }
}

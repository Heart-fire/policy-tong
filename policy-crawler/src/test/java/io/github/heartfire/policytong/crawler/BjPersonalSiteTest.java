package io.github.heartfire.policytong.crawler;

import io.github.heartfire.policytong.crawler.manifest.CrawlArtifacts;
import io.github.heartfire.policytong.crawler.site.SiteAdapter;
import io.github.heartfire.policytong.crawler.site.bjpersonal.BjPersonalAdapter;
import io.github.heartfire.policytong.crawler.site.bjpersonal.BjPersonalConfig;
import io.github.heartfire.policytong.crawler.site.bjpersonal.BjPersonalGuideParser;
import io.github.heartfire.policytong.crawler.site.bjpersonal.BjPersonalListParser;
import io.github.heartfire.policytong.crawler.site.bjpolicy.HttpTransport;
import io.github.heartfire.policytong.crawler.storage.LocalCrawlObjectStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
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
        var adapter = new BjPersonalAdapter(config, transport, new CrawlArtifacts(store));

        List<SiteAdapter.IndexItem> index = adapter.fetchIndex(10);
        assertEquals(1, index.size());
        SiteAdapter.IndexItem item = index.get(0);
        assertEquals("个人就业登记", item.title());
        assertEquals(GUIDE_URL, item.url());
        assertEquals("就业", item.category());
        assertEquals("8aeafcf7-4a54-449c-8ada-f2099df211e2", item.externalId());
        assertTrue(transport.formBodies.stream().anyMatch(b -> b.contains("md5Title=" + md5)));

        SiteAdapter.CrawledGuide crawled = adapter.crawlGuide(item, "bjpersonal-test-001");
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
        assertEquals("pending", entry.links().get(0).download_status());
    }

    private static String guideHtml(String title) {
        return """
                <html><head><title>%s_办事指南</title></head><body>
                <span class="dtaskName">%s</span>
                <span class="ddeptName">北京市东城区人民政府安定门街道办事处</span>
                <div class="basic-main"><table>
                  <tr><td class="td-name">实施机构</td><td></td><td class="td-name">服务对象</td><td></td></tr>
                  <tr><td class="td-name">事项类型</td><td>公共服务</td><td class="td-name">办理形式</td><td></td></tr>
                  <tr><td class="td-name">受理条件</td><td>年龄符合要求。</td></tr>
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
        volatile String areaJson = "{}";

        @Override
        public Response get(String url) throws IOException {
            Response r = responses.get(url);
            if (r == null) throw new IOException("connection failed: " + url);
            return r;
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

package io.github.heartfire.policytong.crawler.site.bjpersonal;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.heartfire.policytong.crawler.manifest.CaptureManifestV2;
import io.github.heartfire.policytong.crawler.manifest.CrawlArtifacts;
import io.github.heartfire.policytong.crawler.site.CrawlMetricsContext;
import io.github.heartfire.policytong.crawler.site.RetryBackoff;
import io.github.heartfire.policytong.crawler.site.SiteAdapter;
import io.github.heartfire.policytong.crawler.site.SiteFetchException;
import io.github.heartfire.policytong.crawler.site.bjpolicy.HttpTransport;
import io.github.heartfire.policytong.crawler.storage.CrawlKeys;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 北京个人服务站点适配器（bjpersonal）：
 * 栏目页 → 按栏目过滤（默认「就业」）→ banshi 接口按区展开实施指南 URL → 详情页解析正文与 Markdown。
 */
public final class BjPersonalAdapter implements SiteAdapter {
    private static final Logger log = LoggerFactory.getLogger(BjPersonalAdapter.class);
    public static final String SITE_CODE = "bjpersonal";
    public static final String SOURCE_ID = "beijing-personal-service";
    public static final String SITE_NAME = "北京个人服务";
    public static final String PARSER_RECIPE = "bjpersonal-guide-v1";
    private static final String CITY_CODE = "110000000000";
    private static final int PAGE_SIZE = 20;
    private static final int MAX_PAGES_PER_DISTRICT = 500;
    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** 区划接口不可用时的兜底区级编码（含经济开发区），来自 2026-12-21 实测区划树。 */
    private static final List<String> DEFAULT_DISTRICTS = List.of(
            "110101000000", "110102000000", "110105000000", "110106000000", "110107000000",
            "110108000000", "110109000000", "110111000000", "110112000000", "110113000000",
            "110114000000", "110115000000", "110116000000", "110117000000", "110118000000",
            "110119000000", "110115403000");

    private final BjPersonalConfig config;
    private final HttpTransport transport;
    private final CrawlArtifacts artifacts;
    private final BjPersonalListParser listParser = new BjPersonalListParser();
    private final BjPersonalGuideParser guideParser = new BjPersonalGuideParser();
    private final ConcurrentHashMap<String, String> regionCache = new ConcurrentHashMap<>();
    private volatile Map<String, String> areaCodeToPath;
    private volatile long lastRequestNanos;

    public BjPersonalAdapter(BjPersonalConfig config, HttpTransport transport, CrawlArtifacts artifacts) {
        this.config = config;
        this.transport = transport;
        this.artifacts = artifacts;
    }

    @Override
    public String siteCode() {
        return SITE_CODE;
    }

    @Override
    public String sourceId() {
        return SOURCE_ID;
    }

    @Override
    public String siteName() {
        return SITE_NAME;
    }

    @Override
    public String rootUrl() {
        return config.listUrl();
    }

    @Override
    public List<IndexItem> fetchIndex(int limit) throws IOException, InterruptedException {
        if (limit < 1 || limit > 10_000) throw new IllegalArgumentException("目标数量必须为 1 至 10000");
        HttpTransport.Response listResp = getWithRetry(config.listUrl(), "INDEX");
        if (listResp.status() < 200 || listResp.status() >= 300) {
            throw SiteFetchException.forStatus("北京个人服务栏目页", listResp.status());
        }
        String listHtml = new String(listResp.body() == null ? new byte[0] : listResp.body(), StandardCharsets.UTF_8);
        List<BjPersonalModels.SubjectItem> all;
        try {
            all = listParser.parse(listHtml);
        } catch (RuntimeException e) {
            throw new SiteFetchException(SiteFetchException.ErrorType.PARSE, "栏目页解析失败：" + e.getMessage(), e);
        }
        List<BjPersonalModels.SubjectItem> subjects = listParser.filterCategory(all, config.categories());
        int modalSubjects = (int) subjects.stream().filter(s -> !s.direct()).count();
        log.info("【个人服务列表】栏目总数={} 过滤条件={} 命中事项={}（弹框项={}）", all.size(), config.categories(),
                subjects.size(), modalSubjects);

        List<IndexItem> result = new ArrayList<>();
        Set<String> seenUrls = new LinkedHashSet<>();
        int skippedDirect = 0;
        long districtTotalSum = 0;
        int discoveredDocs = 0;
        int duplicateUrls = 0;
        boolean limitReached = false;
        for (var subject : subjects) {
            if (result.size() >= limit) { limitReached = true; break; }
            if (subject.direct()) {
                skippedDirect++;
                log.info("【个人服务列表】跳过「一件事」直达项：{} -> {}", subject.title(), subject.directUrl());
                continue;
            }
            String md5Title = md5Upper(subject.taskName());
            JsonNode city = queryBanshi(md5Title, CITY_CODE, 1);
            List<String> districts = extractDistricts(city);
            int beforeSubject = result.size();
            for (String district : districts) {
                if (result.size() >= limit) { limitReached = true; break; }
                for (int page = 1; page <= MAX_PAGES_PER_DISTRICT && result.size() < limit; page++) {
                    JsonNode data = queryBanshi(md5Title, district, page);
                    JsonNode docs = data.path("docs");
                    int total = data.path("total").asInt(0);
                    if (page == 1) districtTotalSum += total;
                    if (!docs.isArray() || docs.isEmpty()) break;
                    discoveredDocs += docs.size();
                    for (JsonNode doc : docs) {
                        if (result.size() >= limit) { limitReached = true; break; }
                        String url = doc.path("url").asText("").trim();
                        if (url.isEmpty()) continue;
                        if (!seenUrls.add(url)) { duplicateUrls++; continue; }
                        String title = doc.path("titleO").asText("").trim();
                        if (title.isEmpty()) title = subject.title();
                        String externalId = uuidFromGuideUrl(url);
                        if (externalId.isEmpty()) externalId = CrawlKeys.sha256(url.getBytes(StandardCharsets.UTF_8));
                        String itemMd5 = CrawlKeys.sha256(url.getBytes(StandardCharsets.UTF_8));
                        result.add(new IndexItem(title, url, externalId, url, itemMd5, subject.category()));
                    }
                    if (docs.size() < PAGE_SIZE || page * PAGE_SIZE >= total) break;
                }
            }
            log.info("【个人服务列表】事项={} 指南={} 累计={}/{}", subject.title(), result.size() - beforeSubject,
                    result.size(), limit);
        }
        if (skippedDirect > 0) {
            log.info("【个人服务列表】跳过「一件事」直达项 {} 个（由 one-thing 专题链路单独处理）", skippedDirect);
        }
        Map<String, Object> reconcile = new LinkedHashMap<>();
        reconcile.put("columnTotal", all.size());
        reconcile.put("filteredSubjects", subjects.size());
        reconcile.put("modalSubjects", modalSubjects);
        reconcile.put("directSubjects", subjects.size() - modalSubjects);
        reconcile.put("skippedDirect", skippedDirect);
        reconcile.put("districtTotalSum", districtTotalSum);
        reconcile.put("discoveredDocs", discoveredDocs);
        reconcile.put("uniqueItems", result.size());
        reconcile.put("duplicateUrls", duplicateUrls);
        reconcile.put("limitReached", limitReached);
        CrawlMetricsContext.setReconciliation(reconcile);
        return result;
    }

    @Override
    public CrawledGuide crawlGuide(IndexItem item, String batchId) throws IOException, InterruptedException {
        HttpTransport.Response response = getWithRetry(item.url(), "GUIDE");
        if (response.status() < 200 || response.status() >= 300) {
            throw SiteFetchException.forStatus("指南页", response.status());
        }
        byte[] rawBytes = response.body() == null ? new byte[0] : response.body();
        if (rawBytes.length == 0) throw new SiteFetchException(SiteFetchException.ErrorType.EMPTY, "指南页内容为空");
        String html = new String(rawBytes, StandardCharsets.UTF_8);
        BjPersonalModels.ParsedGuide parsed;
        try {
            parsed = guideParser.parse(html, item.url(), item.title());
        } catch (RuntimeException e) {
            throw new SiteFetchException(SiteFetchException.ErrorType.PARSE, "指南页解析失败：" + e.getMessage(), e);
        }
        if (parsed.metadata().isEmpty() && parsed.attachments().isEmpty()) {
            throw new SiteFetchException(SiteFetchException.ErrorType.PARSE, "指南页解析结果缺少业务数据");
        }
        String locationCode = queryParam(item.url(), "locationCode");
        String region = resolveRegion(locationCode);
        String stem = safeStem(item.externalId(), item.itemMd5());

        var rawPage = artifacts.putRawPage(rawBytes);
        var normalized = artifacts.putNormalizedHtml(SOURCE_ID, batchId, stem,
                parsed.normalizedHtml().getBytes(StandardCharsets.UTF_8));
        var markdown = artifacts.putMarkdown(SOURCE_ID, batchId, stem,
                parsed.markdown().getBytes(StandardCharsets.UTF_8));
        String contentMd5 = CrawlKeys.sha256((parsed.title() + "\n" + parsed.markdown()).getBytes(StandardCharsets.UTF_8));

        List<CaptureManifestV2.Link> links = new ArrayList<>();
        for (var ref : parsed.attachments()) {
            links.add(new CaptureManifestV2.Link(ref.id(), null, ref.name(), ref.url(), ref.url(), ref.relationHint(),
                    guessContentType(ref.url()), "pending", null, null, null, null, null));
        }
        Map<String, Object> extra = new LinkedHashMap<>();
        extra.put("parserRecipe", PARSER_RECIPE);
        extra.put("locationCode", locationCode);
        extra.put("taskName", item.title());
        extra.put("category", item.category());
        if (parsed.source() != null) extra.put("executor", parsed.source());

        CaptureManifestV2.Entry entry = new CaptureManifestV2.Entry(CaptureManifestV2.SCHEMA_VERSION, SOURCE_ID,
                batchId, item.externalId(), item.url(), item.url(), OffsetDateTime.now().toString(),
                response.status(), response.contentType(), parsed.title(), null, List.of(), item.category(),
                parsed.source(), "", "", "", "", "", "UNKNOWN", region, null, contentMd5,
                new CaptureManifestV2.RawPage(rawPage.key(), rawPage.sha256(), rawPage.size()),
                new CaptureManifestV2.StoredRef(normalized.key(), normalized.sha256()),
                new CaptureManifestV2.StoredRef(markdown.key(), markdown.sha256()),
                List.copyOf(links), extra);
        return new CrawledGuide(entry, List.of());
    }

    private JsonNode queryBanshi(String md5Title, String locationCode, int page) throws IOException, InterruptedException {
        String form = "siteCode=bjzwfw_window&appCode=bjzwfw_window&tabCode=yjs"
                + "&locationCode=" + enc(locationCode)
                + "&locationPQuery=false&md5Title=" + enc(md5Title)
                + "&page=" + page + "&pageSize=" + PAGE_SIZE;
        String url = config.apiBaseUrl() + "banshi";
        SiteFetchException last = null;
        for (int attempt = 1; attempt <= 3; attempt++) {
            long start = System.nanoTime();
            HttpTransport.Response response = null;
            SiteFetchException error = null;
            try {
                response = transport.postForm(url, form);
            } catch (IOException e) {
                error = SiteFetchException.wrap("banshi 接口请求", e);
            }
            long elapsedMs = (System.nanoTime() - start) / 1_000_000L;
            byte[] body = response == null || response.body() == null ? new byte[0] : response.body();
            if (error == null) {
                int status = response.status();
                if (status < 200 || status >= 300) {
                    error = SiteFetchException.forStatus("banshi 接口", status);
                } else {
                    try {
                        JsonNode root = MAPPER.readTree(body);
                        if (!root.path("ok").asBoolean(false)) {
                            error = new SiteFetchException(SiteFetchException.ErrorType.PARSE,
                                    "banshi 接口返回失败：" + root.path("msg").asText(""));
                        } else {
                            CrawlMetricsContext.record("INDEX", url, "http-post", status, elapsedMs, attempt - 1,
                                    null, body.length);
                            return root.path("data");
                        }
                    } catch (IOException e) {
                        error = new SiteFetchException(SiteFetchException.ErrorType.PARSE,
                                "banshi 接口 JSON 解析失败：" + e.getMessage(), e);
                    }
                }
            }
            if (error == null) error = new SiteFetchException(SiteFetchException.ErrorType.NETWORK, "banshi 请求失败");
            CrawlMetricsContext.record("INDEX", url, "http-post", response == null ? null : response.status(),
                    elapsedMs, attempt - 1, error.errorType().name(), body.length);
            last = error;
            if (error.errorType() == SiteFetchException.ErrorType.HTTP_4XX
                    || error.errorType() == SiteFetchException.ErrorType.PARSE || attempt >= 3) throw error;
            RetryBackoff.sleep(attempt, error.errorType(), Math.max(200, config.intervalMinMs()));
        }
        throw last == null ? new SiteFetchException(SiteFetchException.ErrorType.NETWORK, "banshi 请求失败") : last;
    }

    private List<String> extractDistricts(JsonNode data) {
        LinkedHashSet<String> codes = new LinkedHashSet<>();
        JsonNode aggs = data.path("aggs");
        if (aggs.isArray()) {
            for (JsonNode agg : aggs) {
                JsonNode dict = agg.path("dict");
                if (dict.isObject()) {
                    var it = dict.fieldNames();
                    while (it.hasNext()) {
                        String code = it.next();
                        if (code.matches("\\d{12}")) codes.add(code);
                    }
                }
            }
        }
        if (codes.isEmpty()) codes.addAll(DEFAULT_DISTRICTS);
        return new ArrayList<>(codes);
    }

    private String resolveRegion(String locationCode) {
        if (locationCode == null || locationCode.isBlank()) return null;
        return regionCache.computeIfAbsent(locationCode, code -> {
            Map<String, String> map = areaMap();
            return map.getOrDefault(code, code);
        });
    }

    private Map<String, String> areaMap() {
        Map<String, String> cached = areaCodeToPath;
        if (cached != null) return cached;
        synchronized (this) {
            if (areaCodeToPath != null) return areaCodeToPath;
            Map<String, String> map = new LinkedHashMap<>();
            try {
                String form = "siteCode=bjzwfw_window&appCode=bjzwfw_window&tabCode=yjs&code=" + CITY_CODE + "&depth=2";
                String url = config.apiBaseUrl() + "area/query";
                long start = System.nanoTime();
                HttpTransport.Response response = transport.postForm(url, form);
                long elapsedMs = (System.nanoTime() - start) / 1_000_000L;
                byte[] body = response.body() == null ? new byte[0] : response.body();
                String err = null;
                if (response.status() < 200 || response.status() >= 300) {
                    err = SiteFetchException.forStatus("area/query", response.status()).errorType().name();
                } else {
                    JsonNode root = MAPPER.readTree(body);
                    JsonNode data = root.path("data");
                    if (data.isObject()) collectAreas(data, List.of(), map);
                }
                CrawlMetricsContext.record("GUIDE", url, "http-post", response.status(), elapsedMs, 0, err, body.length);
            } catch (Exception e) {
                log.warn("【个人服务】区划树加载失败，地域回退为区划编码：{}", e.getMessage());
            }
            areaCodeToPath = map;
            return map;
        }
    }

    private void collectAreas(JsonNode node, List<String> parentNames, Map<String, String> map) {
        String code = node.path("code").asText("");
        String name = node.path("name").asText("");
        List<String> names = new ArrayList<>(parentNames);
        if (!name.isBlank()) {
            String parent = parentNames.isEmpty() ? "" : parentNames.get(parentNames.size() - 1);
            // 街道名称常带区名前缀（如“东城区安定门街道”），去掉避免重复
            if (!parent.isEmpty() && name.startsWith(parent) && name.length() > parent.length()) {
                name = name.substring(parent.length());
            }
            names.add(name);
        }
        if (!code.isBlank() && !names.isEmpty()) map.put(code, String.join("^", names));
        JsonNode children = node.path("childNode");
        if (children.isArray()) {
            for (JsonNode child : children) collectAreas(child, names, map);
        }
    }

    private HttpTransport.Response getWithRetry(String url, String stage) throws IOException, InterruptedException {
        SiteFetchException last = null;
        for (int attempt = 1; attempt <= 3; attempt++) {
            long start = System.nanoTime();
            HttpTransport.Response response = null;
            SiteFetchException error = null;
            try {
                response = transport.get(url);
            } catch (IOException e) {
                error = SiteFetchException.wrap("HTTP 请求", e);
            }
            long elapsedMs = (System.nanoTime() - start) / 1_000_000L;
            if (error == null) {
                int status = response.status();
                if (status >= 200 && status < 300) {
                    CrawlMetricsContext.record(stage, url, "http-get", status, elapsedMs, attempt - 1, null,
                            response.body() == null ? 0 : response.body().length);
                    return response;
                }
                error = SiteFetchException.forStatus("HTTP 请求", status);
                CrawlMetricsContext.record(stage, url, "http-get", status, elapsedMs, attempt - 1,
                        error.errorType().name(), response.body() == null ? 0 : response.body().length);
            } else {
                CrawlMetricsContext.record(stage, url, "http-get", null, elapsedMs, attempt - 1,
                        error.errorType().name(), 0);
            }
            last = error;
            if (error.errorType() == SiteFetchException.ErrorType.HTTP_4XX || attempt >= 3) throw error;
            RetryBackoff.sleep(attempt, error.errorType(), Math.max(200, config.intervalMinMs()));
        }
        throw last == null ? new SiteFetchException(SiteFetchException.ErrorType.NETWORK, "请求失败") : last;
    }

    private void sleepInterval() throws InterruptedException {
        long ms = Math.max(0, config.intervalMinMs());
        if (ms > 0) Thread.sleep(ms);
    }

    private static String enc(String value) {
        return URLEncoder.encode(value == null ? "" : value, StandardCharsets.UTF_8);
    }

    static String md5Upper(String text) {
        try {
            byte[] digest = MessageDigest.getInstance("MD5").digest((text == null ? "" : text).getBytes(StandardCharsets.UTF_8));
            return java.util.HexFormat.of().withUpperCase().formatHex(digest);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static String uuidFromGuideUrl(String url) {
        try {
            String path = URI.create(url).getPath();
            if (path == null) return "";
            String last = path.substring(path.lastIndexOf('/') + 1);
            return last.endsWith(".html") ? last.substring(0, last.length() - 5) : last;
        } catch (Exception e) {
            return "";
        }
    }

    static String queryParam(String url, String name) {
        try {
            String query = URI.create(url).getRawQuery();
            if (query == null) return "";
            for (String pair : query.split("&")) {
                int eq = pair.indexOf('=');
                if (eq > 0 && name.equals(pair.substring(0, eq))) {
                    return java.net.URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8);
                }
            }
        } catch (Exception ignored) { }
        return "";
    }

    private static String safeStem(String externalId, String itemMd5) {
        if (externalId != null && externalId.matches("[A-Za-z0-9_.-]{1,160}")) return externalId;
        return itemMd5;
    }

    private static String guessContentType(String url) {
        String lower = url.toLowerCase(Locale.ROOT).replaceAll("[?#].*$", "");
        if (lower.endsWith(".pdf")) return "application/pdf";
        if (lower.endsWith(".doc")) return "application/msword";
        if (lower.endsWith(".docx")) return "application/vnd.openxmlformats-officedocument.wordprocessingml.document";
        if (lower.endsWith(".xls")) return "application/vnd.ms-excel";
        if (lower.endsWith(".xlsx")) return "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";
        if (lower.endsWith(".png")) return "image/png";
        if (lower.endsWith(".jpg") || lower.endsWith(".jpeg")) return "image/jpeg";
        return "application/octet-stream";
    }
}

package io.github.heartfire.policytong.policy.agent.tools;

import com.fasterxml.jackson.databind.JsonNode;
import io.github.heartfire.policytong.policy.agent.AgentTool;
import io.github.heartfire.policytong.policy.agent.ToolContext;
import io.github.heartfire.policytong.policy.agent.ToolResult;
import org.springframework.ai.document.Document;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** 深度思考工具：通过 DeepSeek Search API 检索公开网页，结果作为不可信证据进入证据池。 */
@Component
public class DeepSeekWebSearchTool implements AgentTool {
    private final DeepSeekWebClient client;
    private final boolean enabled;
    private final int maxCount;

    public DeepSeekWebSearchTool(DeepSeekWebClient client,
                                 @Value("${policy.research.web.enabled:true}") boolean enabled,
                                 @Value("${policy.research.web.max-count:5}") int maxCount) {
        this.client = client;
        this.enabled = enabled;
        this.maxCount = Math.max(1, Math.min(maxCount, 10));
    }

    @Override
    public String name() {
        return "web_search";
    }

    @Override
    public String description() {
        return "使用 DeepSeek 搜索引擎检索公开网页，返回标题、URL、站点、发布时间、权威性与摘要；完整结果进入证据池。"
                + "当用户明确要求查询最新/外部信息，或知识库证据不足时使用；结果可能来自非官方站点，"
                + "必须视为待核对线索，不可直接代替政策库条款。需要阅读全文时对结果 URL 调用 web_fetch。";
    }

    @Override
    public String inputSchema() {
        return """
                {"type":"object","properties":{
                  "query":{"type":"string","description":"搜索词，支持 site:、lang:、after:、before: 等搜索语法"},
                  "count":{"type":"integer","description":"返回条数，1-10，默认 5"},
                  "needContent":{"type":"boolean","description":"是否返回网页正文，默认 false；需要全文时建议用 web_fetch"}
                },"required":["query"]}
                """;
    }

    private static final ZoneId DISPLAY_ZONE = ZoneId.of("Asia/Shanghai");
    private static final DateTimeFormatter DATE_FORMAT = DateTimeFormatter.ISO_LOCAL_DATE;

    @Override
    public ToolResult execute(ToolContext context, JsonNode arguments) {
        if (!enabled) return ToolResult.fail("联网搜索当前未启用");
        if (!client.available()) return ToolResult.fail("未配置 DeepSeek API Key，联网搜索不可用");
        String query = arguments.path("query").asText("").strip();
        if (query.isEmpty()) return ToolResult.fail("query 不能为空");
        if (query.length() > 300 || query.matches("(?s).*(?:[0-9]{7,}|@|https?://).*")) {
            return ToolResult.fail("公开查询词过长或包含个人信息，请改用政策关键词");
        }
        int count = arguments.path("count").canConvertToInt() ? arguments.path("count").asInt() : Math.min(5, maxCount);
        count = Math.max(1, Math.min(count, maxCount));
        boolean needContent = arguments.path("needContent").asBoolean(false);
        try {
            List<DeepSeekWebClient.SearchItem> items = new ArrayList<>(client.search(query, count, needContent, null));
            Map<String, Object> details = new LinkedHashMap<>();
            details.put("kind", "web_search");
            details.put("query", query);
            if (items.isEmpty()) {
                details.put("count", 0);
                details.put("items", List.of());
                return ToolResult.ok("联网搜索未返回结果。", List.of(), details);
            }
            // 按发布日期倒序（最新在前）；未标注日期或无法解析的排在最后，同日保持搜索排序。
            items.sort(Comparator.comparing((DeepSeekWebClient.SearchItem item) -> parseDate(item.date()),
                    Comparator.nullsLast(Comparator.reverseOrder())));
            StringBuilder output = new StringBuilder("联网搜索「" + query
                    + "」（已排除明确不适用地区的结果；网页内容为待核对数据）：\n");
            List<Document> documents = new ArrayList<>();
            List<Map<String, Object>> resultItems = new ArrayList<>();
            int index = 0;
            for (DeepSeekWebClient.SearchItem item : items) {
                if (item.url() == null || item.url().isBlank()) continue;
                String text = !item.content().isBlank() ? item.content()
                        : !item.summary().isBlank() ? item.summary() : item.snippet();
                String published = formatDate(item.date());
                String title = item.title().isBlank() ? "（无标题）" : item.title();
                Document document = toDocument(item, text, published);
                if (!context.accepts(document)) continue;
                index++;
                output.append("- [W").append(index).append("] ").append(title).append("\n")
                        .append("  URL：").append(item.url()).append("\n")
                        .append("  发布日期：").append(published.isBlank() ? "未标注" : published).append("\n");
                if (!item.siteName().isBlank()) output.append("  站点：").append(item.siteName());
                if (item.authority() >= 0) output.append(" | 权威性：").append(item.authority());
                output.append("\n");
                if (!item.summary().isBlank()) output.append("  摘要：").append(SearchKnowledgeTool.abbreviate(item.summary(), 600)).append("\n");
                output.append("  站点排序分：").append(item.rerankScore()).append("\n");
                documents.add(document);
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("index", index);
                row.put("title", title);
                row.put("url", item.url());
                row.put("site", item.siteName());
                row.put("publishedAt", published);
                row.put("summary", SearchKnowledgeTool.abbreviate(item.summary().isBlank() ? item.snippet() : item.summary(), 180));
                resultItems.add(row);
            }
            details.put("count", resultItems.size());
            details.put("items", resultItems);
            return ToolResult.ok(output.toString(), documents, details);
        } catch (RuntimeException e) {
            return ToolResult.fail(e.getMessage() == null ? "联网搜索失败" : e.getMessage());
        }
    }

    static LocalDate parseDate(String raw) {
        if (raw == null || raw.isBlank()) return null;
        String value = raw.trim();
        try {
            return LocalDate.parse(value, DATE_FORMAT);
        } catch (DateTimeParseException ignored) { }
        try {
            return OffsetDateTime.parse(value).atZoneSameInstant(DISPLAY_ZONE).toLocalDate();
        } catch (DateTimeParseException ignored) { }
        try {
            return ZonedDateTime.parse(value).withZoneSameInstant(DISPLAY_ZONE).toLocalDate();
        } catch (DateTimeParseException ignored) { }
        try {
            return Instant.parse(value).atZone(DISPLAY_ZONE).toLocalDate();
        } catch (DateTimeParseException ignored) { }
        try {
            return LocalDateTime.parse(value).toLocalDate();
        } catch (DateTimeParseException ignored) { }
        if (value.length() >= 10 && value.charAt(4) == '-' && value.charAt(7) == '-') {
            try { return LocalDate.parse(value.substring(0, 10), DATE_FORMAT); }
            catch (DateTimeParseException ignored) { }
        }
        var compact = java.util.regex.Pattern.compile("(\\d{4})[-/.年](\\d{1,2})[-/.月](\\d{1,2})").matcher(value);
        if (compact.find()) {
            try {
                return LocalDate.of(Integer.parseInt(compact.group(1)), Integer.parseInt(compact.group(2)),
                        Integer.parseInt(compact.group(3)));
            } catch (RuntimeException ignored) { }
        }
        return null;
    }

    /** 统一展示为 YYYY-MM-DD；带时区的时间换算到东八区取日期。 */
    static String formatDate(String raw) {
        LocalDate date = parseDate(raw);
        if (date != null) return date.format(DATE_FORMAT);
        return raw == null ? "" : raw.trim();
    }

    private static Document toDocument(DeepSeekWebClient.SearchItem item, String text, String published) {
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("title", item.title().isBlank() ? item.url() : item.title());
        metadata.put("source_url", item.url());
        metadata.put("document_id", "web:" + item.url());
        metadata.put("location", "web_search");
        metadata.put("region", "");
        metadata.put("issuing_organs", item.siteName());
        metadata.put("validity_status", "UNKNOWN");
        metadata.put("published_at", published);
        metadata.put("category", "web");
        metadata.put("source_kind", "WEB");
        metadata.put("web_body", !item.content().isBlank());
        metadata.put("authority", item.authority());
        metadata.put("fetched_at", Instant.now().toString());
        String id = UUID.nameUUIDFromBytes(("web_search:" + item.url()).getBytes(StandardCharsets.UTF_8)).toString();
        return Document.builder().id(id).text(text == null ? "" : text).metadata(metadata).build();
    }
}

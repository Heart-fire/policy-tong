package io.github.heartfire.policytong.policy.agent;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 深度思考 ReAct 工具结果压缩：历史轮次回放给模型时，把冗长的工具输出压成
 * “证据句柄（chunkId/documentId/URL）+ 标题 + 短摘要”的索引，供模型决定下一步查证；
 * 完整正文仍保存在 ToolResult、证据池与最终回答的 Bundle.context() 中，不丢失证据。
 * 失败结果、未知工具与 mcp_load_tools 等结构化协议结果保持原样。
 */
public final class ToolMessageCompactor {
    private static final int SNIPPET_CHARS = 120;
    private static final int LOCATION_CHARS = 48;
    private static final int META_CHARS = 60;
    private static final int MAX_CHUNK_ITEMS = 12;
    private static final int MAX_WEB_ITEMS = 8;
    private static final int WEB_FETCH_PREVIEW_CHARS = 500;

    private ToolMessageCompactor() { }

    /** 生成历史轮次回放用的压缩摘要；无法识别或压缩后不更短时退回原始 output。 */
    public static String compact(String toolName, ToolResult result) {
        return compact(toolName, result, null);
    }

    /**
     * seenHandles 非空时跨工具调用去重：已在前面的工具结果里展示过的 chunkId/URL 只计数不重复展开，
     * 且只把真正展示出来的句柄记入 seenHandles，避免未展示片段被误判为已见。
     */
    public static String compact(String toolName, ToolResult result, Set<String> seenHandles) {
        if (result == null) return "";
        if (!result.success()) return "工具执行失败：" + result.error();
        String output = result.output();
        Map<String, Object> details = result.details();
        if (details == null || details.isEmpty()) return output;
        String kind = text(details.get("kind"));
        String compact = switch (kind) {
            case "search_knowledge" -> compactSearchKnowledge(details, seenHandles);
            case "read_document" -> compactReadDocument(details, seenHandles);
            case "web_search" -> compactWebSearch(details, seenHandles);
            case "web_fetch" -> compactWebFetch(result, details, seenHandles);
            default -> null;
        };
        if (compact == null || compact.isBlank() || compact.length() >= output.length()) return output;
        return compact;
    }

    private static String compactSearchKnowledge(Map<String, Object> details, Set<String> seenHandles) {
        List<Map<?, ?>> items = items(details);
        if (items.isEmpty()) return null;
        ChunkSelection selection = selectChunks(items, seenHandles);
        return "检索「" + text(details.get("query")) + "」返回 " + items.size()
                + " 条片段（完整正文已入证据池，最终回答会引用；需核对全文或相邻条款可调用 read_document_chunk(chunkId)）"
                + selection.note() + "：\n" + chunkGroups(selection.items(), true);
    }

    private static String compactReadDocument(Map<String, Object> details, Set<String> seenHandles) {
        List<Map<?, ?>> items = items(details);
        if (items.isEmpty()) return null;
        ChunkSelection selection = selectChunks(items, seenHandles);
        if (selection.items().isEmpty()) {
            return "读取到 " + items.size() + " 条原文片段，均与先前结果重复（摘要已见上文，完整正文已入证据池）。";
        }
        return "读取到 " + items.size() + " 条原文片段（完整正文已入证据池，最终回答会引用）"
                + selection.note() + "：\n" + chunkGroups(selection.items(), false);
    }

    private record ChunkSelection(List<Map<?, ?>> items, int duplicates, int omitted) {
        String note() {
            if (duplicates == 0 && omitted == 0) return "";
            List<String> parts = new ArrayList<>();
            if (duplicates > 0) parts.add(duplicates + " 条与先前结果重复已略");
            if (omitted > 0) parts.add(omitted + " 条未逐条列出");
            return "；另有" + String.join("、", parts);
        }
    }

    private static ChunkSelection selectChunks(List<Map<?, ?>> items, Set<String> seenHandles) {
        List<Map<?, ?>> shown = new ArrayList<>();
        int duplicates = 0;
        int omitted = 0;
        for (Map<?, ?> item : items) {
            String handle = "chunk:" + text(item.get("chunkId"));
            if (seenHandles != null && seenHandles.contains(handle)) {
                duplicates++;
                continue;
            }
            if (shown.size() >= MAX_CHUNK_ITEMS) {
                omitted++;
                continue;
            }
            shown.add(item);
            if (seenHandles != null) seenHandles.add(handle);
        }
        return new ChunkSelection(shown, duplicates, omitted);
    }

    private static String chunkGroups(List<Map<?, ?>> items, boolean withMeta) {
        Map<String, List<Map<?, ?>>> groups = new LinkedHashMap<>();
        for (Map<?, ?> item : items) {
            String key = text(item.get("title")) + "\u0000" + text(item.get("documentId"));
            groups.computeIfAbsent(key, ignored -> new ArrayList<>()).add(item);
        }
        StringBuilder out = new StringBuilder();
        for (List<Map<?, ?>> group : groups.values()) {
            Map<?, ?> first = group.getFirst();
            String title = text(first.get("title"));
            String documentId = text(first.get("documentId"));
            out.append("《").append(title.isBlank() ? "未命名资料" : title).append("》");
            if (!documentId.isBlank()) out.append("[documentId=").append(documentId).append("]");
            String meta = chunkMeta(first, withMeta);
            if (!meta.isBlank()) out.append(" | ").append(meta);
            out.append("\n");
            String baseRegion = text(first.get("region"));
            for (Map<?, ?> item : group) {
                out.append("- chunkId=").append(text(item.get("chunkId")));
                String location = text(item.get("location"));
                if (!location.isBlank()) out.append(" | 位置：").append(abbreviate(location, LOCATION_CHARS));
                if (withMeta) {
                    String region = text(item.get("region"));
                    if (!region.isBlank() && !region.equals(baseRegion)) out.append(" | 地区：").append(abbreviate(region, META_CHARS));
                }
                String snippet = text(item.get("snippet"));
                if (!snippet.isBlank()) out.append("\n  摘要：").append(abbreviate(snippet, SNIPPET_CHARS));
                out.append("\n");
            }
        }
        return out.toString();
    }

    private static String chunkMeta(Map<?, ?> item, boolean withMeta) {
        List<String> parts = new ArrayList<>();
        addPart(parts, "地区", abbreviate(text(item.get("region")), META_CHARS));
        if (withMeta) {
            addPart(parts, "时效", text(item.get("validityStatus")));
            addPart(parts, "文号", abbreviate(text(item.get("documentNo")), META_CHARS));
            addPart(parts, "发文机关", abbreviate(text(item.get("issuingOrgans")), META_CHARS));
        }
        return String.join(" | ", parts);
    }

    private static String compactWebSearch(Map<String, Object> details, Set<String> seenHandles) {
        List<Map<?, ?>> items = items(details);
        if (items.isEmpty()) return null;
        List<Map<?, ?>> shown = new ArrayList<>();
        int duplicates = 0;
        int omitted = 0;
        for (Map<?, ?> item : items) {
            String handle = "web:" + text(item.get("url"));
            if (seenHandles != null && seenHandles.contains(handle)) {
                duplicates++;
                continue;
            }
            if (shown.size() >= MAX_WEB_ITEMS) {
                omitted++;
                continue;
            }
            shown.add(item);
            if (seenHandles != null) seenHandles.add(handle);
        }
        if (shown.isEmpty()) {
            return "联网搜索「" + text(details.get("query")) + "」返回 " + items.size()
                    + " 条结果，均与先前结果重复（摘要已见上文，完整结果已入证据池）。";
        }
        StringBuilder out = new StringBuilder("联网搜索「").append(text(details.get("query"))).append("」返回 ")
                .append(items.size()).append(" 条（摘要为线索，完整结果已入证据池；需阅读全文可对 URL 调用 web_fetch）");
        if (duplicates > 0) out.append("；另有").append(duplicates).append(" 条与先前结果重复已略");
        if (omitted > 0) out.append("；另有").append(omitted).append(" 条未逐条列出");
        out.append("：\n");
        for (Map<?, ?> item : shown) {
            out.append("- [W").append(text(item.get("index"))).append("] ").append(text(item.get("title"))).append("\n")
                    .append("  URL：").append(text(item.get("url")));
            String published = text(item.get("publishedAt"));
            if (!published.isBlank()) out.append(" | 发布日期：").append(published);
            String site = text(item.get("site"));
            if (!site.isBlank()) out.append(" | 站点：").append(abbreviate(site, META_CHARS));
            out.append("\n");
            String summary = text(item.get("summary"));
            if (!summary.isBlank()) out.append("  摘要：").append(abbreviate(summary, SNIPPET_CHARS)).append("\n");
        }
        return out.toString();
    }

    private static String compactWebFetch(ToolResult result, Map<String, Object> details, Set<String> seenHandles) {
        String url = text(details.get("url"));
        String title = text(details.get("title"));
        String handle = "web:" + url;
        if (seenHandles != null && !seenHandles.add(handle)) {
            return "抓取网页：" + (title.isBlank() ? url : title) + "\nURL：" + url
                    + "\n该网页已在先前结果中出现，完整正文已入证据池。";
        }
        int charCount = details.get("charCount") instanceof Number number ? number.intValue() : 0;
        boolean truncated = Boolean.TRUE.equals(details.get("truncated"));
        String text = result.documents().isEmpty() ? "" : result.documents().getFirst().getText();
        if (text == null || text.isBlank()) text = text(details.get("preview"));
        return "抓取网页：" + (title.isBlank() ? url : title) + "\nURL：" + url + "\n正文 " + charCount + " 字"
                + (truncated ? "（原件已截断）" : "") + "已入证据池，最终回答会引用完整正文；本阶段先展示开头摘要：\n"
                + abbreviate(text, WEB_FETCH_PREVIEW_CHARS);
    }

    private static List<Map<?, ?>> items(Map<String, Object> details) {
        Object raw = details.get("items");
        if (!(raw instanceof List<?> list)) return List.of();
        List<Map<?, ?>> result = new ArrayList<>();
        for (Object item : list) if (item instanceof Map<?, ?> map) result.add(map);
        return result;
    }

    private static void addPart(List<String> parts, String label, String value) {
        if (!value.isBlank()) parts.add(label + "：" + value);
    }

    private static String text(Object value) {
        return value == null ? "" : String.valueOf(value).strip();
    }

    private static String abbreviate(String value, int max) {
        if (value == null) return "";
        String clean = value.replaceAll("\\s+", " ").strip();
        return clean.length() <= max ? clean : clean.substring(0, max) + "…";
    }
}

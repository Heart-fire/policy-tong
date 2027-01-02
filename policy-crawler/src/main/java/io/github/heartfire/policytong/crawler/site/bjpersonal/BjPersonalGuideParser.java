package io.github.heartfire.policytong.crawler.site.bjpersonal;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 北京个人服务办事指南详情解析：
 * 页面静态 HTML 中的基本信息表格 + 内嵌 JS 数据（material/process/law/question/feeproject/attachment/addr）
 * 还原为 Markdown 与规范化 HTML。正文数据全部在原始 HTML 中，无需浏览器点击。
 */
public final class BjPersonalGuideParser {
    private static final String DOWNLOAD_BASE = "https://banshi.beijing.gov.cn/pubtask/download/";
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Map<String, String> NEED_MAP = Map.of("1", "必要", "0", "非必要");
    private static final Map<String, String> SOURCE_MAP = Map.of(
            "10", "政府部门核发", "20", "申请人自备", "30", "其他");
    private static final Map<String, String> RESULT_TYPES = Map.of(
            "01", "证照", "02", "批文", "03", "合同", "04", "登记表", "05", "其他");
    private static final Map<String, String> RESULT_LIMITS = Map.of(
            "1", "一年", "2", "两年", "3", "三年", "4", "四年", "5", "无时限");

    public BjPersonalModels.ParsedGuide parse(String html, String url, String fallbackTitle) {
        String sourceHtml = html == null ? "" : html;
        Document doc = Jsoup.parse(sourceHtml, url == null ? "https://banshi.beijing.gov.cn/" : url);

        String title = firstText(doc, ".dtaskName");
        if (title.isEmpty()) {
            title = cleanTitle(doc.title());
        }
        if (title.isEmpty()) title = fallbackTitle == null ? "" : fallbackTitle;
        String executor = firstText(doc, ".ddeptName");
        String promiseNote = promiseDescription(doc);

        List<String[]> summary = summaryPairs(doc);
        List<String[]> basic = basicPairs(doc);
        if (!executor.isEmpty() && basic.stream().noneMatch(p -> "实施机构".equals(p[0]) && !p[1].isBlank())) {
            basic.add(0, new String[]{"实施机构", executor});
        }

        JsonNode dataJson = extractJsJson(sourceHtml, "dataJsonText");
        JsonNode materials = extractJsJson(sourceHtml, "material");
        JsonNode process = extractJsJson(sourceHtml, "process");
        List<String> results = resultDetails(extractJsJson(sourceHtml, "result"));
        JsonNode laws = extractJsJson(sourceHtml, "law");
        List<String> fees = feeDetails(extractJsJson(sourceHtml, "feeproject"),
                extractJsString(sourceHtml, "isFee"));
        JsonNode questions = extractJsJson(sourceHtml, "question");
        JsonNode attachments = extractJsJson(sourceHtml, "attachment");
        JsonNode addrs = extractJsJson(sourceHtml, "addr");

        String flowchartDocId = dataJson == null ? "" : dataJson.path("LCT_DOC_ID").asText("");
        Map<String, String> extById = new LinkedHashMap<>();
        List<BjPersonalModels.AttachmentRef> attachmentRefs = new ArrayList<>();
        if (attachments != null && attachments.isArray()) {
            for (JsonNode a : attachments) {
                String docId = a.path("DOC_ID").asText("");
                String docName = a.path("DOC_NAME").asText("");
                String ext = a.path("DOC_EXT").asText("");
                if (docId.isBlank()) continue;
                extById.put(docId, ext);
                String rel = docId.equals(flowchartDocId) ? "flowchart" : "attachment";
                attachmentRefs.add(new BjPersonalModels.AttachmentRef(docId, docName,
                        DOWNLOAD_BASE + docId + (ext.isBlank() ? "" : "." + ext), rel));
            }
        }

        Md md = new Md();
        md.line("# " + title).line("");
        md.section("基本信息");
        boolean hasSummary = false;
        for (String[] pair : summary) {
            hasSummary = true;
            md.line("- " + pair[0] + "：" + pair[1]);
        }
        if (!promiseNote.isBlank()) {
            hasSummary = true;
            md.line("- 承诺办结时限说明：" + promiseNote);
        }
        if (!hasSummary && basic.isEmpty()) md.line("无");
        for (String[] pair : basic) { md.line("- " + pair[0] + "：" + pair[1]); }

        md.section("受理条件");
        String condition = pairValue(basic, "受理条件");
        md.text(condition.isBlank() ? "无" : condition);

        md.section("申请材料");
        if (materials == null || !materials.isArray() || materials.isEmpty()) {
            md.line("无");
        } else {
            int idx = 0;
            for (JsonNode m : materials) {
                idx++;
                String index = m.path("M_INDEX").asText("");
                String name = m.path("M_NAME").asText("");
                md.sub("### " + (index.isBlank() ? String.valueOf(idx) : index) + ". " + name);
                md.kv("材料要求", m.path("G_SUMMARY").asText(""));
                md.kv("材料来源", SOURCE_MAP.getOrDefault(m.path("M_SOURCE").asText(""), m.path("M_SOURCE").asText("")));
                md.kv("出具单位", m.path("CERT_OFFICE").asText(""));
                md.kv("必要性", NEED_MAP.getOrDefault(m.path("ISNEED").asText(""), m.path("ISNEED").asText("")));
                md.kv("受理标准", m.path("AUDIT_POINT").asText(""));
                String attName = m.path("ATT1_NAME").asText("");
                String attId = m.path("ATT1_ID").asText("");
                if (!attName.isBlank() && !attId.isBlank() && extById.containsKey(attId)) {
                    md.kv("样表", "[" + attName + "](" + DOWNLOAD_BASE + attId + "." + extById.get(attId) + ")");
                }
            }
        }

        md.section("办理流程");
        if (process != null && process.isObject()) {
            String content = process.path("CONTENT").asText("");
            if (!content.isBlank()) md.text(content);
            JsonNode subs = process.path("itemProcessSubList");
            if (subs.isArray()) {
                for (JsonNode p : subs) {
                    String phase = p.path("PHASE_STD_NAME").asText("");
                    String step = p.path("PHASE_NAME").asText("");
                    if (!phase.isBlank() || !step.isBlank()) {
                        md.sub("### " + (phase.isBlank() ? step : phase + " - " + step));
                    }
                    md.kv("办理时限", limitText(p));
                    md.kv("审查标准", p.path("PHASE_APPROVE").asText(""));
                    md.kv("办理结果", p.path("PHASE_RESULT").asText(""));
                }
            }
        } else {
            md.line("无");
        }

        md.section("结果名称及样本");
        md.details(results);

        md.section("设定依据");
        if (laws == null || !laws.isArray() || laws.isEmpty()) {
            md.line("无");
        } else {
            for (JsonNode law : laws) {
                String name = law.path("LAW_NAME").asText("");
                String code = law.path("LAW_CODE").asText("");
                String owner = law.path("LAW_OWNER").asText("");
                md.bullet("《" + name + "》" + (code.isBlank() ? "" : " " + code) + (owner.isBlank() ? "" : "（" + owner + "）"));
                String lawContent = law.path("LAW_CONTENT").asText("");
                if (!lawContent.isBlank()) md.quote(lawContent);
                String lawUrl = law.path("LAW_URL").asText("");
                if (!lawUrl.isBlank()) md.line("  [原文链接](" + lawUrl + ")");
            }
        }

        md.section("收费依据及标准");
        md.details(fees);

        md.section("常见问题");
        if (questions == null || !questions.isArray() || questions.isEmpty()) {
            md.line("无");
        } else {
            int n = 0;
            for (JsonNode q : questions) {
                n++;
                md.sub("### " + n + ". " + q.path("QUESTION").asText(""));
                md.text(q.path("ANSWER").asText(""));
            }
        }

        md.section("办理地点");
        if (addrs == null || !addrs.isArray() || addrs.isEmpty()) {
            md.line("无");
        } else {
            for (JsonNode a : addrs) {
                md.sub("### " + a.path("ORG_NAME").asText(""));
                md.kv("地址", a.path("ADDR_CONTENT").asText(""));
                md.kv("工作时间", a.path("HANDLE_TIME").asText(""));
                md.kv("咨询电话", a.path("TEL_NUMBER").asText(""));
            }
        }

        if (!attachmentRefs.isEmpty()) {
            md.section("附件");
            for (var ref : attachmentRefs) {
                md.bullet("[" + (ref.name().isBlank() ? ref.id() : ref.name()) + "](" + ref.url() + ")");
            }
        }

        Map<String, Object> metadata = new LinkedHashMap<>();
        if (dataJson != null) {
            for (String field : List.of("VERSION", "HAVE_MATERIAL_FLAG", "HAVE_RESULT_FLAG")) {
                if (dataJson.hasNonNull(field)) metadata.put(field, dataJson.get(field).asText());
            }
        }
        return new BjPersonalModels.ParsedGuide(title, executor.isEmpty() ? null : executor,
                md.build(), renderNormalizedHtml(title, summary, promiseNote, basic, materials, process, results, laws,
                        fees, questions, addrs, attachmentRefs), List.copyOf(attachmentRefs), metadata);
    }

    private static String renderNormalizedHtml(String title, List<String[]> summary, String promiseNote,
                                               List<String[]> basic, JsonNode materials, JsonNode process,
                                               List<String> results, JsonNode laws, List<String> fees, JsonNode questions,
                                               JsonNode addrs, List<BjPersonalModels.AttachmentRef> attachments) {
        // 规范化 HTML 由同一份结构化数据生成，确保主应用解析与 Markdown 内容一致。
        // 这里直接对 Markdown 做最小 HTML 包装会使表格/列表语义丢失，因此按章节拼装。
        StringBuilder b = new StringBuilder();
        b.append("<article><h1>").append(esc(title)).append("</h1>");
        b.append("<h2>基本信息</h2>");
        List<String[]> basicRows = new ArrayList<>(summary);
        if (promiseNote != null && !promiseNote.isBlank()) {
            basicRows.add(new String[]{"承诺办结时限说明", promiseNote});
        }
        basicRows.addAll(basic);
        if (!basicRows.isEmpty()) {
            b.append("<table>");
            for (String[] p : basicRows) {
                b.append("<tr><th>").append(esc(p[0])).append("</th><td>").append(esc(p[1])).append("</td></tr>");
            }
            b.append("</table>");
        }
        appendSection(b, "受理条件", pairValue(basic, "受理条件"));
        b.append("<h2>申请材料</h2>");
        if (materials == null || !materials.isArray() || materials.isEmpty()) {
            b.append("<p>无</p>");
        } else {
            int idx = 0;
            for (JsonNode m : materials) {
                idx++;
                String index = m.path("M_INDEX").asText("");
                b.append("<h3>").append(esc((index.isBlank() ? String.valueOf(idx) : index) + ". "
                        + m.path("M_NAME").asText(""))).append("</h3>");
                appendP(b, m.path("G_SUMMARY").asText(""));
                appendP(b, m.path("CERT_OFFICE").asText(""));
                appendP(b, m.path("AUDIT_POINT").asText(""));
            }
        }
        b.append("<h2>办理流程</h2>");
        if (process != null && process.isObject()) {
            appendP(b, process.path("CONTENT").asText(""));
            for (JsonNode p : process.path("itemProcessSubList")) {
                String phase = p.path("PHASE_STD_NAME").asText("");
                String step = p.path("PHASE_NAME").asText("");
                b.append("<h3>").append(esc(phase.isBlank() ? step : phase + " - " + step)).append("</h3>");
                appendP(b, limitText(p));
                appendP(b, p.path("PHASE_APPROVE").asText(""));
                appendP(b, p.path("PHASE_RESULT").asText(""));
            }
        } else {
            b.append("<p>无</p>");
        }
        b.append("<h2>结果名称及样本</h2>");
        results.forEach(line -> appendP(b, line));
        b.append("<h2>设定依据</h2>");
        if (laws != null && laws.isArray() && !laws.isEmpty()) {
            for (JsonNode law : laws) {
                appendP(b, "《" + law.path("LAW_NAME").asText("") + "》 " + law.path("LAW_CODE").asText(""));
                appendP(b, law.path("LAW_CONTENT").asText(""));
            }
        } else {
            b.append("<p>无</p>");
        }
        b.append("<h2>收费依据及标准</h2>");
        fees.forEach(line -> appendP(b, line));
        b.append("<h2>常见问题</h2>");
        if (questions != null && questions.isArray()) {
            for (JsonNode q : questions) {
                appendP(b, "问：" + q.path("QUESTION").asText(""));
                appendP(b, "答：" + q.path("ANSWER").asText(""));
            }
        }
        b.append("<h2>办理地点</h2>");
        if (addrs != null && addrs.isArray()) {
            for (JsonNode a : addrs) {
                appendP(b, a.path("ORG_NAME").asText("") + " " + a.path("ADDR_CONTENT").asText("") + " "
                        + a.path("HANDLE_TIME").asText("") + " " + a.path("TEL_NUMBER").asText(""));
            }
        }
        if (!attachments.isEmpty()) {
            b.append("<h2>附件</h2>");
            for (var ref : attachments) {
                b.append("<p><a href=\"").append(esc(ref.url())).append("\">").append(esc(ref.name())).append("</a></p>");
            }
        }
        b.append("</article>");
        return b.toString();
    }

    private static void appendSection(StringBuilder b, String title, String text) {
        b.append("<h2>").append(esc(title)).append("</h2>");
        appendP(b, text.isBlank() ? "无" : text);
    }

    private static void appendP(StringBuilder b, String text) {
        if (text == null || text.isBlank()) return;
        b.append("<p>").append(esc(text)).append("</p>");
    }

    private static List<String> resultDetails(JsonNode results) {
        List<String> lines = new ArrayList<>();
        if (results != null && results.isArray()) {
            for (JsonNode item : results) {
                List<String> fields = new ArrayList<>();
                addDetail(fields, "结果名称", item.path("RESULTNAME").asText(""));
                String type = RESULT_TYPES.getOrDefault(item.path("RESULTTYPE").asText(""), "");
                String typeDescription = item.path("RESULTTYPE_EXP").asText("");
                if (!typeDescription.isBlank()) {
                    if ("其他".equals(type)) type = type + "（" + typeDescription + "）";
                    else if (type.isBlank()) type = typeDescription;
                }
                addDetail(fields, "结果文书类型", type);
                String sample = item.path("systemDocument").path("DOC_NAME").asText("");
                addDetail(fields, "结果样本", sample.isBlank() ? item.path("DOC_NAME").asText("") : sample);
                String limitCode = item.path("RESULT_LIMIT").asText("");
                String limit = "9".equals(limitCode) ? item.path("EFFECTIVEDATE_EXP").asText("")
                        : RESULT_LIMITS.getOrDefault(limitCode, "");
                if (!limitCode.isBlank()) addDetail(fields, "有效时间", limit.isBlank() ? "见结果文书" : limit);
                if (!fields.isEmpty()) lines.add(String.join("；", fields));
            }
        }
        return lines.isEmpty() ? List.of("无") : lines;
    }

    private static List<String> feeDetails(JsonNode fees, String isFee) {
        List<String> lines = new ArrayList<>();
        if (fees != null && fees.isArray()) {
            for (JsonNode item : fees) {
                List<String> fields = new ArrayList<>();
                addDetail(fields, "收费项目名称", item.path("FEENAME").asText(""));
                addDetail(fields, "收费标准", item.path("FEESTAND").asText(""));
                addDetail(fields, "收费依据", feeBylaw(item.path("DATAJSONTEXT")));
                String reduction = item.path("ISDESC").asText("");
                if ("1".equals(reduction)) {
                    addDetail(fields, "是否允许减免", "是");
                    addDetail(fields, "减免收费情形", item.path("FEEREDUCTIONSITUATION").asText(""));
                    addDetail(fields, "允许减免依据", item.path("DESCEXPLAIN").asText(""));
                } else if ("0".equals(reduction)) {
                    addDetail(fields, "是否允许减免", "否");
                }
                addDetail(fields, "备注", item.path("REMARK").asText(""));
                if (!fields.isEmpty()) lines.add(String.join("；", fields));
            }
            if (lines.isEmpty() && !fees.isEmpty()) return List.of("收费明细未提供");
        }
        if (!lines.isEmpty()) return lines;
        if ("0".equals(isFee) || isFee.isBlank()) return List.of("不收费");
        return List.of("收费明细未提供");
    }

    private static String feeBylaw(JsonNode metadata) {
        if (metadata.isObject()) return metadata.path("BYLAW").asText("");
        if (!metadata.isTextual() || metadata.asText().isBlank()) return "";
        try {
            JsonNode parsed = MAPPER.readTree(metadata.asText());
            return parsed == null ? "" : parsed.path("BYLAW").asText("");
        } catch (com.fasterxml.jackson.core.JsonProcessingException ignored) {
            return "";
        }
    }

    private static void addDetail(List<String> fields, String label, String value) {
        if (!value.isBlank()) fields.add(label + "：" + value.replaceAll("\\s+", " ").strip());
    }

    private static String limitText(JsonNode p) {
        String limit = p.path("PHASE_LIMIT").asText("");
        if (limit.isBlank()) return "";
        String type = p.path("PHASE_LIMIT_TYPE").asText("");
        String unit = "1".equals(type) ? "工作日" : ("2".equals(type) ? "自然日" : "");
        return limit + (unit.isEmpty() ? "" : " " + unit);
    }

    private static List<String[]> summaryPairs(Document doc) {
        List<String[]> pairs = new ArrayList<>();
        for (Element li : doc.select(".evaluateUl li")) {
            Element valueEl = li.selectFirst(".evaluateCon");
            Element nameEl = li.selectFirst(".orName");
            if (valueEl == null || nameEl == null) continue;
            String name = cleanText(nameEl.text());
            String value = cleanText(valueEl.text());
            if (!name.isEmpty() && !value.isEmpty()) pairs.add(new String[]{name, value});
        }
        return pairs;
    }

    /** 顶部「办件承诺办结时限说明」：只取说明文本，不带【查看详情】与好差评区块。 */
    private static String promiseDescription(Document doc) {
        Element el = doc.selectFirst(".Promise-title .Promise-text");
        if (el == null) return "";
        String text = cleanText(el.text());
        for (String prefix : List.of("办件承诺办结时限说明：", "办件承诺办结时限说明:")) {
            if (text.startsWith(prefix)) {
                text = text.substring(prefix.length()).trim();
                break;
            }
        }
        return text;
    }

    /** 去掉前端折叠按钮文案，避免混入正文。 */
    private static String cleanText(String text) {
        if (text == null) return "";
        String cleaned = text.replace("【展开】", "").replace("【收起】", "");
        cleaned = cleaned.replaceAll("(?:\\s*查看详情)+\\s*$", "");
        return cleaned.trim();
    }

    private static List<String[]> basicPairs(Document doc) {
        List<String[]> pairs = new ArrayList<>();
        Element basic = doc.selectFirst("div.basic-main");
        if (basic == null) return pairs;
        for (Element tr : basic.select("tr")) {
            List<Element> cells = new ArrayList<>();
            for (Element td : tr.children()) if ("td".equals(td.tagName())) cells.add(td);
            if (cells.isEmpty()) continue;
            if (cells.size() == 1) continue;
            for (int i = 0; i + 1 < cells.size(); i += 2) {
                String name = cleanText(cells.get(i).text());
                String value = cleanText(cells.get(i + 1).text());
                if (name.isEmpty()) continue;
                if (name.equals("受理条件") || name.equals("办理时间和地点") || name.equals("咨询方式")) {
                    // 这三项通常占整行（跨列），按整行文本处理
                    String full = cleanText(tr.text());
                    int pos = full.indexOf(name);
                    value = pos >= 0 ? full.substring(pos + name.length()).trim() : value;
                    if (!value.isBlank()) pairs.add(new String[]{name, value});
                    break;
                }
                if (!value.isBlank()) pairs.add(new String[]{name, value});
            }
        }
        return pairs;
    }

    private static String pairValue(List<String[]> basic, String name) {
        for (String[] p : basic) if (name.equals(p[0])) return p[1];
        return "";
    }

    private static String firstText(Document doc, String selector) {
        Element el = doc.selectFirst(selector);
        return el == null ? "" : el.text().trim();
    }

    private static String cleanTitle(String title) {
        if (title == null) return "";
        String t = title.trim();
        int cut = t.indexOf('_');
        return cut > 0 ? t.substring(0, cut).trim() : t;
    }

    /** 提取内嵌 JS 变量 `var name = [...]/{...};` 并解析为 JSON。 */
    static JsonNode extractJsJson(String html, String name) {
        Pattern p = Pattern.compile("(?:var|let|const)\\s+" + Pattern.quote(name) + "\\s*=\\s*");
        Matcher m = p.matcher(html);
        while (m.find()) {
            int start = m.end();
            while (start < html.length() && Character.isWhitespace(html.charAt(start))) start++;
            if (start >= html.length()) return null;
            char open = html.charAt(start);
            if (open != '[' && open != '{') continue;
            char close = open == '[' ? ']' : '}';
            int depth = 0;
            char inStr = 0;
            boolean esc = false;
            int end = -1;
            for (int i = start; i < html.length(); i++) {
                char c = html.charAt(i);
                if (inStr != 0) {
                    if (esc) esc = false;
                    else if (c == '\\') esc = true;
                    else if (c == inStr) inStr = 0;
                } else if (c == '"' || c == '\'') {
                    inStr = c;
                } else if (c == open) {
                    depth++;
                } else if (c == close) {
                    depth--;
                    if (depth == 0) { end = i; break; }
                }
            }
            if (end < 0) continue;
            try {
                return MAPPER.readTree(html.substring(start, end + 1));
            } catch (Exception ignored) {
                // 继续寻找下一个同名声明
            }
        }
        return null;
    }

    private static String extractJsString(String html, String name) {
        Pattern p = Pattern.compile("(?:var|let|const)\\s+" + Pattern.quote(name) + "\\s*=\\s*['\"]([^'\"]*)['\"]");
        Matcher m = p.matcher(html);
        return m.find() ? m.group(1) : "";
    }

    private static String esc(String text) {
        if (text == null) return "";
        return text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
    }

    /** 简易 Markdown 行拼装器，统一空行与列表格式。 */
    private static final class Md {
        private final StringBuilder b = new StringBuilder();

        Md line(String s) { b.append(s).append('\n'); return this; }

        Md section(String title) {
            if (b.length() > 0) b.append('\n');
            return line("## " + title).line("");
        }

        Md sub(String title) {
            b.append('\n');
            return line(title).line("");
        }

        Md text(String text) {
            if (text == null) return this;
            for (String para : text.split("\\r?\\n")) {
                String t = para.trim();
                if (!t.isEmpty()) b.append(t).append('\n');
            }
            return this;
        }

        Md bullet(String text) { return line("- " + text); }

        Md details(List<String> lines) {
            if (lines.size() == 1) return line(lines.getFirst());
            lines.forEach(this::bullet);
            return this;
        }

        Md kv(String key, String value) {
            if (value == null || value.isBlank()) return this;
            return line("- " + key + "：" + value.replaceAll("\\s+", " ").trim());
        }

        Md quote(String text) {
            for (String para : text.split("\\r?\\n")) {
                String t = para.trim();
                if (!t.isEmpty()) b.append("> ").append(t).append('\n');
            }
            return this;
        }

        String build() { return b.toString().replaceAll("\\n{3,}", "\n\n").strip() + "\n"; }
    }
}

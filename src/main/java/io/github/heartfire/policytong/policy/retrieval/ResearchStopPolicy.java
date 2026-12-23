package io.github.heartfire.policytong.policy.retrieval;

import io.github.heartfire.policytong.policy.agent.EvidenceGapPolicy;
import org.springframework.ai.document.Document;

import java.net.URI;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 政策查证的证据缺口规则：从本轮问题识别影响结论的缺口（资格条件、材料、受理地点、当前效力），
 * 只有当同事项、同地区的官方原文同时覆盖这些缺口时，才允许提前结束工具循环进入作答。
 */
public final class ResearchStopPolicy implements EvidenceGapPolicy {
    public enum Aspect { ELIGIBILITY, MATERIALS, LOCATION, VALIDITY }

    private static final List<String> TOPIC_TERMS = List.of(
            "灵活就业社会保险补贴", "灵活就业社保补贴", "社会保险补贴", "灵活就业补贴", "社保补贴",
            "灵活就业登记", "失业登记", "登记失业", "公益性岗位", "创业补贴", "就业补贴", "培训补贴",
            "公租房", "保障性住房", "人才公寓", "人才补贴", "随军家属", "住房公积金", "公积金",
            "烟草制品", "零售点", "学位", "入学", "落户", "租金补贴", "岗位补贴", "社会保险",
            "补贴", "补助", "津贴", "奖励");

    private static final Pattern YEAR_AGE = Pattern.compile("(?<!\\d)\\d{1,2}\\s*周岁");
    private static final Pattern QUOTED = Pattern.compile("《([^》]{2,80})》");
    private static final Pattern REGION_LEADING = Pattern.compile(
            "^(?:[\\p{IsHan}]{2,10}?(?:特别行政区|自治区|自治州|自治县|自治旗|地区|省|市|区|县|旗|盟))");
    private static final Pattern POLICY_SUFFIX = Pattern.compile(
            "(?:实施办法|管理办法|暂行办法|办法|规定|通知|细则|实施方案|方案|意见|决定)$");

    private static final Pattern MATERIALS_WORDS = Pattern.compile(
            "材料|提交|提供|携带|原件|复印件");
    private static final Pattern MATERIALS_ITEMS = Pattern.compile(
            "身份证|户口本|户口簿|银行卡|社保卡|证明材料|申请表|复印件|营业执照|居住证");
    private static final Pattern LOCATION_WORDS = Pattern.compile(
            "便民服务中心|政务大厅|政务服务大厅|受理地点|办理地点|经办机构|街道\\(镇\\)|街道（镇）|社区服务站|人力资源社会保障|人力资源和社会保障|社保经办|服务窗口|窗口办理");
    private static final Pattern ELIGIBILITY_WORDS = Pattern.compile(
            "条件|资格|适用对象|申请对象|补贴对象|符合|周岁|登记失业|失业登记|灵活就业登记|缴费|补贴期限|享受期限|未享受");
    private static final Pattern VALIDITY_WORDS = Pattern.compile(
            "废止|失效|施行|生效|有效期|修订|有效期至");

    private final String requestedRegion;
    private final Set<String> questionRegions;
    private final Set<String> topicTerms;
    private final Set<Aspect> aspects;

    public ResearchStopPolicy(String question, String requestedRegion) {
        String text = question == null ? "" : question;
        this.requestedRegion = requestedRegion == null || requestedRegion.isBlank() ? null : requestedRegion;
        this.questionRegions = PolicyRegionScope.regionsIn(text, Set.of());
        this.topicTerms = topicTerms(text, this.requestedRegion);
        this.aspects = aspects(text);
    }

    public Set<Aspect> aspects() {
        return aspects;
    }

    public Set<String> topicTerms() {
        return topicTerms;
    }

    @Override
    public int gapCount() {
        return aspects.size();
    }

    @Override
    public int coveredGaps(List<Document> documents) {
        if (documents == null || documents.isEmpty() || aspects.isEmpty()) return 0;
        List<Document> qualified = documents.stream().filter(document -> official(document))
                .filter(this::regionCompatible).filter(this::sameMatter).toList();
        if (qualified.isEmpty()) return 0;
        int covered = 0;
        for (Aspect aspect : aspects) {
            if (qualified.stream().anyMatch(document -> covers(aspect, document))) covered++;
        }
        return covered;
    }

    boolean hasApplicableEvidence(List<Document> documents) {
        return documents.stream().anyMatch(document -> official(document) && regionCompatible(document) && sameMatter(document));
    }

    private boolean covers(Aspect aspect, Document document) {
        String text = document.getText() == null ? "" : document.getText();
        String title = text(document.getMetadata(), "title");
        return switch (aspect) {
            case MATERIALS -> MATERIALS_WORDS.matcher(text).find() && MATERIALS_ITEMS.matcher(text).find();
            case LOCATION -> LOCATION_WORDS.matcher(text).find();
            case ELIGIBILITY -> ELIGIBILITY_WORDS.matcher(text).find();
            case VALIDITY -> VALIDITY_WORDS.matcher(text).find() || title.contains("废止") || title.contains("失效");
        };
    }

    /** 知识库资料视为官方收录；联网资料要求来自政府域名，非官方站点只作为线索不触发提前停止。 */
    private static boolean official(Document document) {
        Map<String, Object> metadata = document.getMetadata();
        if (!"WEB".equalsIgnoreCase(text(metadata, "source_kind"))) return true;
        String url = text(metadata, "source_url");
        if (url.isBlank()) return false;
        try {
            URI uri = URI.create(url);
            String host = uri.getHost();
            return host != null && ("gov.cn".equalsIgnoreCase(host) || host.toLowerCase(java.util.Locale.ROOT).endsWith(".gov.cn"));
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private boolean regionCompatible(Document document) {
        if (requestedRegion == null) return true;
        Map<String, Object> metadata = document.getMetadata();
        return !PolicyRegionScope.isOtherRegion(requestedRegion, text(metadata, "region"),
                text(metadata, "title"), text(metadata, "issuing_organs"), Set.of(), questionRegions);
    }

    private boolean sameMatter(Document document) {
        if (topicTerms.isEmpty()) return true;
        String haystack = text(document.getMetadata(), "title") + "\n"
                + (document.getText() == null ? "" : document.getText());
        return topicTerms.stream().anyMatch(haystack::contains);
    }

    private static Set<Aspect> aspects(String question) {
        var result = new LinkedHashSet<Aspect>();
        if (Pattern.compile("材料|带什么|证件|清单|提交|原件").matcher(question).find()) result.add(Aspect.MATERIALS);
        if (Pattern.compile("地点|哪里办|哪里办理|在哪办|线下|受理地点|办理地点|窗口|政务大厅").matcher(question).find()) {
            result.add(Aspect.LOCATION);
        }
        if (Pattern.compile("资格|条件|符合|能不能|是否满足|能否申请|适应对象|适用对象").matcher(question).find()) {
            result.add(Aspect.ELIGIBILITY);
        }
        if (Pattern.compile("有效|效力|废止|失效|现行|施行|生效").matcher(question).find()) result.add(Aspect.VALIDITY);
        return result;
    }

    private static Set<String> topicTerms(String question, String requestedRegion) {
        var terms = new LinkedHashSet<String>();
        String text = requestedRegion == null ? question : question.replace(requestedRegion, "");
        // 去除个人情况数字，避免把年龄等当作事项关键词。
        text = YEAR_AGE.matcher(text).replaceAll("");
        TOPIC_TERMS.stream().filter(text::contains).forEach(terms::add);
        Matcher quoted = QUOTED.matcher(question);
        while (quoted.find()) {
            String title = quoted.group(1).strip();
            String withoutRegion = REGION_LEADING.matcher(title).replaceFirst("");
            withoutRegion = POLICY_SUFFIX.matcher(withoutRegion).replaceFirst("");
            for (String part : withoutRegion.split("[和与及、，,的]")) {
                String token = part.strip();
                if (token.length() >= 2) {
                    terms.add(token);
                    if (token.length() > 4) terms.add(token.substring(0, 4));
                }
            }
        }
        if (terms.isEmpty()) {
            // 去掉常见提问词后保留连续汉字片段作为事项线索；过短或过于泛化的词不参与。
            String stripped = text.replaceAll("深度分析|请问|怎么样|怎么|什么|哪些|哪里|如何|是否|可以|需要|办理|申请|材料|地点|条件|资格|线下|线上|我们|我的|吗|呢|的|了|和|与|及|是|在|要|带|去|我", " ");
            for (String run : stripped.split("[^\\p{IsHan}]+")) {
                if (run.length() >= 2 && run.length() <= 12 && !run.matches(".*(?:什么|哪些|怎么|办理|申请|材料|条件).*")) {
                    terms.add(run);
                }
            }
        }
        // 长词覆盖时保留较短事项词，提高对片段正文的命中率。
        var expanded = new ArrayList<>(terms);
        for (String term : terms) {
            if (term.length() >= 6) expanded.add(term.substring(0, 4));
            if (term.length() >= 5) expanded.add(term.substring(term.length() - 4));
        }
        return new LinkedHashSet<>(expanded);
    }

    private static String text(Map<String, Object> metadata, String key) {
        Object value = metadata == null ? null : metadata.get(key);
        return value == null ? "" : String.valueOf(value);
    }
}

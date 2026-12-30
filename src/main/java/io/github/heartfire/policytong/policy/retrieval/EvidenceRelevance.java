package io.github.heartfire.policytong.policy.retrieval;

import org.springframework.ai.document.Document;

import java.net.URI;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 证据相关度打分：用于回答 prompt 侧的相关度筛选（只决定是否在上下文展开正文，
 * 不修改 {@link PolicyEvidenceService.Evidence} 原文、来源列表和引用原文抽屉）。
 *
 * <p>打分基于可解释的启发式信号：问题主题词在标题/正文中的命中（标题权重更高）、
 * 问题引用文件名、问题所问方面（材料/条件/地点/时效/期限/金额）的条款命中、
 * 问题二元词命中，以及官方来源/指南/废止通知加权；对与问题主题无关的超长附件表格 chunk
 * 降低优先级，避免单个几万字附件挤占证据上下文预算。</p>
 */
public final class EvidenceRelevance {
    public static final int MIN_SCORE = 8;
    public static final double RELATIVE_THRESHOLD = 0.4;

    private static final List<Pattern[]> ASPECTS = List.of(
            new Pattern[]{Pattern.compile("材料|带什么|证件|清单|提交"),
                    Pattern.compile("材料|身份证|户口本|户口簿|银行卡|社保卡|提交|原件|复印件|申请表")},
            new Pattern[]{Pattern.compile("条件|资格|符合|能不能|申请"),
                    Pattern.compile("第二条|第三条|条件|资格|对象|周岁|登记失业|灵活就业登记|缴费|未享受")},
            new Pattern[]{Pattern.compile("地点|哪里办|在哪办|线下|受理|窗口"),
                    Pattern.compile("便民服务中心|政务大厅|政务服务大厅|受理地点|办理地点|街道|窗口")},
            new Pattern[]{Pattern.compile("有效|效力|废止|失效|现行|施行|生效"),
                    Pattern.compile("废止|失效|施行|生效|有效期")},
            new Pattern[]{Pattern.compile("期限|享受期|累计|多久"),
                    Pattern.compile("期限|累计|享受|最长|年|月")},
            new Pattern[]{Pattern.compile("金额|标准|多少|补贴"),
                    Pattern.compile("标准|金额|元|每人|每月")}
    );
    private static final Pattern QUOTED_TITLE = Pattern.compile("《([^》]{2,80})》");
    private static final Pattern OFFICIAL_GUIDE = Pattern.compile(".*(办事指南|服务指南|申报指南|办理指南).*");
    private static final Pattern ABOLITION_TITLE = Pattern.compile(".*(废止|失效).*");
    private static final Pattern VALIDITY_INTENT = Pattern.compile(".*(有效|效力|废止|失效|现行).*");
    private static final Set<String> STOP_BIGRAMS = Set.of(
            "什么", "怎么", "如何", "可以", "需要", "哪些", "多少", "哪里", "是否", "这是", "一下", "的话", "请问", "能否");

    private EvidenceRelevance() { }

    public static int score(String question, PolicyEvidenceService.Evidence item) {
        if (item == null) return 0;
        return score(question, item.title(), item.text(), item.sourceUrl(), item.location());
    }

    public static int score(String question, String title, String text, String sourceUrl, String location) {
        if (question == null || question.isBlank()) return 0;
        String safeTitle = title == null ? "" : title;
        String safeText = text == null ? "" : text;
        String haystack = safeTitle + "\n" + safeText;
        String safeLocation = location == null ? "" : location;

        Set<String> topics = new ResearchStopPolicy(question, null).topicTerms();
        int titleTopics = 0;
        int bodyTopics = 0;
        for (String topic : topics) {
            if (topic.length() < 2) continue;
            if (safeTitle.contains(topic)) titleTopics++;
            else if (safeText.contains(topic)) bodyTopics++;
        }
        int score = Math.min(titleTopics, 2) * 6 + Math.min(bodyTopics, 3) * 2;

        boolean quotedMatch = false;
        Matcher quoted = QUOTED_TITLE.matcher(question);
        while (quoted.find()) {
            String name = quoted.group(1);
            if (name.isBlank()) continue;
            if (safeTitle.contains(name)) {
                score += 12;
                quotedMatch = true;
            } else if (safeText.contains(name)) {
                score += 4;
            }
        }

        for (Pattern[] aspect : ASPECTS) {
            if (!aspect[0].matcher(question).find()) continue;
            Matcher matcher = aspect[1].matcher(haystack);
            int hits = 0;
            while (matcher.find() && hits < 4) hits++;
            if (hits > 0) score += 4 + hits;
        }

        Set<String> bigrams = bigrams(question);
        int titleHits = 0;
        int bodyHits = 0;
        for (String bigram : bigrams) {
            if (safeTitle.contains(bigram)) titleHits++;
            if (safeText.contains(bigram)) bodyHits++;
        }
        score += Math.min(titleHits * 2, 8) + Math.min(bodyHits, 6);

        if (isOfficial(sourceUrl)) score += 1;
        if (OFFICIAL_GUIDE.matcher(safeTitle).matches()) score += 2;
        if (ABOLITION_TITLE.matcher(safeTitle).matches() && VALIDITY_INTENT.matcher(question).matches()) score += 2;

        if (safeText.length() > 3000 && titleTopics == 0) score -= 8;
        if (safeText.length() > 2000 && titleHits == 0) score -= 4;
        // 与问题主题无关的超长附件表格 chunk（MinerU/表格/Excel 解析）优先级降到最低，
        // 避免 1 个几万字附件挤占相关条款的证据上下文预算；完整原文仍在 evidence / 引用原文中。
        boolean policyAttachment = isPolicyAttachmentChunk(safeLocation);
        if (policyAttachment && safeText.length() > 3000 && titleTopics == 0 && !quotedMatch) {
            score = Math.min(score, 6);
        }
        return Math.max(0, score);
    }

    /** 仅当 topScore 足够强时才启用筛选；输出 0 表示不过滤（全部保留）。 */
    public static int selectionThreshold(int topScore) {
        if (topScore < MIN_SCORE) return 0;
        return Math.max(MIN_SCORE, (int) Math.ceil(topScore * RELATIVE_THRESHOLD));
    }

    public static int score(String question, Document document) {
        if (document == null) return 0;
        Map<String, Object> metadata = document.getMetadata() == null ? Map.of() : document.getMetadata();
        return score(question,
                string(metadata.get("title")),
                document.getText(),
                string(metadata.get("source_url")),
                string(metadata.get("location")));
    }

    private static boolean isPolicyAttachmentChunk(String location) {
        if (location == null) return false;
        String value = location.strip().toLowerCase(Locale.ROOT);
        return value.startsWith("mineru") || value.startsWith("table") || value.startsWith("sheet");
    }

    private static boolean isOfficial(String sourceUrl) {
        if (sourceUrl == null || sourceUrl.isBlank()) return true; // 本地知识库资料视为官方收录
        try {
            URI uri = URI.create(sourceUrl);
            String host = uri.getHost();
            if (host == null) return false;
            String lower = host.toLowerCase(Locale.ROOT);
            return lower.equals("gov.cn") || lower.endsWith(".gov.cn");
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private static Set<String> bigrams(String question) {
        String clean = question.replaceAll("[^\\p{IsHan}A-Za-z0-9]", "");
        Set<String> result = new LinkedHashSet<>();
        for (int i = 0; i + 1 < clean.length(); i++) {
            String bigram = clean.substring(i, i + 2);
            if (!STOP_BIGRAMS.contains(bigram)) result.add(bigram);
        }
        return result;
    }

    private static String string(Object value) {
        return value == null ? "" : String.valueOf(value);
    }
}

package io.github.heartfire.policytong.policy.retrieval;

import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import org.springframework.ai.document.Document;

/** 咨询事项的适用范围。缺少办理地时停在追问阶段。 */
public record PolicyQuestionScope(boolean national, List<String> regions) {
    private static final Pattern NATIONAL = Pattern.compile("全国|国家层面|国家统一|中央层面");
    private static final Pattern REGION = Pattern.compile("[\\p{IsHan}]{2,15}(?:特别行政区|自治区|自治州|自治县|自治旗|地区|省|市|区|县|旗|盟)");
    private static final Pattern SUFFIX = Pattern.compile("(?:特别行政区|自治区|自治州|自治县|自治旗|地区|[省市区县旗盟])$");
    /** 用户点名具体文件（标题/文种）时，可先检索该文件再按时效与适用范围作答，不因未写办理地追问。 */
    private static final Pattern NAMED_DOCUMENT = Pattern.compile(
            "《[^》]{2,80}》|(?:办法|规定|通告|通知|公告|决定|细则|条例|规划|实施方案|批复|复函)");

    public PolicyQuestionScope {
        regions = List.copyOf(regions);
    }

    public boolean unresolved() { return !national && regions.isEmpty(); }

    public String singleRegion() {
        return regions.size() == 1 ? regions.getFirst() : null;
    }

    static PolicyQuestionScope fromText(String question) {
        var regions = PolicyRegionScope.regionsIn(question, Set.of());
        int deepest = regions.stream().mapToInt(PolicyRegionScope::level).max().orElse(0);
        return new PolicyQuestionScope(deepest == 0 && NATIONAL.matcher(question).find(),
                regions.stream().filter(region -> PolicyRegionScope.level(region) == deepest).toList());
    }

    static boolean validRegion(String name) { return REGION.matcher(name).matches(); }

    static boolean namedDocument(String text) {
        return text != null && NAMED_DOCUMENT.matcher(text).find();
    }

    static boolean mentioned(String userText, String region) {
        return userText.contains(SUFFIX.matcher(region).replaceFirst(""));
    }

    private static final String BEIJING_ROOT = "北京市";

    public boolean accepts(Document document, String question) {
        return accepts(document, question, Set.of());
    }

    public boolean accepts(Document document, String question, Set<String> coveredRegions) {
        if (unresolved()) return true;
        var metadata = document.getMetadata();
        String region = metadata.getOrDefault("region", "").toString();
        String title = metadata.getOrDefault("title", "").toString();
        String organs = metadata.getOrDefault("issuing_organs", "").toString();
        String host = "";
        try {
            host = java.util.Objects.toString(java.net.URI.create(metadata.getOrDefault("source_url", "").toString()).getHost(), "")
                    .toLowerCase(java.util.Locale.ROOT);
        } catch (IllegalArgumentException ignored) { }
        boolean beijingSource = host.equals("beijing.gov.cn") || host.endsWith(".beijing.gov.cn");
        if (beijingSource && region.isBlank()) region = BEIJING_ROOT;
        var coverage = new java.util.LinkedHashSet<>(PolicyRegionScope.regionsIn(question, Set.of()));
        coverage.addAll(regions);
        Set<String> covered = coveredRegions == null ? Set.of() : coveredRegions;
        if (national && namedDocument(question)) return true;
        if (national) {
            return !beijingSource && PolicyRegionScope.leadingRegions(region).isEmpty()
                    && PolicyRegionScope.leadingRegions(title).isEmpty();
        }
        for (String target : regions) {
            if (beijingSource && !covered.contains(target)) continue;
            if (!PolicyRegionScope.isOtherRegion(target, region, title, organs, Set.of(), coverage)) return true;
        }
        return false;
    }
}

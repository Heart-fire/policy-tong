package io.github.heartfire.policytong.policy.retrieval;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 从问题与资料元数据中识别行政区划，用于检索时排除其他地区的同级资料。
 * 不内置具体地名：通过行政区划后缀解析，并结合知识库已收录地区字典（可为空）识别自由文本中的地名。
 */
final class PolicyRegionScope {
    private static final String SUFFIXES = "特别行政区|自治区|自治州|自治县|自治旗|地区|省|市|区|县|旗|盟";
    private static final Pattern LEADING_REGION = Pattern.compile("([\\p{IsHan}]{2,10}?(?:" + SUFFIXES + "))");
    private static final Pattern NON_REGION_WORDS = Pattern.compile(
            ".*(?:人民|政府|委员会|办公厅|办公室|关于|管理|中心|法院|检察院|公司|医院|大学|学校|局|厅|委).*");
    private static final Pattern GENERIC_STOP_WORDS = Pattern.compile(
            ".*(?:哪些|哪个|哪里|哪儿|什么|怎么|如何|这个|那个|一个|每个|所有|各个|全部|本地|当地|所在|以上|以下|上述|相关|有关|政策|办理|申请|材料|条件|流程|补贴|社保|我们|你们|他们).*");
    private static final int MAX_LEADING_TOKENS = 2;

    private PolicyRegionScope() { }

    /** 问题里明确写出的最具体地区；同时出现多个同级地区或无法识别时返回 null。 */
    static String singleRequestedRegion(String question, Set<String> knownRegions) {
        if (question == null) return null;
        var regions = regionsIn(question, knownRegions);
        if (regions.isEmpty()) return null;
        int maxLevel = regions.stream().mapToInt(PolicyRegionScope::level).max().orElse(0);
        var specific = regions.stream().filter(region -> level(region) == maxLevel).toList();
        return specific.size() == 1 ? specific.getFirst() : null;
    }

    /** 改写前后最具体的地区集合必须一致，防止改写丢失或替换用户明确写出的地区。 */
    static boolean preservesExplicitRegion(String original, String rewritten, Set<String> knownRegions) {
        var explicit = mostSpecific(regionsIn(original, knownRegions));
        return explicit.isEmpty() || explicit.equals(mostSpecific(regionsIn(rewritten, knownRegions)));
    }

    /**
     * 判断资料是否属于与请求地区同级的其他地区。
     * 上级机关（如省级/市级部门）发文、地区字段为上级或资料含多个地区时保留，交给适用范围判断。
     */
    static boolean isOtherRegion(String requested, String region, String title, String issuingOrgans, Set<String> knownRegions) {
        return isOtherRegion(requested, region, title, issuingOrgans, knownRegions, Set.of());
    }

    /**
     * 同 {@link #isOtherRegion(String, String, String, String, Set)}，额外结合本轮问题里明确出现的地区链过滤跨省/跨市无关资料。
     * 例如问题“杭州市西湖区…”时，问题地区集合含杭州市；上级/同级资料若写明“北京市”，与杭州市同级冲突，应判为其他地区。
     * 只提到“海淀区”时没有出现冲突的市级地区，仍保留“北京市”资料，避免误杀上级政策。
     */
    static boolean isOtherRegion(String requested, String region, String title, String issuingOrgans,
                                 Set<String> knownRegions, Set<String> questionRegions) {
        if (requested == null) return false;
        int requestedLevel = level(requested);
        Set<String> docRegions = new LinkedHashSet<>();
        Set<String> higherRegions = new LinkedHashSet<>();
        collectTokens(leadingRegions(region), requestedLevel, docRegions, higherRegions);
        collectTokens(leadingRegions(title), requestedLevel, docRegions, higherRegions);
        for (String rawOrgan : issuingOrgans == null ? new String[0] : issuingOrgans.split("、")) {
            var tokens = leadingRegions(rawOrgan);
            if (tokens.isEmpty()) continue;
            String jurisdiction = tokens.getLast();
            int organLevel = level(jurisdiction);
            if (organLevel < requestedLevel) {
                // 上级机关保留前提：与问题中出现的同级地区不冲突；冲突时继续按普通资料参与判定。
                if (compatibleHigher(jurisdiction, questionRegions)) return false;
                higherRegions.add(jurisdiction);
                collectTokens(tokens, requestedLevel, docRegions, higherRegions);
                continue;
            }
            collectTokens(tokens, requestedLevel, docRegions, higherRegions);
            if (organLevel == requestedLevel) docRegions.add(jurisdiction);
        }
        if (docRegions.size() > 1) return false;
        if (docRegions.size() == 1) return !docRegions.contains(requested);
        if (!higherRegions.isEmpty()) {
            return higherRegions.stream().noneMatch(higher -> compatibleHigher(higher, questionRegions));
        }
        return false;
    }

    private static void collectTokens(List<String> tokens, int requestedLevel,
                                      Set<String> docRegions, Set<String> higherRegions) {
        for (String token : tokens) {
            int tokenLevel = level(token);
            if (tokenLevel == requestedLevel) docRegions.add(token);
            else if (tokenLevel < requestedLevel) higherRegions.add(token);
        }
    }

    /** 上级/同城地区与问题中明确出现的地区是否兼容；问题未提及其他同级地区时保守保留。 */
    private static boolean compatibleHigher(String higher, Set<String> questionRegions) {
        if (questionRegions == null || questionRegions.isEmpty()) return true;
        if (questionRegions.contains(higher)) return true;
        int higherLevel = level(higher);
        for (String mentioned : questionRegions) {
            if (mentioned != null && level(mentioned) == higherLevel && !mentioned.equals(higher)) return false;
        }
        return true;
    }

    /** 识别一段文本中提到的地区：优先使用知识库地区字典，字典为空或未命中时按行政区划后缀回退解析。 */
    static Set<String> regionsIn(String text, Set<String> knownRegions) {
        if (text == null || text.isBlank()) return Set.of();
        Set<String> found = dictionaryMentions(text, knownRegions);
        if (found.isEmpty()) found = fallbackMentions(text);
        return found;
    }

    private static Set<String> dictionaryMentions(String text, Set<String> knownRegions) {
        var found = new LinkedHashSet<String>();
        if (knownRegions == null || knownRegions.isEmpty()) return found;
        var names = knownRegions.stream().filter(name -> name != null && name.length() >= 3)
                .sorted(Comparator.comparingInt(String::length).reversed()).toList();
        boolean[] used = new boolean[text.length()];
        for (String name : names) {
            int from = 0;
            while (true) {
                int index = text.indexOf(name, from);
                if (index < 0) break;
                boolean overlap = false;
                for (int i = index; i < index + name.length(); i++) {
                    if (used[i]) { overlap = true; break; }
                }
                if (!overlap) {
                    found.add(name);
                    for (int i = index; i < index + name.length(); i++) used[i] = true;
                }
                from = index + name.length();
            }
        }
        return found;
    }

    /** 无字典时的兜底：按后缀向前取两个汉字；过滤常见非地名词语，宁可漏识别也不误过滤。 */
    private static Set<String> fallbackMentions(String text) {
        var found = new LinkedHashSet<String>();
        int i = 0;
        while (i < text.length()) {
            String suffix = multiSuffixAt(text, i);
            if (suffix == null && "省市区县旗盟".indexOf(text.charAt(i)) >= 0) {
                suffix = String.valueOf(text.charAt(i));
            }
            if (suffix == null) { i++; continue; }
            if (text.startsWith("市场", i) || text.startsWith("市民", i) || text.startsWith("区分", i)
                    || text.startsWith("区域", i) || text.startsWith("区别", i)) {
                i += suffix.length();
                continue;
            }
            // 非行政区划的「X区/地区」组合，避免「部分街区」「社区」「部分地区」被当作地名。
            // 注意不能过滤山/港/矿/林/郊：南山区、港口区、峰峰矿区、神农架林区、郊区都是真实行政区名。
            if ("区".equals(suffix) && i > 0
                    && "街园景小校辖片厂库牧灾商展专住社".indexOf(text.charAt(i - 1)) >= 0) {
                i += suffix.length();
                continue;
            }
            if ("地区".equals(suffix) && i > 0 && "分本该各些这一同在".indexOf(text.charAt(i - 1)) >= 0) {
                i += suffix.length();
                continue;
            }
            int start = i;
            while (start > 0 && Character.UnicodeScript.of(text.charAt(start - 1)) == Character.UnicodeScript.HAN
                    && i - start < 10) {
                start--;
            }
            if (i - start >= 2) {
                String name = text.substring(i - 2, i) + suffix;
                if (!GENERIC_STOP_WORDS.matcher(name).matches() && !NON_REGION_WORDS.matcher(name).matches()) {
                    found.add(name);
                }
            }
            i += suffix.length();
        }
        return found;
    }

    private static String multiSuffixAt(String text, int index) {
        for (String suffix : List.of("特别行政区", "自治区", "自治州", "自治县", "自治旗", "地区")) {
            if (text.startsWith(suffix, index)) return suffix;
        }
        return null;
    }

    /** 文本开头连续的行政区划名称；如「中共北京市海淀区…」解析为「北京市」「海淀区」。 */
    static List<String> leadingRegions(String text) {
        if (text == null || text.isBlank()) return List.of();
        String value = text.strip();
        while (value.startsWith("中国共产党")) value = value.substring(5);
        while (value.startsWith("中共")) value = value.substring(2);
        var result = new ArrayList<String>();
        int position = 0;
        while (result.size() < MAX_LEADING_TOKENS && position < value.length()) {
            var matcher = LEADING_REGION.matcher(value).region(position, value.length());
            if (!matcher.lookingAt()) break;
            String token = matcher.group(1);
            if (!result.isEmpty() && NON_REGION_WORDS.matcher(token).find()) break;
            result.add(token);
            position = matcher.end();
        }
        return result;
    }

    /** 行政区划层级：省级=1，地市级=2，区县级=3。 */
    static int level(String region) {
        if (region.endsWith("省") || region.endsWith("自治区") || region.endsWith("特别行政区")) return 1;
        if (region.endsWith("自治州") || region.endsWith("地区") || region.endsWith("盟") || region.endsWith("市")) return 2;
        return 3;
    }

    private static Set<String> mostSpecific(Set<String> regions) {
        if (regions.isEmpty()) return Set.of();
        int maxLevel = regions.stream().mapToInt(PolicyRegionScope::level).max().orElse(0);
        Set<String> result = new LinkedHashSet<>();
        for (String region : regions) {
            if (level(region) == maxLevel) result.add(region);
        }
        return result;
    }

    private static void addAtLevel(Set<String> target, String region, int requestedLevel) {
        if (region != null && level(region) == requestedLevel) target.add(region);
    }

    private static String last(List<String> values) {
        return values.isEmpty() ? null : values.getLast();
    }
}

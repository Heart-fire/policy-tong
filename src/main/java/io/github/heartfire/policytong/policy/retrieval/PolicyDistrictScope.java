package io.github.heartfire.policytong.policy.retrieval;

import java.util.LinkedHashSet;
import java.util.Set;
import java.util.regex.Pattern;

/** 从明确写出的北京行政区识别问答与证据的地域范围。 */
final class PolicyDistrictScope {
    private static final String DISTRICTS = "东城区|西城区|朝阳区|海淀区|丰台区|石景山区|门头沟区|房山区"
            + "|通州区|顺义区|昌平区|大兴区|怀柔区|平谷区|密云区|延庆区";
    private static final Pattern DISTRICT = Pattern.compile(DISTRICTS);
    private static final Pattern DISTRICT_PREFIX = Pattern.compile("^(?:中共)?(?:北京市?)?(" + DISTRICTS + ")");

    private PolicyDistrictScope() { }

    static String singleRequestedDistrict(String question) {
        if (question == null) return null;
        var matcher = DISTRICT.matcher(question);
        String district = null;
        while (matcher.find()) {
            if (district != null && !district.equals(matcher.group())) return null;
            district = matcher.group();
        }
        return district;
    }

    static boolean isOtherDistrict(String requested, String region, String title, String issuingOrgans) {
        Set<String> districts = new LinkedHashSet<>();
        DISTRICT.matcher(region).results().forEach(match -> districts.add(match.group()));
        if (DISTRICT_PREFIX.matcher(title.strip()).find()) {
            DISTRICT.matcher(title).results().forEach(match -> districts.add(match.group()));
        }
        for (String rawOrgan : issuingOrgans.split("、")) {
            String organ = rawOrgan.strip();
            var district = DISTRICT_PREFIX.matcher(organ);
            if (district.find()) {
                districts.add(district.group(1));
            } else if (organ.startsWith("北京市") || organ.startsWith("中共北京市")) {
                // 市级机关共同发文时，仅凭区级来源标注无法判定适用范围。
                return false;
            }
        }
        // 多区联合发文或来源字段冲突时保留资料，交给适用范围判断。
        return districts.size() == 1 && !districts.contains(requested);
    }
}

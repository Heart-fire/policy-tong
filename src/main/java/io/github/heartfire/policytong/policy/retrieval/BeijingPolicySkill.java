package io.github.heartfire.policytong.policy.retrieval;

import io.github.heartfire.policytong.prompt.PromptRegistry;

import java.util.Arrays;
import java.util.Set;
import java.util.stream.Collectors;

/** 北京办事指引，仅对办理范围明确落在北京市内的问题加载。 */
public final class BeijingPolicySkill {
    public static final String ID = "beijing-policy";
    public static final String REGION = "北京市";

    private BeijingPolicySkill() { }

    private static class Coverage {
        static final Set<String> REGIONS = Arrays.stream(PromptRegistry.skill(ID, "references/regions.txt").strip().split("\\s+"))
                .collect(Collectors.toUnmodifiableSet());
    }

    public static boolean covers(String region) {
        return region != null && Coverage.REGIONS.contains(region);
    }

    public static boolean applies(PolicyQuestionScope scope, String question) {
        var mentions = PolicyRegionScope.regionsIn(question, Set.of());
        return !scope.regions().isEmpty() && scope.regions().stream().allMatch(BeijingPolicySkill::covers)
                && mentions.stream().noneMatch(region ->
                PolicyRegionScope.level(region) <= 2 && !REGION.equals(region));
    }

    public static String guidance() {
        return PromptRegistry.skill(ID, "SKILL.md") + "\n" + PromptRegistry.skill(ID, "references/sources.md");
    }
}

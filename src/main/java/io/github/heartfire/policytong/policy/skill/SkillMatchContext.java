package io.github.heartfire.policytong.policy.skill;

import io.github.heartfire.policytong.policy.retrieval.PolicyQuestionScope;

import java.util.Set;

/** Skill 路由上下文：服务端已知的模式、适用范围、意图和文种。 */
public record SkillMatchContext(
        SkillMode mode,
        PolicyQuestionScope scope,
        String question,
        Set<String> intents,
        String writingType) {

    public SkillMatchContext {
        intents = intents == null ? Set.of() : Set.copyOf(intents);
        question = question == null ? "" : question;
    }

    public static SkillMatchContext of(SkillMode mode, PolicyQuestionScope scope, String question) {
        return new SkillMatchContext(mode, scope, question, Set.of(), null);
    }

    public static SkillMatchContext of(SkillMode mode, PolicyQuestionScope scope, String question, Set<String> intents) {
        return new SkillMatchContext(mode, scope, question, intents, null);
    }

    public static SkillMatchContext forWriting(String writingType) {
        return new SkillMatchContext(SkillMode.WRITING, null, "", Set.of(), writingType);
    }
}

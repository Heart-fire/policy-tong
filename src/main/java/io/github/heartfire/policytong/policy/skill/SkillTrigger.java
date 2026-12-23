package io.github.heartfire.policytong.policy.skill;

import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/** Skill 触发条件；声明的多个维度按 AND 组合，同一维度内的多个值按 OR 组合。 */
public record SkillTrigger(
        boolean region,
        Set<String> intentLabels,
        List<Pattern> patterns,
        Set<String> writingTypes) {

    public static final SkillTrigger NONE = new SkillTrigger(false, Set.of(), List.of(), Set.of());

    public SkillTrigger {
        intentLabels = intentLabels == null ? Set.of() : Set.copyOf(intentLabels);
        patterns = patterns == null ? List.of() : List.copyOf(patterns);
        writingTypes = writingTypes == null ? Set.of() : Set.copyOf(writingTypes);
    }

    public boolean isModeOnly() {
        return !region && intentLabels.isEmpty() && patterns.isEmpty() && writingTypes.isEmpty();
    }

    public boolean hasIntentCondition() {
        return !intentLabels.isEmpty() || !patterns.isEmpty();
    }

    public boolean matchesIntent(Set<String> intents, String question) {
        if (!intentLabels.isEmpty() && intents != null && intents.stream().anyMatch(intentLabels::contains)) {
            return true;
        }
        if (question == null || question.isBlank()) return false;
        return patterns.stream().anyMatch(pattern -> pattern.matcher(question).find());
    }

    public boolean matchesWritingType(String writingType) {
        if (writingTypes.isEmpty()) return true;
        if (writingTypes.contains("*")) return true;
        if (writingType == null || writingType.isBlank()) return false;
        String normalized = writingType.strip().toLowerCase(java.util.Locale.ROOT);
        return writingTypes.contains(normalized);
    }
}

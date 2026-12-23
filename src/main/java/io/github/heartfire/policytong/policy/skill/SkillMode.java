package io.github.heartfire.policytong.policy.skill;

import java.util.Locale;

/** Skill 可挂载的对话模式。 */
public enum SkillMode {
    QA("qa"),
    RESEARCH("research"),
    WRITING("writing");

    private final String id;

    SkillMode(String id) {
        this.id = id;
    }

    public String id() {
        return id;
    }

    public static SkillMode parse(String value) {
        if (value == null || value.isBlank()) throw new IllegalArgumentException("Skill 模式不能为空");
        String normalized = value.strip().toLowerCase(Locale.ROOT);
        for (SkillMode mode : values()) {
            if (mode.id.equals(normalized)) return mode;
        }
        throw new IllegalArgumentException("不支持的 Skill 模式：" + value);
    }
}

package io.github.heartfire.policytong.policy.skill;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * 已校验的 Skill 元数据与正文。
 * 资源文件（instructions / byWritingType / regionDictionary）只在命中或匹配时按需读取。
 */
public record Skill(
        String id,
        String version,
        String name,
        String title,
        String description,
        String whenToUse,
        Set<SkillMode> modes,
        int priority,
        SkillTrigger trigger,
        String body,
        List<String> instructions,
        Map<String, String> byWritingType,
        Optional<String> regionDictionary,
        Optional<Set<String>> tools) {

    public Skill {
        modes = Set.copyOf(modes);
        instructions = List.copyOf(instructions);
        byWritingType = Map.copyOf(byWritingType);
        regionDictionary = regionDictionary == null ? Optional.empty() : regionDictionary;
        tools = tools == null ? Optional.empty() : tools.map(Set::copyOf);
    }
}

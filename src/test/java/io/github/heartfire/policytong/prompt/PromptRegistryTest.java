package io.github.heartfire.policytong.prompt;

import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class PromptRegistryTest {
    @Test void loadsAndRendersPromptTemplates() {
        String rendered = PromptRegistry.render("dynamic/evidence", Map.of(
                "asOf", "2026-12-22",
                "citationRule", "引用规则",
                "effectivenessRule", "时效规则",
                "answerFormatRule", "格式规则",
                "evidence", "[E1] 示例证据"));
        assertTrue(rendered.contains("2026-12-22"));
        assertTrue(rendered.contains("[E1] 示例证据"));
        assertFalse(rendered.contains("{{"));
    }

    @Test void promptVersionIsStableAndContentAddressed() {
        var first = PromptRegistry.get("rules/citation");
        var second = PromptRegistry.get("rules/citation");
        assertSame(first, second);
        assertNotNull(first.version());
        assertEquals(12, first.version().length());
        assertNotEquals(first.version(), PromptRegistry.get("rules/answer-format").version());
    }

    @Test void rejectsMissingVariablesAndInvalidIds() {
        assertThrows(IllegalStateException.class,
                () -> PromptRegistry.render("dynamic/writing", Map.of("asOf", "2026-12-22")));
        assertThrows(IllegalArgumentException.class, () -> PromptRegistry.get("../system/qa"));
        assertThrows(IllegalArgumentException.class, () -> PromptRegistry.get(" "));
    }

    @Test void allPromptFamiliesAreAvailableFromResources() {
        for (String id : new String[]{
                "system/qa", "system/research", "system/research-plan", "system/writing", "system/preparation",
                "dynamic/evidence", "dynamic/writing", "dynamic/writing-type", "dynamic/preparation-constraints",
                "dynamic/research-plan", "rules/citation", "rules/effectiveness", "rules/answer-format",
                "tools/search-knowledge", "tools/read-document-chunk", "tools/web-fetch",
                "judge/answer-system", "judge/answer-user", "guard/intent-detection", "guard/safety-check"}) {
            assertFalse(PromptRegistry.text(id).isBlank(), id);
        }
    }
}

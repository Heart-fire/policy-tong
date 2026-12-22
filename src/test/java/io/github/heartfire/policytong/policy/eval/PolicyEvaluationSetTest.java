package io.github.heartfire.policytong.policy.eval;

import com.fasterxml.jackson.databind.JsonNode;
import io.github.heartfire.policytong.policy.document.CorpusFiles;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.HashSet;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class PolicyEvaluationSetTest {
    @Test void fixedEvaluationSetIsValidAndCoversAllThreeModes() throws Exception {
        JsonNode root = CorpusFiles.JSON.readTree(Path.of("evaluation/policy-eval-set.json").toFile());
        assertEquals("1.0", root.path("version").asText());
        JsonNode cases = root.path("cases");
        assertTrue(cases.isArray() && cases.size() >= 6);
        Set<String> ids = new HashSet<>();
        Set<String> modes = new HashSet<>();
        for (JsonNode item : cases) {
            String id = item.path("id").asText();
            assertTrue(id.matches("[a-z0-9-]{3,60}"), "非法用例 id: " + id);
            assertTrue(ids.add(id), "用例 id 重复: " + id);
            String mode = item.path("mode").asText();
            assertTrue(Set.of("qa", "research", "writing").contains(mode), "未知模式: " + mode);
            modes.add(mode);
            assertFalse(item.path("question").asText().isBlank());
            assertTrue(item.path("expectedKeywords").isArray());
            if ("writing".equals(mode)) assertFalse(item.path("writingType").asText().isBlank());
        }
        assertEquals(Set.of("qa", "research", "writing"), modes);
    }

    @Test void evaluationSetsHaveThreeDifficultyLevels() throws Exception {
        for (String file : new String[]{"evaluation/policy-eval-set.json", "evaluation/district-filter-eval-set.json"}) {
            JsonNode root = CorpusFiles.JSON.readTree(Path.of(file).toFile());
            Set<String> difficulties = new HashSet<>();
            for (JsonNode item : root.path("cases")) {
                String difficulty = item.path("difficulty").asText();
                assertTrue(Set.of("easy", "medium", "hard").contains(difficulty),
                        file + " 用例缺少合法难度: " + item.path("id").asText());
                difficulties.add(difficulty);
            }
            assertEquals(Set.of("easy", "medium", "hard"), difficulties, file);
        }
    }
}

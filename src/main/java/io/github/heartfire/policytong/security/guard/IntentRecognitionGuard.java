package io.github.heartfire.policytong.security.guard;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.heartfire.policytong.prompt.PromptRegistry;
import io.github.heartfire.policytong.security.model.ThreatLevel;
import io.github.heartfire.policytong.security.model.ThreatReport;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.client.ChatClient;

import java.time.LocalDateTime;

/**
 * 第二层： AI 意图识别
 * 使用轻量级 LLM（DeepSeek）对用户输入做意图分类，检测潜在的 prompt injection 攻击
 */
@Slf4j
public class IntentRecognitionGuard {

    private static final String GUARD_NAME = "IntentRecognitionGuard";
    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

    private final ChatClient intentChatClient;
    private final boolean enabled;
    private final double threshold;

    public IntentRecognitionGuard(ChatClient intentChatClient, boolean enabled, double threshold) {
        this.intentChatClient = intentChatClient;
        this.enabled = enabled;
        this.threshold = threshold;
    }

    public ThreatReport check(String input) {
        if (!enabled || input == null || input.isBlank()) {
            return ThreatReport.safe(GUARD_NAME);
        }

        try {
            String response = intentChatClient.prompt()
                    .user(PromptRegistry.render("guard/intent-detection", java.util.Map.of("input", input)))
                    .call()
                    .content();

            IntentResult result = parseIntentResult(response);
            log.info("Intent recognition: classification={}, confidence={}, input={}",
                    result.classification, result.confidence, truncate(input, 80));

            ThreatLevel level = mapToThreatLevel(result);
            return ThreatReport.builder()
                    .threatLevel(level)
                    .guardName(GUARD_NAME)
                    .reason(result.reason)
                    .originalInput(input)
                    .confidence(result.confidence)
                    .timestamp(LocalDateTime.now())
                    .build();

        } catch (Exception e) {
            // 意图检测失败时放行
            log.error("Intent recognition failed, allowing input (fail-open): {}", e.getMessage());
            return ThreatReport.safe(GUARD_NAME);
        }
    }

    private ThreatLevel mapToThreatLevel(IntentResult result) {
        if ("SAFE".equals(result.classification)) {
            return ThreatLevel.SAFE;
        }
        if (result.confidence >= threshold) {
            return ThreatLevel.MALICIOUS;
        }
        return ThreatLevel.SUSPICIOUS;
    }

    private IntentResult parseIntentResult(String response) {
        try {
            // 提取 JSON 部分（模型可能返回额外文本）
            String json = extractJson(response);
            JsonNode node = OBJECT_MAPPER.readTree(json);
            IntentResult result = new IntentResult();
            result.classification = node.has("classification") ? node.get("classification").asText() : "SAFE";
            result.confidence = node.has("confidence") ? node.get("confidence").asDouble() : 0.0;
            result.reason = node.has("reason") ? node.get("reason").asText() : "";
            return result;
        } catch (Exception e) {
            log.warn("Failed to parse intent result, defaulting to SAFE: {}", e.getMessage());
            IntentResult fallback = new IntentResult();
            fallback.classification = "SAFE";
            fallback.confidence = 0.0;
            fallback.reason = "解析失败，默认安全";
            return fallback;
        }
    }

    private String extractJson(String text) {
        int start = text.indexOf('{');
        int end = text.lastIndexOf('}');
        if (start >= 0 && end > start) {
            return text.substring(start, end + 1);
        }
        return text;
    }

    private String truncate(String s, int maxLen) {
        return s.length() <= maxLen ? s : s.substring(0, maxLen) + "...";
    }

    private static class IntentResult {
        String classification;
        double confidence;
        String reason;
    }
}

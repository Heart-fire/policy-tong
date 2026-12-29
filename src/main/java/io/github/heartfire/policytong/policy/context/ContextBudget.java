package io.github.heartfire.policytong.policy.context;

import org.springframework.ai.tokenizer.JTokkitTokenCountEstimator;

/**
 * 上下文预算计算：参考 WeKnora 的 toolResultBudget（observe.go）。
 * 按模型上下文窗口的 20% 推导工具结果/证据渲染预算，并夹在 [8192, 32768] token，
 * 避免用固定字符数拍脑袋截断内容；真实 token 仍以模型响应的 usage 为准。
 */
public final class ContextBudget {
    /** 未显式配置模型上下文窗口时的默认值，与 WeKnora DefaultMaxContextTokens 保持一致。 */
    public static final int DEFAULT_CONTEXT_WINDOW_TOKENS = 200_000;
    private static final int RESULT_TOKEN_FRACTION = 5;
    private static final int MIN_RESULT_TOKENS = 8 * 1024;
    private static final int MAX_RESULT_TOKENS = 32 * 1024;
    private static final JTokkitTokenCountEstimator TOKENS = new JTokkitTokenCountEstimator();

    private ContextBudget() { }

    /** 窗口未知时取上限；否则取窗口的 1/5 并夹在上下限之间。 */
    public static int toolResultBudget(int maxContextTokens) {
        if (maxContextTokens <= 0) return MAX_RESULT_TOKENS;
        int budget = maxContextTokens / RESULT_TOKEN_FRACTION;
        if (budget < MIN_RESULT_TOKENS) return MIN_RESULT_TOKENS;
        if (budget > MAX_RESULT_TOKENS) return MAX_RESULT_TOKENS;
        return budget;
    }

    /** 证据渲染预算与工具结果采用同一套窗口比例规则（A/B 验证更紧的 5% 预算会漏证据，已回退）。 */
    public static int evidenceBudget(int maxContextTokens) {
        return toolResultBudget(maxContextTokens);
    }

    /** 用项目已有的 cl100k 估算器估算文本 token；估算失败时退回 4 字符/token 的保守估算。 */
    public static int estimate(String text) {
        if (text == null || text.isEmpty()) return 0;
        try {
            return Math.max(1, TOKENS.estimate(text));
        } catch (RuntimeException e) {
            return (text.length() + 3) / 4;
        }
    }
}

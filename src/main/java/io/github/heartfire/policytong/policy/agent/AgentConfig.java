package io.github.heartfire.policytong.policy.agent;

import io.github.heartfire.policytong.policy.context.ContextBudget;

/** 深度思考 ReAct Agent 运行参数。轮数、工具总次数、时间预算与超时均可配置，其余为兜底保护值。 */
public record AgentConfig(int maxIterations, long llmTimeoutMs, long toolTimeoutMs,
                          int maxToolResultTokens, int maxToolCallsPerRound, int maxEmptyRetries,
                          int maxToolCalls, long timeBudgetMs, int maxNoProgressRounds) {
    public AgentConfig {
        if (maxIterations < 1 || maxIterations > 20) throw new IllegalArgumentException("最大迭代轮数必须在 1 至 20 之间");
        if (maxToolCallsPerRound < 1) throw new IllegalArgumentException("单轮工具调用上限必须大于零");
        if (maxEmptyRetries < 0) throw new IllegalArgumentException("空回复重试次数不能为负数");
        if (maxToolResultTokens < 500) throw new IllegalArgumentException("工具结果上下文预算过小");
        if (maxToolCalls < 1) throw new IllegalArgumentException("工具调用总次数上限必须大于零");
        if (timeBudgetMs < 1) throw new IllegalArgumentException("查证时间预算必须大于零");
        if (maxNoProgressRounds < 1) throw new IllegalArgumentException("无新增证据停止轮数必须大于零");
    }

    /** 兼容旧参数：工具总次数 8、查证预算 60 秒、连续 2 轮无进展停止。 */
    public AgentConfig(int maxIterations, long llmTimeoutMs, long toolTimeoutMs,
                       int maxToolResultTokens, int maxToolCallsPerRound, int maxEmptyRetries) {
        this(maxIterations, llmTimeoutMs, toolTimeoutMs, maxToolResultTokens, maxToolCallsPerRound, maxEmptyRetries,
                8, 60_000L, 2);
    }

    public static AgentConfig defaults() {
        return new AgentConfig(6, 120_000L, 60_000L,
                ContextBudget.toolResultBudget(ContextBudget.DEFAULT_CONTEXT_WINDOW_TOKENS),
                4, 2, 8, 60_000L, 2);
    }
}

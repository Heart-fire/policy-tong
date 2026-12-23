package io.github.heartfire.policytong.policy.agent;

/** 深度思考 ReAct Agent 运行参数。最大迭代与工具超时可配置，其余为兜底保护值。 */
public record AgentConfig(int maxIterations, long llmTimeoutMs, long toolTimeoutMs,
                          int maxToolCallOutputChars, int maxToolCallsPerRound, int maxEmptyRetries) {
    public AgentConfig {
        if (maxIterations < 1 || maxIterations > 20) throw new IllegalArgumentException("最大迭代轮数必须在 1 至 20 之间");
        if (maxToolCallsPerRound < 1) throw new IllegalArgumentException("单轮工具调用上限必须大于零");
        if (maxEmptyRetries < 0) throw new IllegalArgumentException("空回复重试次数不能为负数");
        if (maxToolCallOutputChars < 500) throw new IllegalArgumentException("工具输出上限过小");
    }

    public static AgentConfig defaults() {
        return new AgentConfig(6, 120_000L, 60_000L, 8_000, 4, 2);
    }
}

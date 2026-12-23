package io.github.heartfire.policytong.policy.agent;

import io.github.heartfire.policytong.policy.kb.KbScope;

import java.time.LocalDate;

/** 单次深度思考运行的上下文；知识库范围与基准日由服务端传入，不信任模型参数。 */
public record ToolContext(KbScope kbScope, LocalDate asOf, String question, String requestedRegion) { }

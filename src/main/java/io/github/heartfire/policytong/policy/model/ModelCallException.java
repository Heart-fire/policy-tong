package io.github.heartfire.policytong.policy.model;

import java.util.LinkedHashMap;
import java.util.Map;

/** 已在模型调用层完成分类的上游错误，可直接转换为 SSE 错误事件。 */
public final class ModelCallException extends RuntimeException {
    private final String code;
    private final String userMessage;
    private final long retryAfterSeconds;

    public ModelCallException(String code, String userMessage, long retryAfterSeconds, Throwable cause) {
        super(userMessage, cause);
        this.code = code;
        this.userMessage = userMessage;
        this.retryAfterSeconds = Math.max(0L, retryAfterSeconds);
    }

    public String code() { return code; }
    public String userMessage() { return userMessage; }
    public long retryAfterSeconds() { return retryAfterSeconds; }

    public Map<String, Object> toSseError() {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("type", "error");
        payload.put("code", code);
        payload.put("message", userMessage);
        if (retryAfterSeconds > 0) payload.put("retryAfterSeconds", retryAfterSeconds);
        return payload;
    }
}

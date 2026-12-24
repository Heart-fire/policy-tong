package io.github.heartfire.policytong.policy.model;

import java.lang.reflect.Method;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 把 Spring AI / DashScope / DeepSeek 等上游异常归类为：
 * - QUOTA_EXHAUSTED：共享额度/余额耗尽（需要冷却，影响所有使用该模型的请求）
 * - RATE_LIMITED：短期限流（RPM/TPM/并发/overloaded，通常可退避重试）
 * - AUTH_FAILED：API Key 无效/权限不足等配置问题（不重试，需要管理员介入）
 *
 * 不依赖具体 HTTP 客户端类型，通过反射兼容 RestClient/WebClient 与 SDK 异常。
 */
public final class ModelErrorClassifier {
    public enum Category { QUOTA_EXHAUSTED, RATE_LIMITED, AUTH_FAILED, NONE }

    public record Result(Category category, int statusCode, long retryAfterSeconds) {
        public static Result none() { return new Result(Category.NONE, 0, 0); }
    }

    private static final Pattern LOGGED_STATUS = Pattern.compile("(?i)(?:http|status|code|error)[^0-9]{0,12}(401|402|403|429)");

    private ModelErrorClassifier() { }

    public static Result classify(Throwable error) {
        if (error == null) return Result.none();
        int status = 0;
        long retryAfter = 0;
        StringBuilder text = new StringBuilder();
        Throwable current = error;
        for (int depth = 0; current != null && depth < 10; depth++, current = current.getCause()) {
            if (current.getMessage() != null) text.append(' ').append(current.getMessage());
            if (status == 0) {
                Integer parsed = statusCode(current);
                if (parsed != null && parsed > 0) status = parsed;
            }
            if (status == 0) {
                Integer fromMessage = statusFromMessage(current.getMessage());
                if (fromMessage != null) status = fromMessage;
            }
            if (retryAfter <= 0) retryAfter = retryAfterSeconds(current);
            String body = body(current);
            if (body != null && !body.isBlank()) text.append(' ').append(body);
        }

        String all = text.toString().toLowerCase(Locale.ROOT);
        if (status == 401 || status == 403 || containsAny(all,
                "invalid_api_key", "invalid api key", "incorrect api key", "unauthorized",
                "authentication failed", "invalid authentication", "permission denied")) {
            return new Result(Category.AUTH_FAILED, status == 0 ? 401 : status, 0);
        }
        if (status == 402) return new Result(Category.QUOTA_EXHAUSTED, status, 0);

        boolean quotaMarker = containsAny(all,
                "insufficient_quota", "quota", "余额不足", "欠费", "arrearage", "billing",
                "account balance", "resource_exhausted", "exceeded your current quota");
        boolean rateMarker = status == 429 || containsAny(all,
                "too many requests", "rate limit", "ratelimit", "throttl", "requests per minute",
                "tokens per minute", " rpm", " tpm", "请求过于频繁", "限流", "overloaded");

        if (quotaMarker && (status == 429 || status == 402 || rateMarker || status == 0)) {
            return new Result(Category.QUOTA_EXHAUSTED, status == 0 ? 429 : status, 0);
        }
        if (rateMarker || status == 429) {
            return new Result(Category.RATE_LIMITED, status == 0 ? 429 : status, Math.max(0L, retryAfter));
        }
        return Result.none();
    }

    private static Integer statusCode(Throwable error) {
        for (String methodName : List.of("getStatusCode", "getRawStatusCode", "getStatus", "statusCode")) {
            try {
                Method method = error.getClass().getMethod(methodName);
                if (method.getParameterCount() != 0) continue;
                Integer parsed = parseStatus(method.invoke(error));
                if (parsed != null) return parsed;
            } catch (Exception ignored) { }
        }
        return null;
    }

    private static Integer parseStatus(Object value) {
        if (value == null) return null;
        if (value instanceof Number number) return number.intValue();
        if (value instanceof CharSequence text) {
            Matcher matcher = Pattern.compile("\\b(\\d{3})\\b").matcher(text);
            if (matcher.find()) return Integer.parseInt(matcher.group(1));
            return null;
        }
        try {
            Method valueMethod = value.getClass().getMethod("value");
            if (valueMethod.getParameterCount() == 0) return parseStatus(valueMethod.invoke(value));
        } catch (Exception ignored) { }
        return null;
    }

    private static Integer statusFromMessage(String message) {
        if (message == null || message.isBlank()) return null;
        Matcher matcher = LOGGED_STATUS.matcher(message);
        if (matcher.find()) return Integer.parseInt(matcher.group(1));
        if (message.contains("429")) return 429;
        if (message.contains("402")) return 402;
        if (message.contains("401")) return 401;
        if (message.contains("403")) return 403;
        return null;
    }

    private static String body(Throwable error) {
        for (String methodName : List.of("getResponseBodyAsString", "getBodyAsString")) {
            try {
                Method method = error.getClass().getMethod(methodName);
                if (method.getParameterCount() != 0) continue;
                Object value = method.invoke(error);
                if (value instanceof CharSequence text) return text.toString();
            } catch (Exception ignored) { }
        }
        return null;
    }

    private static long retryAfterSeconds(Throwable error) {
        for (String methodName : List.of("getResponseHeaders", "getHeaders")) {
            try {
                Method method = error.getClass().getMethod(methodName);
                if (method.getParameterCount() != 0) continue;
                Object headers = method.invoke(error);
                String value = headerValue(headers, "Retry-After");
                if (value != null) {
                    long parsed = parseRetryAfter(value);
                    if (parsed > 0) return parsed;
                }
            } catch (Exception ignored) { }
        }
        return 0;
    }

    private static String headerValue(Object headers, String name) {
        if (headers == null) return null;
        if (headers instanceof Map<?, ?> map) {
            Object value = map.get(name);
            if (value == null) value = map.get(name.toLowerCase(Locale.ROOT));
            if (value instanceof List<?> list && !list.isEmpty()) return String.valueOf(list.getFirst());
            return value == null ? null : String.valueOf(value);
        }
        try {
            Method method = headers.getClass().getMethod("getFirst", String.class);
            Object value = method.invoke(headers, name);
            return value == null ? null : String.valueOf(value);
        } catch (Exception ignored) { }
        return null;
    }

    private static long parseRetryAfter(String raw) {
        String value = raw == null ? "" : raw.trim();
        if (value.isEmpty()) return 0;
        try { return Math.max(0L, Long.parseLong(value)); }
        catch (NumberFormatException ignored) { }
        try {
            ZonedDateTime when = ZonedDateTime.parse(value, DateTimeFormatter.RFC_1123_DATE_TIME);
            return Math.max(0L, (when.toInstant().toEpochMilli() - System.currentTimeMillis() + 999) / 1000);
        } catch (Exception ignored) { return 0; }
    }

    private static boolean containsAny(String text, String... markers) {
        if (text == null || text.isBlank()) return false;
        for (String marker : markers) {
            if (text.contains(marker)) return true;
        }
        return false;
    }
}

package io.github.heartfire.policytong.prompt;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 统一提示词注册表：所有系统提示词、动态提示词、规则、工具提示词均从 classpath 的 /prompts/ 目录加载，
 * 不在 Java 代码中拼接长提示词。版本号取内容 SHA-256 前 12 位，便于在运行指标与评测报告中追踪。
 */
public final class PromptRegistry {
    private static final Pattern VARIABLE = Pattern.compile("\\{\\{\\s*([A-Za-z0-9_.-]+)\\s*\\}\\}");
    private static final Map<String, Prompt> CACHE = new ConcurrentHashMap<>();

    private PromptRegistry() { }

    public record Prompt(String id, String body, String version) {
        public String render(Map<String, ?> variables) {
            Matcher matcher = VARIABLE.matcher(body);
            StringBuilder result = new StringBuilder();
            while (matcher.find()) {
                String key = matcher.group(1);
                if (variables == null || !variables.containsKey(key)) {
                    throw new IllegalStateException("提示词 " + id + " 缺少变量：" + key);
                }
                Object value = variables.get(key);
                matcher.appendReplacement(result, Matcher.quoteReplacement(value == null ? "" : value.toString()));
            }
            matcher.appendTail(result);
            return result.toString();
        }
    }

    public static Prompt get(String id) {
        if (id == null || id.isBlank()) throw new IllegalArgumentException("提示词 ID 不能为空");
        String normalized = id.strip().replace('\\', '/');
        if (normalized.startsWith("/") || normalized.contains("..")) {
            throw new IllegalArgumentException("提示词 ID 不合法：" + id);
        }
        return CACHE.computeIfAbsent(normalized, PromptRegistry::load);
    }

    public static String text(String id) {
        return get(id).body();
    }

    /** 固定的应用 Skill 资源，由业务路由选择加载。 */
    public static String skill(String id, String file) {
        String key = "/skills/" + id + "/" + file;
        return CACHE.computeIfAbsent(key, path -> loadResource(path, path)).body();
    }

    public static String render(String id, Map<String, ?> variables) {
        return get(id).render(variables);
    }

    private static Prompt load(String id) {
        return loadResource(id, "/prompts/" + id + ".md");
    }

    private static Prompt loadResource(String id, String path) {
        try (InputStream input = PromptRegistry.class.getResourceAsStream(path)) {
            if (input == null) throw new IllegalStateException("未找到提示词：" + id);
            String body = new String(input.readAllBytes(), StandardCharsets.UTF_8);
            return new Prompt(id, body, version(body));
        } catch (IOException e) {
            throw new IllegalStateException("无法读取提示词：" + id, e);
        }
    }

    private static String version(String body) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(body.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest).substring(0, 12);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 不可用", e);
        }
    }
}

package io.github.heartfire.policytong.policy.chat;

import com.alibaba.cloud.ai.dashscope.chat.DashScopeChatOptions;
import io.github.heartfire.policytong.config.ChatModelRegistry;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * 会话渐进压缩：完整保留最近的窗口轮次，把因轮次上限或 token 预算被移出的更早轮次滚动压成短摘要，
 * 让长对话的上下文 token 保持有界且不丢关键条件。摘要按"会话 + 被压缩内容指纹"缓存，同一历史只压一次；
 * 摘要模型超时/失败时降级为无摘要，不影响原窗口。
 */
@Component
public final class ConversationContextCompressor implements AutoCloseable {
    public record Compressed(List<Message> history, String summary, int recentRounds, int olderRounds, String status) { }

    private static final String SUMMARY_SYSTEM = """
            你是政策问答多轮对话的上下文压缩器。把较早的对话压缩成不超过 200 字的中文摘要，保留：
            用户所在地与办理事项、已确认的资格条件/材料/时间等关键信息、已经给出的关键结论、仍待确认的问题。
            不得编造或新增事实，不输出引用编号，不保留寒暄。只输出摘要正文。
            """;
    private static final long CACHE_TTL_MS = TimeUnit.MINUTES.toMillis(30);
    private static final int CACHE_CAPACITY = 500;

    private record CacheEntry(String summary, long expiresAt) { }

    private final ChatModelRegistry models;
    private final String modelId;
    private final long timeoutMs;
    private final int maxInputChars;
    private final boolean enabled;
    private final LinkedHashMap<String, CacheEntry> cache = new LinkedHashMap<>(64, 0.75f, true);
    private final ThreadPoolExecutor workers = new ThreadPoolExecutor(4, 4, 30, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(8), Thread.ofPlatform().daemon().name("history-compress-", 1).factory());

    @Autowired
    public ConversationContextCompressor(ChatModelRegistry models,
                                         @Value("${policy.context.compress.model:qwen3.7-flash}") String modelId,
                                         @Value("${policy.context.compress.timeout-ms:4000}") long timeoutMs,
                                         @Value("${policy.context.compress.max-input-chars:4000}") int maxInputChars,
                                         @Value("${policy.context.compress.enabled:true}") boolean enabled) {
        this.models = models;
        this.modelId = modelId == null || modelId.isBlank() ? "qwen3.7-flash" : modelId;
        this.timeoutMs = Math.max(500L, timeoutMs);
        this.maxInputChars = Math.max(500, maxInputChars);
        this.enabled = enabled && models != null;
        this.workers.allowCoreThreadTimeOut(true);
    }

    /** 无模型环境（单测/local 构造）：只返回原窗口，不做摘要。 */
    public static ConversationContextCompressor disabled() {
        return new ConversationContextCompressor(null, "", 1, 1, false);
    }

    public Compressed compress(String conversationId, String question, List<Message> history) {
        QuickAnswerHistory.Window split = QuickAnswerHistory.split(question, history);
        int recentRounds = split.recent().size() / 2;
        int olderRounds = split.older().size() / 2;
        if (!enabled || split.older().isEmpty()) {
            return new Compressed(split.recent(), "", recentRounds, olderRounds, "none");
        }
        String input = olderInput(split.older());
        String key = cacheKey(conversationId, input);
        CacheEntry cached = cacheGet(key);
        if (cached != null) {
            return new Compressed(combine(cached.summary(), split.recent()), cached.summary(), recentRounds,
                    olderRounds, "cached");
        }
        SummaryOutcome outcome = summarize(input);
        if (!outcome.summary().isBlank()) cachePut(key, outcome.summary());
        return new Compressed(combine(outcome.summary(), split.recent()), outcome.summary(), recentRounds,
                olderRounds, outcome.status());
    }

    private static List<Message> combine(String summary, List<Message> recent) {
        if (summary == null || summary.isBlank()) return recent;
        List<Message> combined = new ArrayList<>();
        combined.add(new UserMessage("[较早对话摘要，仅供理解上下文，不构成政策依据]\n" + summary));
        combined.addAll(recent);
        return List.copyOf(combined);
    }

    private String olderInput(List<Message> older) {
        StringBuilder text = new StringBuilder();
        for (Message message : older) {
            String role = message instanceof AssistantMessage ? "助手：" : "用户：";
            text.append(role).append(message.getText() == null ? "" : message.getText().strip()).append("\n");
        }
        if (text.length() <= maxInputChars) return text.toString();
        // 超长时保留较新的部分（与当前问题更相关）
        return text.substring(text.length() - maxInputChars);
    }

    private SummaryOutcome summarize(String input) {
        var task = new FutureTask<>(() -> summarizeCall(input));
        try {
            workers.execute(task);
            String summary = task.get(timeoutMs, TimeUnit.MILLISECONDS);
            return new SummaryOutcome(sanitize(summary), "created");
        } catch (TimeoutException error) {
            task.cancel(true);
            workers.remove(task);
            return new SummaryOutcome("", "timeout");
        } catch (InterruptedException error) {
            task.cancel(true);
            Thread.currentThread().interrupt();
            return new SummaryOutcome("", "interrupted");
        } catch (RejectedExecutionException error) {
            return new SummaryOutcome("", "unavailable");
        } catch (Exception error) {
            return new SummaryOutcome("", "error");
        }
    }

    private String summarizeCall(String input) {
        var resolved = models.resolve(modelId);
        var options = resolved.options();
        if (options instanceof DashScopeChatOptions dashscope) {
            if ("qwen3.7-flash".equals(resolved.id())) dashscope.setMultiModel(true);
            dashscope.setEnableThinking(false);
            dashscope.setTemperature(0.0);
            dashscope.setMaxTokens(300);
        }
        var response = resolved.chatModel().call(new Prompt(List.of(
                new SystemMessage(SUMMARY_SYSTEM), new UserMessage(input)), options));
        if (response == null || response.getResult() == null || response.getResult().getOutput() == null) return "";
        return response.getResult().getOutput().getText();
    }

    private static String sanitize(String summary) {
        if (summary == null) return "";
        String text = summary.replaceAll("\\s+", " ").strip();
        return text.length() <= 500 ? text : text.substring(0, 500) + "…";
    }

    private static String cacheKey(String conversationId, String input) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(
                    ((conversationId == null ? "" : conversationId) + "\n" + input).getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (Exception e) {
            return (conversationId == null ? "" : conversationId) + "#" + input.hashCode();
        }
    }

    private synchronized CacheEntry cacheGet(String key) {
        CacheEntry entry = cache.get(key);
        if (entry == null) return null;
        if (entry.expiresAt() <= System.currentTimeMillis()) {
            cache.remove(key);
            return null;
        }
        return entry;
    }

    private synchronized void cachePut(String key, String summary) {
        cache.put(key, new CacheEntry(summary, System.currentTimeMillis() + CACHE_TTL_MS));
        while (cache.size() > CACHE_CAPACITY) {
            var iterator = cache.entrySet().iterator();
            if (iterator.hasNext()) {
                iterator.next();
                iterator.remove();
            } else {
                break;
            }
        }
    }

    /** 仅测试用：清空摘要缓存。 */
    synchronized void clearCache() {
        cache.clear();
    }

    private record SummaryOutcome(String summary, String status) { }

    @Override
    public void close() {
        workers.shutdownNow();
    }
}

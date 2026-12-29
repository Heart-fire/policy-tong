package io.github.heartfire.policytong.policy.chat;

import com.alibaba.cloud.ai.dashscope.chat.DashScopeChatOptions;
import io.github.heartfire.policytong.config.ChatModelRegistry;
import io.github.heartfire.policytong.policy.context.ContextBudget;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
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
import java.util.regex.Pattern;

/**
 * 会话滚动压缩：完整保留最近窗口轮次，把因轮次上限或 token 预算移出的更早轮次滚动整理成持久记忆，
 * 让长对话的上下文 token 保持有界且不丢关键条件。参考 WeKnora compaction 的 checkpoint 思路：
 * <ul>
 *   <li>会话级 checkpoint 记录“已覆盖消息哈希列表 + 记忆 + 是否降级”，下一轮只把新移出的轮次并入已有记忆，
 *       不再重复整理全部旧历史；相同历史直接复用 checkpoint；</li>
 *   <li>记忆输入按上下文窗口比例做 token 预算，超出时保留较新的对话并显式注明省略条数，不静默截断；</li>
 *   <li>记忆整理模型超时/失败时降级为有界的原文回顾（保留已有记忆），不静默丢弃更早轮次；</li>
 *   <li>记忆以 &lt;conversation_memory&gt; 包装注入，配合 rules/history-memory 禁止向用户暴露内部机制。</li>
 * </ul>
 */
@Component
public final class ConversationContextCompressor implements AutoCloseable {
    private static final Logger log = LoggerFactory.getLogger(ConversationContextCompressor.class);
    /**
     * status: none / created / updated / cached / *_fallback（降级原文回顾） / *_partial（输入预算未覆盖全部历史）
     */
    public record Compressed(List<Message> history, String summary, int recentRounds, int olderRounds,
                             String status, boolean degraded, int coveredRounds, int newRounds) { }

    private static final String SUMMARY_SYSTEM = """
            你是政策问答多轮对话的记忆整理器。把较早的对话整理成中文结构化记忆，供后续回答自然使用。
            使用以下结构（没有内容的小节写“无”）：
            ## 用户原始问题
            - 按时间顺序列出用户原话，尽量逐字保留（包括最早的问题和简短问候），不要只概括为“寒暄”。
            ## 已确认信息
            - 用户所在地/办理地区、身份与条件、时间、材料、金额、结论中的关键事实。
            ## 已给出结论
            - 助手已经确认的结论、建议或给出的办理渠道。
            ## 待确认与下一步
            - 仍未确认、需要继续追问或核实的点。
            若提供了已有记忆，请在已有记忆基础上合并新增对话：保留已有用户原始问题列表并追加新问题，
            保留仍然有效的事实，更新结论与待确认项，合并重复信息，不要丢弃早期问题，也不要重复堆砌。
            尽量控制在 800 字以内；不得编造或新增事实，不输出引用编号；
            不要出现“摘要”“压缩”“上下文”“无法保留原话”等字样。只输出记忆正文。
            """;
    /** 与 WeKnora 的 <summary> 包装类似：作为自己亲历的对话记忆注入，不向用户暴露内部整理机制。 */
    private static final String MEMORY_PREFIX = "<conversation_memory>\n";
    private static final String MEMORY_SUFFIX = "\n</conversation_memory>";
    private static final Pattern SUMMARY_LABEL = Pattern.compile("^(?:摘要|记忆|对话摘要|较早对话摘要)[:：]\\s*");
    private static final int SUMMARY_MAX_CHARS = 1200;
    private static final int SUMMARY_MAX_TOKENS = 1000;
    private static final long CACHE_TTL_MS = TimeUnit.MINUTES.toMillis(30);
    private static final int CACHE_CAPACITY = 500;
    private static final Pattern CITATIONS = Pattern.compile("[\\[［]E\\d+[\\]］]");

    private record Checkpoint(String summary, List<String> coveredHashes, boolean degraded,
                              long expiresAt) { }
    private record Transcript(String text, int omittedMessages) { }
    private record SummaryOutcome(String summary, String status) { }

    private final ChatModelRegistry models;
    private final String modelId;
    private final long timeoutMs;
    private final boolean enabled;
    private final int contextWindowTokens;
    private final int fallbackMaxChars;
    private final LinkedHashMap<String, Checkpoint> checkpoints = new LinkedHashMap<>(64, 0.75f, true);
    private final ThreadPoolExecutor workers = new ThreadPoolExecutor(4, 4, 30, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(8), Thread.ofPlatform().daemon().name("history-compress-", 1).factory());

    @Autowired
    public ConversationContextCompressor(ChatModelRegistry models,
                                         @Value("${policy.context.compress.model:qwen3.7-flash}") String modelId,
                                         @Value("${policy.context.compress.timeout-ms:4000}") long timeoutMs,
                                         @Value("${policy.context.compress.enabled:true}") boolean enabled,
                                         @Value("${policy.context.window-tokens:200000}") int contextWindowTokens,
                                         @Value("${policy.context.compress.fallback-max-chars:1200}") int fallbackMaxChars) {
        this.models = models;
        this.modelId = modelId == null || modelId.isBlank() ? "qwen3.7-flash" : modelId;
        this.timeoutMs = Math.max(500L, timeoutMs);
        this.enabled = enabled && models != null;
        this.contextWindowTokens = contextWindowTokens <= 0
                ? ContextBudget.DEFAULT_CONTEXT_WINDOW_TOKENS : contextWindowTokens;
        this.fallbackMaxChars = Math.max(300, fallbackMaxChars);
        this.workers.allowCoreThreadTimeOut(true);
    }

    /** 兼容旧调用（测试/手工构造）：使用默认归档预算。 */
    public ConversationContextCompressor(ChatModelRegistry models, String modelId, long timeoutMs,
                                         int contextWindowTokens, boolean enabled) {
        this(models, modelId, timeoutMs, enabled, contextWindowTokens, 1200);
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
            return new Compressed(split.recent(), "", recentRounds, olderRounds, "none", false, 0, 0);
        }
        String key = conversationId == null ? "" : conversationId;
        Checkpoint checkpoint = checkpointGet(key);
        List<Message> older = split.older();
        List<String> currentHashes = older.stream().map(ConversationContextCompressor::messageHash).toList();
        List<Message> newly = older;
        String previousSummary = "";
        boolean update = false;
        if (checkpoint != null) {
            // 历史只追加，记忆窗口满时可能从最旧端滑出：按“已覆盖列表的某个后缀 == 当前更早轮次前缀”找重叠，
            // 这样长对话窗口滑动后仍只把新移出的轮次并入已有摘要，不会整段重压。
            int overlap = overlap(checkpoint.coveredHashes(), currentHashes);
            if (overlap > 0 && overlap == currentHashes.size()) {
                return new Compressed(combine(checkpoint.summary(), split.recent()), checkpoint.summary(),
                        recentRounds, olderRounds, "cached", checkpoint.degraded(), olderRounds, 0);
            }
            if (overlap > 0) {
                previousSummary = checkpoint.summary();
                newly = older.subList(overlap, older.size());
                update = true;
            }
        }
        Transcript transcript = buildTranscript(newly, previousSummary);
        SummaryOutcome outcome = summarize(transcript.text(), previousSummary, update);
        String summary = outcome.summary();
        boolean degraded = false;
        String status = outcome.status();
        if (summary == null || summary.isBlank()) {
            summary = rawArchive(previousSummary, newly);
            degraded = true;
            status = outcome.status() + "_fallback";
        } else {
            summary = sanitize(summary);
            if (summary.isBlank()) {
                summary = rawArchive(previousSummary, newly);
                degraded = true;
                status = "empty_fallback";
            }
        }
        if (transcript.omittedMessages() > 0) {
            status = status + "_partial";
        }
        // 有旧消息因单次摘要输入预算未纳入时，不把摘要登记为“已覆盖全部历史”，下一轮重新压缩。
        if (transcript.omittedMessages() == 0) {
            cachePut(key, new Checkpoint(summary, currentHashes, degraded,
                    System.currentTimeMillis() + CACHE_TTL_MS));
        }
        int newlyRounds = newly.size() / 2;
        log.info("history.compress status={} recentRounds={} olderRounds={} newRounds={} coveredRounds={} degraded={} summaryChars={}",
                status, recentRounds, olderRounds, newlyRounds, olderRounds, degraded, summary.length());
        return new Compressed(combine(summary, split.recent()), summary, recentRounds, olderRounds,
                status, degraded, olderRounds, newlyRounds);
    }

    private static List<Message> combine(String summary, List<Message> recent) {
        if (summary == null || summary.isBlank()) return recent;
        List<Message> combined = new ArrayList<>();
        combined.add(new UserMessage(MEMORY_PREFIX + summary.strip() + MEMORY_SUFFIX));
        combined.addAll(recent);
        return List.copyOf(combined);
    }

    /** 给记忆整理模型的输入：按上下文窗口 20% 做 token 预算，放不下的较旧消息显式注明省略数量。 */
    private Transcript buildTranscript(List<Message> messages, String previousSummary) {
        int budget = ContextBudget.toolResultBudget(contextWindowTokens);
        List<String> lines = new ArrayList<>();
        List<Integer> costs = new ArrayList<>();
        for (Message message : messages) {
            String role = message instanceof AssistantMessage ? "助手：" : "用户：";
            String body = message.getText() == null ? "" : message.getText();
            if (message instanceof AssistantMessage) body = CITATIONS.matcher(body).replaceAll("");
            String line = role + body.strip() + "\n";
            if (line.isBlank()) continue;
            lines.add(line);
            costs.add(ContextBudget.estimate(line));
        }
        if (lines.isEmpty()) return new Transcript("", 0);
        int used = 0;
        int firstKept = lines.size();
        for (int i = lines.size() - 1; i >= 0; i--) {
            int cost = costs.get(i);
            if (used + cost > budget) {
                if (firstKept == lines.size()) {
                    // 单条最新消息本身超出预算：保留头尾，避免摘要输入为空。
                    lines.set(i, fitTextToTokens(lines.get(i), budget));
                    firstKept = i;
                }
                break;
            }
            used += cost;
            firstKept = i;
        }
        int omitted = firstKept;
        StringBuilder out = new StringBuilder();
        if (omitted > 0) {
            out.append("[更早的 ").append(omitted)
                    .append(" 条对话因单次摘要输入预算未纳入本次摘要，原文仍保存在会话历史中]\n");
        }
        for (int i = firstKept; i < lines.size(); i++) out.append(lines.get(i));
        return new Transcript(out.toString(), omitted);
    }

    private static String fitTextToTokens(String text, int maxTokens) {
        if (text == null || text.isEmpty() || ContextBudget.estimate(text) <= maxTokens) return text;
        int[] codePoints = text.codePoints().toArray();
        int low = 1;
        int high = codePoints.length;
        String best = "…";
        while (low <= high) {
            int keep = low + (high - low) / 2;
            int head = keep / 2;
            int tail = keep - head;
            String candidate = new String(codePoints, 0, head) + "…" + new String(codePoints, codePoints.length - tail, tail);
            if (ContextBudget.estimate(candidate) <= maxTokens) {
                best = candidate;
                low = keep + 1;
            } else {
                high = keep - 1;
            }
        }
        return best;
    }

    private SummaryOutcome summarize(String transcript, String previousSummary, boolean update) {
        String input = buildSummarizerInput(transcript, previousSummary, update);
        var task = new FutureTask<>(() -> summarizeCall(input));
        try {
            workers.execute(task);
            String summary = task.get(timeoutMs, TimeUnit.MILLISECONDS);
            String clean = sanitize(summary);
            if (clean.isBlank()) return new SummaryOutcome("", "empty");
            return new SummaryOutcome(clean, update ? "updated" : "created");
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

    private static String buildSummarizerInput(String transcript, String previousSummary, boolean update) {
        if (update && previousSummary != null && !previousSummary.isBlank()) {
            return "已有记忆（请在已有记忆基础上合并新增对话，保留已确认事实，不要丢弃）：\n"
                    + "<previous-summary>\n" + previousSummary + "\n</previous-summary>\n\n"
                    + "新增移出近期窗口的对话：\n" + transcript;
        }
        return "请整理以下较早对话：\n" + transcript;
    }

    /** 记忆整理模型失败/超时时的降级：保留已有记忆，并用有界原文回顾承接新移出的轮次。 */
    private String rawArchive(String previousSummary, List<Message> newly) {
        StringBuilder header = new StringBuilder();
        if (previousSummary != null && !previousSummary.isBlank()) {
            header.append("此前对话记忆：\n").append(previousSummary).append("\n\n");
        }
        header.append("[更早的对话原文回顾（按时间顺序，可能不完整）]\n");
        int remaining = Math.max(0, fallbackMaxChars - header.length());
        List<String> lines = new ArrayList<>();
        for (Message message : newly) {
            String role = message instanceof AssistantMessage ? "助手" : "用户";
            String body = message.getText() == null ? "" : message.getText();
            if (message instanceof AssistantMessage) body = CITATIONS.matcher(body).replaceAll("");
            if (body.isBlank()) continue;
            lines.add("- " + role + "：" + body.strip() + "\n");
        }
        int keepFrom = lines.size();
        int used = 0;
        for (int i = lines.size() - 1; i >= 0; i--) {
            String line = lines.get(i);
            if (used + line.length() > remaining) {
                if (keepFrom == lines.size() && remaining > 0) {
                    lines.set(i, line.length() <= remaining ? line : line.substring(0, remaining) + "…\n");
                    keepFrom = i;
                }
                break;
            }
            used += line.length();
            keepFrom = i;
        }
        StringBuilder out = new StringBuilder(header);
        if (keepFrom > 0) {
            out.append("[更早的 ").append(keepFrom).append(" 条消息因归档预算未展开]\n");
        }
        for (int i = keepFrom; i < lines.size(); i++) out.append(lines.get(i));
        return out.toString().strip();
    }

    private String summarizeCall(String input) {
        var resolved = models.resolve(modelId);
        var options = resolved.options();
        if (options instanceof DashScopeChatOptions dashscope) {
            if ("qwen3.7-flash".equals(resolved.id())) dashscope.setMultiModel(true);
            dashscope.setEnableThinking(false);
            dashscope.setTemperature(0.0);
            dashscope.setMaxTokens(SUMMARY_MAX_TOKENS);
        }
        var response = resolved.chatModel().call(new Prompt(List.of(
                new SystemMessage(SUMMARY_SYSTEM), new UserMessage(input)), options));
        if (response == null || response.getResult() == null || response.getResult().getOutput() == null) return "";
        return response.getResult().getOutput().getText();
    }

    private static String sanitize(String summary) {
        if (summary == null) return "";
        String text = summary.replace("\r\n", "\n").replace('\r', '\n')
                .replaceAll("[\\t\\x0B\\f ]+", " ")
                .replaceAll("\n{3,}", "\n\n")
                .strip();
        text = SUMMARY_LABEL.matcher(text).replaceFirst("").strip();
        return text.length() <= SUMMARY_MAX_CHARS ? text : text.substring(0, SUMMARY_MAX_CHARS) + "…";
    }

    private static String messageHash(Message message) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            digest.update((message instanceof AssistantMessage ? "A:" : "U:").getBytes(StandardCharsets.UTF_8));
            digest.update((message.getText() == null ? "" : message.getText()).getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest.digest());
        } catch (Exception e) {
            return message.getClass().getSimpleName() + "#"
                    + java.util.Objects.hashCode(message.getText());
        }
    }

    /** checkpoint 覆盖列表的后缀与当前更早轮次前缀的最长重叠（覆盖消息数）。 */
    private static int overlap(List<String> covered, List<String> current) {
        if (covered == null || covered.isEmpty() || current == null || current.isEmpty()) return 0;
        for (int start = 0; start < covered.size(); start++) {
            int length = covered.size() - start;
            if (length > current.size()) continue;
            boolean match = true;
            for (int i = 0; i < length; i++) {
                if (!covered.get(start + i).equals(current.get(i))) {
                    match = false;
                    break;
                }
            }
            if (match) return length;
        }
        return 0;
    }

    private synchronized Checkpoint checkpointGet(String key) {
        Checkpoint entry = checkpoints.get(key);
        if (entry == null) return null;
        long now = System.currentTimeMillis();
        if (entry.expiresAt() <= now) {
            checkpoints.remove(key);
            return null;
        }
        checkpoints.put(key, new Checkpoint(entry.summary(), entry.coveredHashes(),
                entry.degraded(), now + CACHE_TTL_MS));
        return entry;
    }

    private synchronized void cachePut(String key, Checkpoint checkpoint) {
        checkpoints.put(key, checkpoint);
        while (checkpoints.size() > CACHE_CAPACITY) {
            var iterator = checkpoints.entrySet().iterator();
            if (iterator.hasNext()) {
                iterator.next();
                iterator.remove();
            } else {
                break;
            }
        }
    }

    @Override
    public void close() {
        workers.shutdownNow();
    }
}

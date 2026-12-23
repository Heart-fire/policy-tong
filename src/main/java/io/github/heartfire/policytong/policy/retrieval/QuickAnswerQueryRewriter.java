package io.github.heartfire.policytong.policy.retrieval;

import com.alibaba.cloud.ai.dashscope.api.DashScopeResponseFormat;
import com.alibaba.cloud.ai.dashscope.chat.DashScopeChatOptions;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import io.github.heartfire.policytong.config.ChatModelRegistry;
import io.github.heartfire.policytong.policy.chat.QuickAnswerHistory;
import io.github.heartfire.policytong.policy.document.CorpusFiles;
import io.github.heartfire.policytong.prompt.PromptRegistry;
import jakarta.annotation.PreDestroy;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Pattern;

/** 只消解快答问题的上下文，检索范围与基准日仍由服务端决定。 */
@Component
public final class QuickAnswerQueryRewriter {
    public static final String PROMPT_ID = "system/quick-answer-rewrite";
    private static final Pattern DEPENDENT = Pattern.compile(
            "^(?:那(?:么|个|项|份|条|里|边|[要有还可需怎如申办])|那.{0,12}呢[？?。！!]*$|"
                    + "这(?:个|项|份|条|些|里|边)|它|(?:刚才|前面|上面|上一轮|上次)|"
                    + "第[零一二三四五六七八九十百\\d]+[个项条点]|(?:材料|条件|流程|补贴|金额|入口|时间|期限)呢[？?。！!]*$|"
                    + "我(?:今年)?[0-9]{1,3}岁[。！!]*$|换成.{1,20}呢[？?。！!]*$)");
    /** 校验模型判定的寒暄：纯寒暄消息简短且不含政策或办事词，避免混合消息被误判。 */
    private static final Pattern SMALL_TALK_POLICY_HINT = Pattern.compile(
            "政策|补贴|社保|医保|公积金|申请|办理|材料|条件|流程|企业|开办|落户|户口|创业|贷款|"
                    + "养老|失业|工伤|生育|人才|住房|公租|租房|就业|备案|登记|许可|证明|缴费|领取|标准|金额|资格");
    private static final int SMALL_TALK_MAX_LENGTH = 16;
    private final ChatModelRegistry models;
    private final String modelId;
    private final long timeoutMs;
    private final java.util.function.Supplier<java.util.Set<String>> knownRegions;
    private final ThreadPoolExecutor workers = new ThreadPoolExecutor(8, 8, 30, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(8), Thread.ofPlatform().daemon().name("quick-answer-rewrite-", 1).factory());

    public QuickAnswerQueryRewriter(ChatModelRegistry models,
                                    @Value("${policy.quick-answer.rewrite-model:qwen3.7-flash}") String modelId,
                                    @Value("${policy.quick-answer.rewrite-timeout-ms:2000}") long timeoutMs) {
        this(models, modelId, timeoutMs, null);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public QuickAnswerQueryRewriter(ChatModelRegistry models,
                                    @Value("${policy.quick-answer.rewrite-model:qwen3.7-flash}") String modelId,
                                    @Value("${policy.quick-answer.rewrite-timeout-ms:2000}") long timeoutMs,
                                    PolicyRegionCatalog regionCatalog) {
        this.models = models;
        this.modelId = modelId;
        if (timeoutMs < 1) throw new IllegalArgumentException("快答改写超时必须大于零");
        this.timeoutMs = timeoutMs;
        this.knownRegions = regionCatalog == null ? java.util.Set::of : regionCatalog::regions;
        workers.allowCoreThreadTimeOut(true);
    }

    public record Result(String query, boolean needsClarification, long elapsedMs, String status, String modelId,
                         boolean smallTalk) {
        public Result(String query, boolean needsClarification, long elapsedMs, String status, String modelId) {
            this(query, needsClarification, elapsedMs, status, modelId, false);
        }
    }

    public Result rewrite(String question, List<Message> history) {
        long started = System.nanoTime();
        var task = new FutureTask<>(() -> call(question, history, started));
        try {
            workers.execute(task);
            return task.get(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (TimeoutException error) {
            task.cancel(true);
            workers.remove(task);
            return fallback(question, started, "timeout");
        } catch (InterruptedException error) {
            task.cancel(true);
            workers.remove(task);
            Thread.currentThread().interrupt();
            throw new CancellationException("快答改写已取消");
        } catch (ExecutionException | RejectedExecutionException error) {
            return fallback(question, started, "unavailable");
        }
    }

    private Result call(String question, List<Message> history, long started) throws java.io.IOException {
        var resolved = models.resolve(modelId);
        var options = resolved.options();
        if (options instanceof DashScopeChatOptions dashscope) {
            // qwen3.7-flash 的 DashScope 原生接口走多模态端点，仍只发送文本。
            if ("qwen3.7-flash".equals(resolved.id())) dashscope.setMultiModel(true);
            dashscope.setEnableThinking(false);
            dashscope.setTemperature(0.0);
            dashscope.setMaxTokens(512);
            dashscope.setResponseFormat(new DashScopeResponseFormat(DashScopeResponseFormat.Type.JSON_OBJECT));
        }
        var turns = history.stream().map(message -> Map.of(
                "role", message.getMessageType().getValue(), "text", message.getText())).toList();
        String input = CorpusFiles.JSON.writeValueAsString(Map.of(
                "history", turns, "question", QuickAnswerHistory.questionForRewrite(question)));
        var response = resolved.chatModel().call(new Prompt(List.of(
                new SystemMessage(PromptRegistry.text(PROMPT_ID)), new UserMessage(input)), options));
        if (response == null || response.getResult() == null) return fallback(question, started, "invalid_output");
        JsonNode output;
        try {
            output = CorpusFiles.JSON.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    .readTree(response.getResult().getOutput().getText());
        } catch (com.fasterxml.jackson.core.JsonProcessingException error) {
            return fallback(question, started, "invalid_output");
        }
        if (output == null || !output.isObject()) return fallback(question, started, "invalid_output");
        if ("SMALL_TALK".equalsIgnoreCase(output.path("intent").asText())) {
            if (output.path("needsClarification").isBoolean()
                    && !output.path("needsClarification").booleanValue()
                    && output.path("standaloneQuestion").isTextual()
                    && acceptableSmallTalk(question)) {
                return new Result(question.strip(), false, (System.nanoTime() - started) / 1_000_000, "small_talk", modelId, true);
            }
            return fallback(question, started, "invalid_output");
        }
        if (!output.path("needsClarification").isBoolean()
                || !output.path("standaloneQuestion").isTextual()) return fallback(question, started, "invalid_output");
        if (output.path("needsClarification").booleanValue()) return result("", true, started, "clarification");
        String query = output.path("standaloneQuestion").textValue().strip();
        if (query.isBlank() || query.length() > Math.max(question.length(), 1500)
                || !PolicyRegionScope.preservesExplicitRegion(question, query, knownRegions.get())) {
            return fallback(question, started, "invalid_output");
        }
        if (dependsOnHistory(query)) return fallback(question, started, "invalid_output");
        return result(query, false, started, "ok");
    }

    static boolean dependsOnHistory(String question) {
        return DEPENDENT.matcher(question.strip()).find();
    }

    static boolean acceptableSmallTalk(String question) {
        StringBuilder compact = new StringBuilder();
        question.codePoints().filter(Character::isLetterOrDigit).forEach(compact::appendCodePoint);
        return compact.length() <= SMALL_TALK_MAX_LENGTH && !SMALL_TALK_POLICY_HINT.matcher(question).find();
    }

    private Result fallback(String question, long started, String status) {
        return result(question, dependsOnHistory(question), started, status);
    }

    private Result result(String query, boolean needsClarification, long started, String status) {
        return new Result(query, needsClarification, (System.nanoTime() - started) / 1_000_000, status, modelId);
    }

    @PreDestroy
    void close() { workers.shutdownNow(); }
}

package io.github.heartfire.policytong.policy.chat;

import com.alibaba.cloud.ai.dashscope.chat.DashScopeChatOptions;
import io.github.heartfire.policytong.config.ChatModelRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import reactor.core.publisher.Flux;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ConversationContextCompressorTest {
    private static final String MODEL = "qwen3.7-flash";

    private static ChatModelRegistry registry(ChatModel model) {
        var registry = mock(ChatModelRegistry.class);
        when(registry.resolve(MODEL)).thenReturn(new ChatModelRegistry.Resolved(MODEL, model, new DashScopeChatOptions()));
        return registry;
    }

    private static ChatModel summaryModel(String reply, AtomicInteger calls, long sleepMs) {
        return new ChatModel() {
            @Override public ChatResponse call(Prompt request) {
                calls.incrementAndGet();
                if (sleepMs > 0) {
                    try { Thread.sleep(sleepMs); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                }
                return new ChatResponse(List.of(new Generation(new AssistantMessage(reply))));
            }
            @Override public Flux<ChatResponse> stream(Prompt request) { return Flux.empty(); }
        };
    }

    private static List<Message> rounds(int count) {
        var messages = new ArrayList<Message>();
        for (int i = 0; i < count; i++) {
            messages.add(new UserMessage("问题" + i + "：我在北京申请灵活就业社保补贴"));
            messages.add(new AssistantMessage("回答" + i + "：需要先办理灵活就业登记"));
        }
        return messages;
    }

    @Test void splitSeparatesRecentWindowFromOlderTurns() {
        var split = QuickAnswerHistory.split("还需要什么材料？", rounds(8));
        assertEquals(10, split.recent().size(), "近期窗口仍为 5 个完整轮次");
        assertEquals("问题3：我在北京申请灵活就业社保补贴", split.recent().getFirst().getText());
        assertEquals(6, split.older().size(), "被轮次上限移出的 3 轮进入待压缩区");
        assertEquals("问题0：我在北京申请灵活就业社保补贴", split.older().getFirst().getText());
        assertEquals("回答2：需要先办理灵活就业登记", split.older().getLast().getText());
        assertTrue(QuickAnswerHistory.split("另外问一下公租房", rounds(8)).older().isEmpty(), "新话题不压缩旧话题");
    }

    @Test void compressSummarizesOlderTurnsAndCachesByHistoryFingerprint() {
        var calls = new AtomicInteger();
        var compressor = new ConversationContextCompressor(registry(summaryModel("摘要：用户在北京咨询灵活就业社保补贴，已告知先办登记。", calls, 0)),
                MODEL, 2000, 4000, true);
        try {
            var first = compressor.compress("conv-1", "还需要什么材料？", rounds(8));
            assertEquals("created", first.status());
            assertEquals(5, first.recentRounds());
            assertEquals(3, first.olderRounds());
            assertTrue(first.summary().contains("灵活就业"));
            assertEquals(11, first.history().size(), "摘要 1 条 + 近期窗口 10 条");
            assertTrue(first.history().getFirst() instanceof UserMessage);
            assertTrue(first.history().getFirst().getText().contains("较早对话摘要"));
            assertEquals(1, calls.get());

            var second = compressor.compress("conv-1", "还需要什么材料？", rounds(8));
            assertEquals("cached", second.status());
            assertEquals(1, calls.get(), "相同历史指纹命中缓存，不重复调用摘要模型");
        } finally {
            compressor.close();
        }
    }

    @Test void tokenBudgetOverflowAlsoTriggersCompression() {
        var calls = new AtomicInteger();
        var compressor = new ConversationContextCompressor(registry(summaryModel("摘要：之前问题较长回答已压缩", calls, 0)),
                MODEL, 2000, 4000, true);
        var messages = new ArrayList<Message>();
        messages.add(new UserMessage("很长的旧问题"));
        messages.add(new AssistantMessage("旧回答".repeat(2000))); // 超过 2048 token 预算
        messages.add(new UserMessage("新问题：补贴标准是多少"));
        messages.add(new AssistantMessage("回答：按缴费基数核算。"));
        try {
            var compressed = compressor.compress("conv-2", "那我符合条件吗？", messages);
            assertEquals(1, compressed.recentRounds());
            assertEquals(1, compressed.olderRounds());
            assertEquals("created", compressed.status());
            assertEquals(1, calls.get());
            assertTrue(compressed.history().size() > 2);
        } finally {
            compressor.close();
        }
    }

    @Test void summaryTimeoutOrFailureFallsBackToWindowWithoutSummary() {
        var calls = new AtomicInteger();
        var slow = new ConversationContextCompressor(registry(summaryModel("慢摘要", calls, 1500)), MODEL, 500, 4000, true);
        try {
            long started = System.currentTimeMillis();
            var compressed = slow.compress("conv-3", "继续", rounds(8));
            long elapsed = System.currentTimeMillis() - started;
            assertEquals("timeout", compressed.status());
            assertEquals("", compressed.summary());
            assertEquals(10, compressed.history().size(), "摘要超时降级为原近期窗口，不阻塞主流程");
            assertTrue(elapsed < 1400, "等待时间受摘要超时约束：" + elapsed);
        } finally {
            slow.close();
        }
        var disabled = ConversationContextCompressor.disabled();
        var fallback = disabled.compress("conv-4", "继续", rounds(8));
        assertEquals("none", fallback.status());
        assertEquals(10, fallback.history().size());
    }
}

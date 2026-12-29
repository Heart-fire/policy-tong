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

    /** 记录每次摘要请求的输入文本，便于验证滚动更新与省略提示。 */
    private static final class CapturingSummaryModel implements ChatModel {
        final List<String> inputs = new ArrayList<>();
        final List<String> replies;
        final AtomicInteger calls = new AtomicInteger();
        CapturingSummaryModel(String... replies) { this.replies = List.of(replies); }
        @Override public ChatResponse call(Prompt request) {
            int index = calls.getAndIncrement();
            String input = request.getInstructions().stream()
                    .map(Message::getText).filter(java.util.Objects::nonNull)
                    .reduce("", (left, right) -> left + "\n" + right);
            inputs.add(input);
            String reply = replies.get(Math.min(index, replies.size() - 1));
            return new ChatResponse(List.of(new Generation(new AssistantMessage(reply))));
        }
        @Override public Flux<ChatResponse> stream(Prompt request) { return Flux.empty(); }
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
            assertFalse(first.degraded());
            assertEquals(5, first.recentRounds());
            assertEquals(3, first.olderRounds());
            assertEquals(3, first.coveredRounds());
            assertEquals(3, first.newRounds());
            assertTrue(first.summary().contains("灵活就业"));
            assertEquals(11, first.history().size(), "摘要 1 条 + 近期窗口 10 条");
            assertTrue(first.history().getFirst() instanceof UserMessage);
            String memory = first.history().getFirst().getText();
            assertTrue(memory.startsWith("<conversation_memory>"));
            assertTrue(memory.endsWith("</conversation_memory>"));
            assertFalse(memory.contains("较早对话摘要"), "注入的记忆消息不得暴露内部摘要标签");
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
                MODEL, 2000, 200000, true);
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

    @Test void summaryTimeoutFallsBackToBoundedRawArchiveInsteadOfDroppingOlderTurns() {
        var calls = new AtomicInteger();
        var slow = new ConversationContextCompressor(registry(summaryModel("慢摘要", calls, 1500)), MODEL, 500, 4000, true);
        try {
            long started = System.currentTimeMillis();
            var compressed = slow.compress("conv-3", "继续", rounds(8));
            long elapsed = System.currentTimeMillis() - started;
            assertEquals("timeout_fallback", compressed.status());
            assertTrue(compressed.degraded());
            assertFalse(compressed.summary().isBlank(), "失败时不能静默丢弃更早轮次");
            assertTrue(compressed.summary().contains("更早的对话原文回顾"));
            assertTrue(compressed.summary().contains("问题0"), "最近移出的旧轮次应保留在归档中");
            assertEquals(11, compressed.history().size(), "摘要/归档 1 条 + 近期窗口 10 条");
            assertTrue(elapsed < 1400, "等待时间受摘要超时约束：" + elapsed);
            var cached = slow.compress("conv-3", "继续", rounds(8));
            assertEquals("cached", cached.status());
            assertTrue(cached.degraded());
            assertEquals(1, calls.get(), "降级归档也作为 checkpoint 复用，不反复调用超时模型");
        } finally {
            slow.close();
        }
        var disabled = ConversationContextCompressor.disabled();
        var fallback = disabled.compress("conv-4", "继续", rounds(8));
        assertEquals("none", fallback.status());
        assertEquals(10, fallback.history().size());
    }

    @Test void rollingUpdateMergesOnlyNewlyEvictedRoundsIntoPreviousSummary() {
        var model = new CapturingSummaryModel("初始摘要：用户在北京申请灵活就业社保补贴", "更新摘要：又补充了材料问题");
        var compressor = new ConversationContextCompressor(registry(model), MODEL, 2000, 200000, true);
        try {
            var first = compressor.compress("conv-rolling", "还需要什么材料？", rounds(8));
            assertEquals("created", first.status());
            assertEquals(3, first.coveredRounds());
            assertTrue(model.inputs.getFirst().contains("问题0"));

            var second = compressor.compress("conv-rolling", "还需要什么材料？", rounds(9));
            assertEquals("updated", second.status());
            assertEquals(4, second.coveredRounds());
            assertEquals(1, second.newRounds(), "第 9 轮只新增 1 个移出窗口的旧轮次");
            assertEquals("更新摘要：又补充了材料问题", second.summary());
            String updateInput = model.inputs.get(1);
            assertTrue(updateInput.contains("<previous-summary>"));
            assertTrue(updateInput.contains("初始摘要"));
            assertTrue(updateInput.contains("问题3"), "新增移出窗口的轮次应进入更新输入");
            assertFalse(updateInput.contains("问题0"), "已覆盖的旧轮次不重复送入摘要模型");
            assertEquals(2, model.calls.get());

            var third = compressor.compress("conv-rolling", "还需要什么材料？", rounds(9));
            assertEquals("cached", third.status());
            assertEquals(2, model.calls.get(), "历史未继续增长时直接复用 checkpoint");
        } finally {
            compressor.close();
        }
    }

    @Test void rollingCheckpointSurvivesSlidingHistoryWindow() {
        var model = new CapturingSummaryModel("初始摘要", "滑动窗口更新摘要");
        var compressor = new ConversationContextCompressor(registry(model), MODEL, 2000, 200000, true);
        try {
            var first = compressor.compress("conv-slide", "继续", rounds(8));
            assertEquals("created", first.status());
            // 模拟 80 条记忆窗口满后最旧一轮滑出：历史只剩 rounds1..8（8 轮），更早轮次为 rounds1..3
            var slid = rounds(9);
            slid.remove(0);
            slid.remove(0);
            var second = compressor.compress("conv-slide", "继续", slid);
            assertEquals("updated", second.status(), "滑动后应复用已有摘要而不是重新全量压缩");
            assertEquals(1, second.newRounds(), "重叠的 3 条旧消息不再重复摘要，只并入新滑出的 1 轮");
            assertTrue(model.inputs.get(1).contains("滑动窗口") || model.inputs.get(1).contains("初始摘要"));
            assertTrue(model.inputs.get(1).contains("问题3"));
            assertFalse(model.inputs.get(1).contains("问题1"), "已覆盖的旧消息不重复送入摘要模型");
        } finally {
            compressor.close();
        }
    }

    @Test void structuredMemoryKeepsOriginalQuestionsAndLongerBudget() {
        String structured = "## 用户原始问题\n- 你好\n- 今天天气不错\n## 已确认信息\n- 无\n## 已给出结论\n- 无\n## 待确认与下一步\n- 无\n"
                + "补充说明：".repeat(120);
        var model = new CapturingSummaryModel(structured);
        var compressor = new ConversationContextCompressor(registry(model), MODEL, 2000, 200000, true);
        try {
            var compressed = compressor.compress("conv-structured", "继续", rounds(8));
            assertTrue(model.inputs.getFirst().contains("用户原始问题"), "记忆整理提示词应要求保留用户原始问题");
            assertTrue(model.inputs.getFirst().contains("逐字保留"));
            assertEquals(structured.strip(), compressed.summary());
            assertTrue(compressed.summary().length() > 500, "记忆不应再被旧的 500 字上限截断");
        } finally {
            compressor.close();
        }
    }

    @Test void oversizedOlderTranscriptIsExplicitlyNotedAndNotCachedAsFullyCovered() {
        var model = new CapturingSummaryModel("摘要：旧对话很长");
        var compressor = new ConversationContextCompressor(registry(model), MODEL, 2000, 10_000, true);
        var messages = new ArrayList<Message>();
        messages.add(new UserMessage("旧问题0"));
        messages.add(new AssistantMessage("超长旧回答".repeat(8_000)));
        for (int i = 1; i < 8; i++) {
            messages.add(new UserMessage("问题" + i + "：我在北京申请灵活就业社保补贴"));
            messages.add(new AssistantMessage("回答" + i + "：需要先办理灵活就业登记"));
        }
        try {
            var compressed = compressor.compress("conv-big", "还需要什么材料？", messages);
            assertTrue(compressed.status().endsWith("_partial"), "超预算省略应体现在状态：" + compressed.status());
            assertTrue(model.inputs.getFirst().contains("未纳入本次摘要"));
            assertEquals(1, model.calls.get());
            compressor.compress("conv-big", "还需要什么材料？", messages);
            assertEquals(2, model.calls.get(), "未覆盖全部旧历史时不登记 checkpoint，避免静默丢信息");
        } finally {
            compressor.close();
        }
    }
}

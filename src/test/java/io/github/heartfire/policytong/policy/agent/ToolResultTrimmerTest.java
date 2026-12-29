package io.github.heartfire.policytong.policy.agent;

import io.github.heartfire.policytong.policy.context.ContextBudget;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class ToolResultTrimmerTest {
    private static ToolResponseMessage toolMessage(String callId, String toolName, String data) {
        return ToolResponseMessage.builder()
                .responses(List.of(new ToolResponseMessage.ToolResponse(callId, toolName, data)))
                .build();
    }

    @Test void keepsMessagesUntouchedWhenWithinBudget() {
        List<Message> messages = List.of(
                toolMessage("c1", "search_knowledge", "短结果"));
        assertSame(messages, ToolResultTrimmer.trimToBudget(messages, 1_000));
    }

    @Test void keepsNewestResultFullAndCompactsOlderResultWithExplicitMarker() {
        String oldData = "旧结果" + "甲".repeat(20_000);
        String newData = "简短的新结果";
        ToolResponseMessage oldMessage = toolMessage("c1", "search_knowledge", oldData);
        ToolResponseMessage newMessage = toolMessage("c2", "search_knowledge", newData);
        List<Message> messages = List.of(oldMessage, newMessage);

        List<Message> trimmed = ToolResultTrimmer.trimToBudget(messages, 1_000);
        assertEquals(2, trimmed.size());
        String trimmedOld = ((ToolResponseMessage) trimmed.get(0)).getResponses().getFirst().responseData();
        String trimmedNew = ((ToolResponseMessage) trimmed.get(1)).getResponses().getFirst().responseData();

        assertEquals(newData, trimmedNew, "最新工具结果应优先完整保留");
        assertTrue(trimmedOld.contains("工具结果已压缩"));
        assertTrue(trimmedOld.contains("工具结果预览已省略"));
        assertTrue(trimmedOld.contains("甲"), "剩余预算应保留头尾预览");
        assertTrue(trimmedOld.length() < oldData.length());

        // 副本裁剪不得修改原始 ToolResponseMessage（SSE/证据池/持久化继续使用完整内容）
        assertEquals(oldData, oldMessage.getResponses().getFirst().responseData());
        assertEquals("c1", ((ToolResponseMessage) trimmed.get(0)).getResponses().getFirst().id());
        assertEquals("search_knowledge",
                ((ToolResponseMessage) trimmed.get(0)).getResponses().getFirst().name());
    }

    @Test void structuredMcpDirectoryResultIsNotHeadTailPreviewed() {
        String catalog = "{\"tools\":[" + "\"maps_weather\",".repeat(5_000) + "\"end\"]}";
        List<Message> messages = List.of(toolMessage("c1", "mcp_load_tools", catalog));
        List<Message> trimmed = ToolResultTrimmer.trimToBudget(messages, 1_000);
        String data = ((ToolResponseMessage) trimmed.getFirst()).getResponses().getFirst().responseData();
        assertTrue(data.contains("工具结果已压缩"));
        assertFalse(data.contains("工具结果预览已省略"), "结构化协议数据不能做头尾截断");
        assertEquals(catalog, ((ToolResponseMessage) messages.getFirst()).getResponses().getFirst().responseData());
    }

    @Test void budgetFollowsContextWindowFractionAndBounds() {
        assertEquals(32_768, ContextBudget.toolResultBudget(0));
        assertEquals(32_768, ContextBudget.toolResultBudget(200_000));
        assertEquals(8_192, ContextBudget.toolResultBudget(10_000));
        assertEquals(16_000, ContextBudget.toolResultBudget(80_000));
        assertEquals(ContextBudget.toolResultBudget(200_000), ContextBudget.evidenceBudget(200_000));
    }
}

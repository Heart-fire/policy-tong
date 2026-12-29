package io.github.heartfire.policytong.policy.agent;

import io.github.heartfire.policytong.policy.context.ContextBudget;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;

import java.util.ArrayList;
import java.util.List;

/**
 * 工具结果上下文预算裁剪：参考 WeKnora observe.go 的 trimToolResultsToBudget。
 * 只生成“下一次模型调用”的消息副本：不修改 ToolResult、证据池、SSE 步骤与持久化数据；
 * assistant 的 tool_calls 消息保持不变，保证调用/响应一一配对。
 * 超出预算时先把每条工具结果替换为带原始长度的显式压缩标记，再从新到旧分配剩余预算：
 * 放得下就保留完整结果，放不下就保留头 1/4 + 尾 3/4 的最大可容纳预览。
 */
public final class ToolResultTrimmer {
    private static final String STRUCTURED_PROTOCOL_TOOL = "mcp_load_tools";
    private static final int PER_MESSAGE_OVERHEAD = 3;
    private static final int PER_RESPONSE_OVERHEAD = 4;

    private ToolResultTrimmer() { }

    private record Unit(int messageIndex, int responseIndex, String id, String name, String data,
                        int fullDataTokens, int markerDataTokens, String marker) { }

    public static List<Message> trimToBudget(List<Message> messages, int budgetTokens) {
        if (messages == null || messages.isEmpty() || budgetTokens <= 0) return messages;
        List<Unit> units = new ArrayList<>();
        int total = 0;
        int toolMessageCount = 0;
        for (int i = 0; i < messages.size(); i++) {
            if (!(messages.get(i) instanceof ToolResponseMessage message)) continue;
            toolMessageCount++;
            List<ToolResponseMessage.ToolResponse> responses = message.getResponses();
            if (responses == null) continue;
            for (int j = 0; j < responses.size(); j++) {
                ToolResponseMessage.ToolResponse response = responses.get(j);
                String data = response.responseData() == null ? "" : response.responseData();
                String name = response.name() == null ? "" : response.name();
                String id = response.id() == null ? "" : response.id();
                String marker = compactMarker(name, data);
                int fullDataTokens = ContextBudget.estimate(data);
                int markerDataTokens = ContextBudget.estimate(marker);
                total += PER_RESPONSE_OVERHEAD + ContextBudget.estimate(name) + ContextBudget.estimate(id)
                        + fullDataTokens;
                units.add(new Unit(i, j, id, name, data, fullDataTokens, markerDataTokens, marker));
            }
        }
        total += toolMessageCount * PER_MESSAGE_OVERHEAD;
        if (units.isEmpty() || total <= budgetTokens) return messages;

        int baseTotal = toolMessageCount * PER_MESSAGE_OVERHEAD;
        for (Unit unit : units) {
            baseTotal += PER_RESPONSE_OVERHEAD + ContextBudget.estimate(unit.name()) + ContextBudget.estimate(unit.id())
                    + unit.markerDataTokens();
        }
        int remaining = Math.max(0, budgetTokens - baseTotal);
        String[] replacements = new String[units.size()];
        // 初始全部使用显式压缩标记，剩余预算从最新结果向更旧结果分配。
        for (int k = 0; k < units.size(); k++) replacements[k] = units.get(k).marker();
        for (int k = units.size() - 1; k >= 0; k--) {
            Unit unit = units.get(k);
            int extra = unit.fullDataTokens() - unit.markerDataTokens();
            if (extra <= remaining) {
                replacements[k] = unit.data();
                remaining -= extra;
                continue;
            }
            if (remaining > 0 && !STRUCTURED_PROTOCOL_TOOL.equals(unit.name())) {
                replacements[k] = previewToFit(unit, unit.markerDataTokens() + remaining);
            }
            remaining = 0;
            break;
        }

        // 按消息重建副本；未修改的消息保持原引用。
        List<Message> result = new ArrayList<>(messages.size());
        int unitCursor = 0;
        for (int i = 0; i < messages.size(); i++) {
            if (!(messages.get(i) instanceof ToolResponseMessage message)) {
                result.add(messages.get(i));
                continue;
            }
            List<ToolResponseMessage.ToolResponse> responses = message.getResponses();
            if (responses == null || responses.isEmpty()) {
                result.add(message);
                continue;
            }
            List<ToolResponseMessage.ToolResponse> rebuilt = new ArrayList<>(responses.size());
            for (int j = 0; j < responses.size(); j++) {
                Unit unit = units.get(unitCursor);
                rebuilt.add(new ToolResponseMessage.ToolResponse(unit.id(), unit.name(), replacements[unitCursor]));
                unitCursor++;
            }
            result.add(ToolResponseMessage.builder().responses(rebuilt).build());
        }
        return result;
    }

    private static String compactMarker(String toolName, String data) {
        return "[工具结果已压缩（" + (toolName.isBlank() ? "未知工具" : toolName) + "）：原始内容 "
                + data.length() + " 字，超出本轮工具上下文预算，已替换为占位标记。"
                + "如需更多细节，请缩小查询范围或减少返回条数后重新调用该工具。]";
    }

    /** 与 WeKnora 一致：在标记后可容纳的 token 内，二分求最大“头 1/4 + 尾 3/4”预览。 */
    private static String previewToFit(Unit unit, int maxDataTokens) {
        if (unit.data().isEmpty()) return unit.marker();
        int[] codePoints = unit.data().codePoints().toArray();
        int low = 1;
        int high = codePoints.length;
        String best = unit.marker();
        while (low <= high) {
            int keep = low + (high - low) / 2;
            int head = keep / 4;
            int tail = keep - head;
            String candidate = unit.marker() + "\n\n" + new String(codePoints, 0, head)
                    + "\n...[工具结果预览已省略]...\n"
                    + new String(codePoints, codePoints.length - tail, tail);
            if (ContextBudget.estimate(candidate) <= maxDataTokens) {
                best = candidate;
                low = keep + 1;
            } else {
                high = keep - 1;
            }
        }
        return best;
    }
}

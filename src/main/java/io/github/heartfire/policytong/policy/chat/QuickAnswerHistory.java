package io.github.heartfire.policytong.policy.chat;

import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.tokenizer.JTokkitTokenCountEstimator;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/** 快答只回放最近的完整轮次，并限制历史输入的估算 token。 */
public final class QuickAnswerHistory {
    public static final int MAX_ROUNDS = 5;
    /** 从数据库加载的历史轮次上限：近期窗口之外的交由滚动压缩摘要，避免加载层提前静默截断。 */
    public static final int HISTORY_LOAD_ROUNDS = 40;
    /** 进程内记忆窗口：40 轮（问+答共 80 条），与 HISTORY_LOAD_ROUNDS 对齐。 */
    public static final int HISTORY_LOAD_MESSAGES = HISTORY_LOAD_ROUNDS * 2;
    private static final int TOKEN_BUDGET = 2048;
    private static final JTokkitTokenCountEstimator TOKENS = new JTokkitTokenCountEstimator();
    private static final Pattern CITATIONS = Pattern.compile("[\\[［]E\\d+[\\]］]");
    private static final Pattern NEW_TOPIC = Pattern.compile(
            "^(?:(?:另外(?:我)?(?:想)?问|另问)(?:一下|个问题)?|换个(?:话题|问题)|另一个问题)[\\s，、：,:。]*");

    private QuickAnswerHistory() { }

    /** 完整近期窗口 + 因轮次/预算被移出的更早轮次（用于渐进摘要压缩）；新话题时两者都为空。 */
    public record Window(List<Message> recent, List<Message> older) {
        public Window {
            recent = recent == null ? List.of() : List.copyOf(recent);
            older = older == null ? List.of() : List.copyOf(older);
        }
    }

    public static List<Message> window(String currentQuestion, List<Message> history) {
        return split(currentQuestion, history).recent();
    }

    public static Window split(String currentQuestion, List<Message> history) {
        if (history == null || history.isEmpty() || startsNewTopic(currentQuestion)) {
            return new Window(List.of(), List.of());
        }
        var recent = new ArrayList<Message>();
        var olderReversed = new ArrayList<Message[]>();
        int remaining = TOKEN_BUDGET;
        boolean overflow = false;
        for (int i = history.size() - 1; i > 0; i--) {
            if (!(history.get(i) instanceof AssistantMessage answer)
                    || !(history.get(i - 1) instanceof UserMessage question)) continue;
            i--;
            String questionText = question.getText();
            String answerText = CITATIONS.matcher(answer.getText()).replaceAll("").strip();
            if (questionText.isBlank() || answerText.isBlank()) continue;
            if (startsNewTopic(questionText) && (overflow || recent.size() >= MAX_ROUNDS * 2)) {
                // 已越过窗口且遇到新话题边界：更早内容属于上一个话题，不纳入摘要
                break;
            }
            int cost = TOKENS.estimate(questionText) + TOKENS.estimate(answerText) + 12;
            if (!overflow && recent.size() < MAX_ROUNDS * 2 && cost <= remaining) {
                remaining -= cost;
                recent.add(new AssistantMessage(answerText));
                recent.add(new UserMessage(questionText));
                if (startsNewTopic(questionText)) break;
            } else {
                overflow = true;
                olderReversed.add(new Message[]{new UserMessage(question.getText()), new AssistantMessage(answer.getText())});
            }
        }
        var older = new ArrayList<Message>();
        for (int i = olderReversed.size() - 1; i >= 0; i--) {
            older.add(olderReversed.get(i)[0]);
            older.add(olderReversed.get(i)[1]);
        }
        return new Window(recent.reversed(), older);
    }

    private static boolean startsNewTopic(String question) {
        return NEW_TOPIC.matcher(question.stripLeading()).find();
    }

    public static String questionForRewrite(String question) {
        String topic = NEW_TOPIC.matcher(question.stripLeading()).replaceFirst("");
        return topic.isBlank() ? question : topic;
    }
}

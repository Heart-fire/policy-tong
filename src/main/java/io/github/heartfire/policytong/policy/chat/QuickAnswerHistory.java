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
    private static final int TOKEN_BUDGET = 2048;
    private static final JTokkitTokenCountEstimator TOKENS = new JTokkitTokenCountEstimator();
    private static final Pattern CITATIONS = Pattern.compile("[\\[［]E\\d+[\\]］]");
    private static final Pattern NEW_TOPIC = Pattern.compile(
            "^(?:(?:另外(?:我)?(?:想)?问|另问)(?:一下|个问题)?|换个(?:话题|问题)|另一个问题)[\\s，、：,:。]*");

    private QuickAnswerHistory() { }

    public static List<Message> window(String currentQuestion, List<Message> history) {
        if (startsNewTopic(currentQuestion)) return List.of();
        var recent = new ArrayList<Message>();
        int remaining = TOKEN_BUDGET;
        for (int i = history.size() - 1; i > 0 && recent.size() < MAX_ROUNDS * 2; i--) {
            if (!(history.get(i) instanceof AssistantMessage answer)
                    || !(history.get(i - 1) instanceof UserMessage question)) continue;
            i--;
            String questionText = question.getText();
            String answerText = CITATIONS.matcher(answer.getText()).replaceAll("").strip();
            if (questionText.isBlank() || answerText.isBlank()) continue;
            int cost = TOKENS.estimate(questionText) + TOKENS.estimate(answerText) + 12;
            if (cost > remaining) break;
            remaining -= cost;
            recent.add(new AssistantMessage(answerText));
            recent.add(new UserMessage(questionText));
            if (startsNewTopic(questionText)) break;
        }
        return List.copyOf(recent.reversed());
    }

    private static boolean startsNewTopic(String question) {
        return NEW_TOPIC.matcher(question.stripLeading()).find();
    }

    public static String questionForRewrite(String question) {
        String topic = NEW_TOPIC.matcher(question.stripLeading()).replaceFirst("");
        return topic.isBlank() ? question : topic;
    }
}

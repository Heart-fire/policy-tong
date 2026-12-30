package io.github.heartfire.policytong.policy.chat;

import io.github.heartfire.policytong.policy.kb.KbScope;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.memory.MessageWindowChatMemory;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;

import java.util.List;
import java.util.UUID;

/**
 * 登录账号的单次请求记忆视图：从数据库加载最近 40 轮（80 条）历史后，在当前请求内使用窗口记忆；
 * 近期 5 轮之外的更早轮次由 ConversationContextCompressor 滚动摘要，避免加载层提前截断旧上下文；
 * 正式落库由 PolicyController 在流式回答结束后统一写入，避免重复持久化。
 */
public final class AccountChatMemory implements ChatMemory {
    private final MessageWindowChatMemory delegate;
    private final String key;

    private AccountChatMemory(String key, List<PolicyChatRepository.ChatMessageRow> history) {
        this.key = key;
        this.delegate = MessageWindowChatMemory.builder()
                .maxMessages(QuickAnswerHistory.HISTORY_LOAD_MESSAGES).build();
        List<Message> messages = history.stream().map(row -> "USER".equals(row.role())
                ? (Message) new UserMessage(row.content())
                : new AssistantMessage(row.content())).toList();
        if (!messages.isEmpty()) delegate.add(key, messages);
    }

    public static AccountChatMemory load(PolicyChatRepository repository, UUID userId, String conversationId) {
        return new AccountChatMemory(conversationId,
                repository.recentMessages(userId, conversationId, QuickAnswerHistory.HISTORY_LOAD_MESSAGES));
    }

    public static AccountChatMemory loadQuickAnswer(PolicyChatRepository repository, UUID userId,
                                                    String conversationId, KbScope scope) {
        return new AccountChatMemory(conversationId,
                repository.recentQuickAnswerMessages(userId, conversationId, scope.kbIds()));
    }

    @Override public void add(String conversationId, List<Message> messages) {
        delegate.add(key, messages);
    }

    @Override public List<Message> get(String conversationId) {
        return delegate.get(key);
    }

    @Override public void clear(String conversationId) {
        delegate.clear(key);
    }
}

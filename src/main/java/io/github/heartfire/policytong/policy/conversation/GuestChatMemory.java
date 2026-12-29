package io.github.heartfire.policytong.policy.conversation;

import io.github.heartfire.policytong.policy.chat.QuickAnswerHistory;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.memory.MessageWindowChatMemory;
import org.springframework.ai.chat.messages.Message;

import java.time.Clock;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;

/** 游客记忆仅存进程内，空闲到期后不可读取。 */
public final class GuestChatMemory implements ChatMemory {
    private record Entry(ChatMemory memory, long expiresAt) { }
    private final LinkedHashMap<String, Entry> entries = new LinkedHashMap<>(16, 0.75f, true);
    private final Clock clock;
    private final long ttlMillis;
    private final int capacity;

    public GuestChatMemory() { this(Clock.systemUTC(), Duration.ofMinutes(30), 1000); }

    public GuestChatMemory(Clock clock, Duration ttl, int capacity) {
        if (ttl.isNegative() || ttl.isZero() || capacity < 1) throw new IllegalArgumentException("游客记忆配置无效");
        this.clock = clock; this.ttlMillis = ttl.toMillis(); this.capacity = capacity;
    }

    @Override public synchronized void add(String conversationId, List<Message> messages) {
        evictExpired();
        Entry previous = entries.get(conversationId);
        ChatMemory memory = previous == null
                ? MessageWindowChatMemory.builder().maxMessages(QuickAnswerHistory.HISTORY_LOAD_MESSAGES).build()
                : previous.memory();
        memory.add(conversationId, messages);
        entries.put(conversationId, new Entry(memory, clock.millis() + ttlMillis));
        while (entries.size() > capacity) entries.remove(entries.keySet().iterator().next());
    }

    @Override public synchronized List<Message> get(String conversationId) {
        evictExpired();
        Entry entry = entries.get(conversationId);
        if (entry == null) return List.of();
        entries.put(conversationId, new Entry(entry.memory(), clock.millis() + ttlMillis));
        return List.copyOf(entry.memory().get(conversationId));
    }

    @Override public synchronized void clear(String conversationId) { entries.remove(conversationId); }

    private void evictExpired() {
        long now = clock.millis();
        entries.values().removeIf(entry -> entry.expiresAt() <= now);
    }
}

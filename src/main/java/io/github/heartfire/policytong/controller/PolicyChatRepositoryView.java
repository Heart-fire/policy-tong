package io.github.heartfire.policytong.controller;

import io.github.heartfire.policytong.policy.chat.PolicyChatRepository;

import java.util.List;

/** 对外返回的会话视图，隔离数据库记录结构与接口契约。 */
public final class PolicyChatRepositoryView {
    private PolicyChatRepositoryView() { }

    public record Summary(String id, String title, String mode, String createdAt, String updatedAt) {
        public static Summary of(PolicyChatRepository.ConversationSummary c) {
            return new Summary(c.id(), c.title(), c.mode(), c.createdAt(), c.updatedAt());
        }
    }

    public record Message(String id, String role, String mode, String content,
                          Object sources, int ordinal, String createdAt, List<java.util.Map<String, Object>> steps,
                          Integer elapsedMs, Boolean enableWebSearch) { }

    public record Detail(Summary conversation, List<Message> messages) {
        public static Detail of(PolicyChatRepository.ConversationDetail detail) {
            return new Detail(Summary.of(detail.conversation()), detail.messages().stream()
                    .map(m -> new Message(m.id(), m.role(), m.mode(), m.content(), m.sources(), m.ordinal(),
                            m.createdAt(), m.steps() == null ? List.of() : m.steps(), m.elapsedMs(), m.enableWebSearch()))
                    .toList());
        }
    }
}

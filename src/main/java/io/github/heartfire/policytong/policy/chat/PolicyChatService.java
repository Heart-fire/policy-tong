package io.github.heartfire.policytong.policy.chat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import io.github.heartfire.policytong.policy.auth.AuthFailure;
import io.github.heartfire.policytong.policy.document.CorpusFiles;
import io.github.heartfire.policytong.policy.kb.KbScope;
import org.springframework.ai.chat.memory.ChatMemory;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** 账号会话/收藏/反馈业务门面；所有操作以登录用户 ID 做所有权过滤。 */
public final class PolicyChatService {
    private final PolicyChatRepository repository;

    public PolicyChatService(PolicyChatRepository repository) { this.repository = repository; }

    public List<PolicyChatRepository.ConversationSummary> listConversations(UUID userId) {
        return repository.listConversations(userId);
    }

    public PolicyChatRepository.ConversationDetail getConversation(UUID userId, String conversationId) {
        return repository.findConversation(userId, conversationId)
                .orElseThrow(() -> new AuthFailure(404, "NOT_FOUND", "会话不存在"));
    }

    public ChatMemory memoryFor(UUID userId, String conversationId) {
        return AccountChatMemory.load(repository, userId, conversationId);
    }

    public ChatMemory quickAnswerMemoryFor(UUID userId, String conversationId, KbScope scope) {
        return AccountChatMemory.loadQuickAnswer(repository, userId, conversationId, scope);
    }

    public PolicyChatRepository.SavedTurn saveTurn(UUID userId, String conversationId, String mode,
                                                   String userContent, String assistantContent, Object sources) {
        return saveTurn(userId, conversationId, mode, userContent, assistantContent, sources, null);
    }

    public PolicyChatRepository.SavedTurn saveTurn(UUID userId, String conversationId, String mode,
                                                   String userContent, String assistantContent, Object sources,
                                                   KbScope quickAnswerScope) {
        return saveTurn(userId, conversationId, mode, userContent, assistantContent, sources, quickAnswerScope, null);
    }

    public PolicyChatRepository.SavedTurn saveTurn(UUID userId, String conversationId, String mode,
                                                   String userContent, String assistantContent, Object sources,
                                                   KbScope quickAnswerScope, Integer elapsedMs) {
        return saveTurn(userId, conversationId, mode, userContent, assistantContent, sources, quickAnswerScope, elapsedMs, null);
    }

    public PolicyChatRepository.SavedTurn saveTurn(UUID userId, String conversationId, String mode,
                                                   String userContent, String assistantContent, Object sources,
                                                   KbScope quickAnswerScope, Integer elapsedMs, Boolean enableWebSearch) {
        return repository.saveTurn(userId, conversationId, mode, userContent, assistantContent, sourcesNode(sources),
                quickAnswerScope == null ? null : quickAnswerScope.kbIds(), elapsedMs, enableWebSearch);
    }

    public PolicyChatRepository.ConversationSummary renameConversation(UUID userId, String conversationId, String title) {
        if (!repository.renameConversation(userId, conversationId, title))
            throw new AuthFailure(404, "NOT_FOUND", "会话不存在");
        return getConversation(userId, conversationId).conversation();
    }

    public void deleteConversation(UUID userId, String conversationId) {
        if (!repository.deleteConversation(userId, conversationId))
            throw new AuthFailure(404, "NOT_FOUND", "会话不存在");
    }

    public PolicyChatRepository.FavoriteDetail createFavorite(UUID userId, String conversationId, String title,
                                                               List<UUID> messageIds) {
        return repository.createFavorite(userId, conversationId, title, messageIds);
    }

    public List<PolicyChatRepository.FavoriteSummary> listFavorites(UUID userId) {
        return repository.listFavoriteSummaries(userId);
    }

    public PolicyChatRepository.FavoriteDetail getFavorite(UUID userId, UUID favoriteId) {
        return repository.findFavoriteDetail(userId, favoriteId)
                .orElseThrow(() -> new AuthFailure(404, "NOT_FOUND", "收藏不存在"));
    }

    public PolicyChatRepository.FavoriteSummary renameFavorite(UUID userId, UUID favoriteId, String title) {
        return repository.renameFavorite(userId, favoriteId, title).orElseThrow(
                () -> new AuthFailure(404, "NOT_FOUND", "收藏不存在"));
    }

    public int deleteFavorites(UUID userId, List<UUID> favoriteIds) {
        return repository.deleteFavorites(userId, favoriteIds);
    }

    public PolicyChatRepository.FeedbackView submitFeedback(UUID userId, UUID messageId, Integer rating, String comment) {
        if (messageId == null) throw new AuthFailure(400, "INVALID_REQUEST", "缺少回答消息编号");
        if (rating == null) throw new AuthFailure(400, "INVALID_REQUEST", "请选择有用或无用");
        return repository.upsertFeedback(userId, messageId, rating, comment);
    }

    public List<PolicyChatRepository.FeedbackView> listFeedback(UUID userId) {
        return repository.listFeedback(userId);
    }

    private static JsonNode sourcesNode(Object sources) {
        try {
            if (sources == null) return CorpusFiles.JSON.createArrayNode();
            JsonNode node = CorpusFiles.JSON.valueToTree(sources);
            return node instanceof ArrayNode ? node : CorpusFiles.JSON.createArrayNode();
        } catch (IllegalArgumentException e) {
            return CorpusFiles.JSON.createArrayNode();
        }
    }
}

package io.github.heartfire.policytong.policy.kb;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.UUID;

/** 一次检索允许访问的知识库范围；空范围直接拒绝，避免默认落到全库。 */
public record KbScope(List<UUID> kbIds) {
    public KbScope {
        if (kbIds == null || kbIds.isEmpty()) throw new IllegalArgumentException("知识库范围不能为空");
        LinkedHashSet<UUID> unique = new LinkedHashSet<>();
        for (UUID id : kbIds) {
            if (id == null) throw new IllegalArgumentException("知识库标识不能为空");
            unique.add(id);
        }
        kbIds = List.copyOf(unique);
    }

    public static KbScope defaultPolicy() { return new KbScope(List.of(KnowledgeBase.DEFAULT_ID)); }

    public static KbScope of(List<UUID> kbIds) { return new KbScope(kbIds); }
}

package io.github.heartfire.policytong.policy.kb;

import java.time.Instant;
import java.util.UUID;

/** 知识库领域对象：PUBLIC 可匿名只读，PRIVATE 仅成员可读。 */
public record KnowledgeBase(UUID id, String name, String description, Visibility visibility, Status status,
                            boolean defaultKb, UUID createdBy, Instant createdAt, Instant updatedAt, Instant deletedAt) {
    /** 迁移脚本 V006 固定写入的默认公开政策库。 */
    public static final UUID DEFAULT_ID = UUID.fromString("00000000-0000-0000-0000-000000000001");

    public enum Visibility { PUBLIC, PRIVATE }

    public enum Status { ACTIVE, DELETING }

    public enum Role {
        VIEWER(1), EDITOR(2), OWNER(3);

        private final int level;

        Role(int level) { this.level = level; }

        public boolean atLeast(Role required) { return level >= required.level; }

        public static Role parse(String value) {
            if (value == null) return null;
            try { return valueOf(value.trim().toUpperCase(java.util.Locale.ROOT)); }
            catch (IllegalArgumentException e) { return null; }
        }
    }

    public boolean active() { return status == Status.ACTIVE && deletedAt == null; }

    public boolean publicReadable() { return active() && visibility == Visibility.PUBLIC; }
}

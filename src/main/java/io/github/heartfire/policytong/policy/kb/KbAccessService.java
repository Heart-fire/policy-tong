package io.github.heartfire.policytong.policy.kb;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/** 知识库统一授权入口：解析调用者、知识库可见性与角色，并生成检索范围。 */
public class KbAccessService {
    public record Caller(UUID userId, boolean admin) {
        public static Caller guest() { return new Caller(null, false); }

        public static Caller user(UUID userId, boolean admin) { return new Caller(userId, admin); }

        public boolean loggedIn() { return userId != null; }
    }

    public record VisibleKnowledgeBase(KnowledgeBase knowledgeBase, KnowledgeBase.Role role) { }

    private static final int MAX_SCOPE_KB = 10;

    private final KnowledgeBaseRepository repository;

    public KbAccessService(KnowledgeBaseRepository repository) {
        this.repository = repository;
    }

    public List<VisibleKnowledgeBase> listVisible(Caller caller) throws SQLException {
        Map<UUID, KnowledgeBase.Role> roles = repository.memberRoles(caller == null ? null : caller.userId());
        List<VisibleKnowledgeBase> result = new ArrayList<>();
        for (KnowledgeBase kb : repository.listNotDeleted()) {
            if (!kb.active()) continue;
            KnowledgeBase.Role role = effectiveRole(caller, kb, roles.get(kb.id()));
            if (role != null) result.add(new VisibleKnowledgeBase(kb, role));
        }
        return List.copyOf(result);
    }

    public KnowledgeBase requireReadable(Caller caller, UUID kbId) throws SQLException {
        return requireRole(caller, kbId, KnowledgeBase.Role.VIEWER);
    }

    public VisibleKnowledgeBase visible(Caller caller, UUID kbId) throws SQLException {
        KnowledgeBase kb = requireReadable(caller, kbId);
        KnowledgeBase.Role memberRole = caller != null && caller.loggedIn()
                ? repository.memberRole(kbId, caller.userId()).orElse(null) : null;
        return new VisibleKnowledgeBase(kb, effectiveRole(caller, kb, memberRole));
    }

    /** 校验当前调用者对指定知识库至少具备 required 角色；不勒令公开库暴露给可写操作。 */
    public KnowledgeBase requireRole(Caller caller, UUID kbId, KnowledgeBase.Role required) throws SQLException {
        if (kbId == null) throw KbException.badRequest("INVALID_KB_ID", "知识库标识不能为空");
        KnowledgeBase kb = repository.findById(kbId)
                .filter(KnowledgeBase::active)
                .orElseThrow(() -> KbException.notFound("知识库不存在"));
        if (required != KnowledgeBase.Role.VIEWER && (caller == null || !caller.loggedIn())) {
            throw KbException.unauthorized("此操作需要登录");
        }
        KnowledgeBase.Role memberRole = caller != null && caller.loggedIn()
                ? repository.memberRole(kbId, caller.userId()).orElse(null) : null;
        KnowledgeBase.Role role = effectiveRole(caller, kb, memberRole);
        if (role == null) {
            if (caller == null || !caller.loggedIn()) throw KbException.unauthorized("此知识库需要登录后访问");
            throw KbException.forbidden("无权访问该知识库");
        }
        if (!role.atLeast(required)) throw KbException.forbidden("当前角色无权执行该操作");
        return kb;
    }

    public KbScope retrievalScope(Caller caller, List<UUID> requestedKbIds) throws SQLException {
        if (requestedKbIds == null || requestedKbIds.isEmpty()) {
            return new KbScope(List.of(requireReadable(caller, KnowledgeBase.DEFAULT_ID).id()));
        }
        LinkedHashSet<UUID> unique = new LinkedHashSet<>();
        for (UUID id : requestedKbIds) {
            if (id == null) throw KbException.badRequest("INVALID_KB_ID", "知识库标识不能为空");
            unique.add(id);
            if (unique.size() > MAX_SCOPE_KB) throw KbException.badRequest("TOO_MANY_KBS", "一次最多选择 10 个知识库");
        }
        for (UUID id : unique) requireReadable(caller, id);
        return new KbScope(List.copyOf(unique));
    }

    public KnowledgeBase create(Caller caller, String name, String description, KnowledgeBase.Visibility visibility) throws SQLException {
        if (caller == null || !caller.loggedIn()) throw KbException.unauthorized("创建知识库需要登录");
        String cleanName = cleanName(name);
        String cleanDescription = cleanDescription(description);
        KnowledgeBase.Visibility vis = visibility == null ? KnowledgeBase.Visibility.PRIVATE : visibility;
        return repository.create(UUID.randomUUID(), cleanName, cleanDescription, vis, caller.userId());
    }

    public KnowledgeBase update(Caller caller, UUID kbId, String name, String description,
                                KnowledgeBase.Visibility visibility) throws SQLException {
        KnowledgeBase kb = requireRole(caller, kbId, KnowledgeBase.Role.OWNER);
        String cleanName = name == null ? kb.name() : cleanName(name);
        String cleanDescription = description == null ? kb.description() : cleanDescription(description);
        KnowledgeBase.Visibility vis = visibility == null ? kb.visibility() : visibility;
        if (kb.defaultKb() && vis != KnowledgeBase.Visibility.PUBLIC) {
            throw KbException.conflict("DEFAULT_KB_PUBLIC", "默认政策库必须保持公开");
        }
        repository.update(kbId, cleanName, cleanDescription, vis);
        return repository.findById(kbId).orElseThrow(() -> KbException.notFound("知识库不存在"));
    }

    public void delete(Caller caller, UUID kbId) throws SQLException {
        if (kbId == null) throw KbException.badRequest("INVALID_KB_ID", "知识库标识不能为空");
        KnowledgeBase kb = repository.findById(kbId).orElseThrow(() -> KbException.notFound("知识库不存在"));
        if (kb.active()) {
            kb = requireRole(caller, kbId, KnowledgeBase.Role.OWNER);
            if (kb.defaultKb()) throw KbException.conflict("DEFAULT_KB_PROTECTED", "默认政策库不可删除");
        } else if (kb.status() == KnowledgeBase.Status.DELETING) {
            // 上次清理中断后允许所有者/管理员重试，不把清理失败锁成永久 404。
            KnowledgeBase.Role role = caller != null && caller.admin() ? KnowledgeBase.Role.OWNER
                    : caller != null && caller.loggedIn()
                    ? repository.memberRole(kbId, caller.userId()).orElse(null) : null;
            if (role != KnowledgeBase.Role.OWNER) throw KbException.forbidden("仅知识库所有者或管理员可继续清理");
            if (kb.defaultKb()) throw KbException.conflict("DEFAULT_KB_PROTECTED", "默认政策库不可删除");
        } else {
            throw KbException.notFound("知识库不存在");
        }
        repository.markDeleting(kbId);
        repository.purge(kbId);
    }

    public List<KnowledgeBaseRepository.Member> listMembers(Caller caller, UUID kbId) throws SQLException {
        requireReadable(caller, kbId);
        return repository.listMembers(kbId);
    }

    public void addMember(Caller caller, UUID kbId, UUID userId, KnowledgeBase.Role role) throws SQLException {
        KnowledgeBase kb = requireRole(caller, kbId, KnowledgeBase.Role.OWNER);
        if (kb.defaultKb()) throw KbException.conflict("DEFAULT_KB_PROTECTED", "默认政策库不支持成员管理");
        if (userId == null) throw KbException.badRequest("INVALID_USER", "成员账号不能为空");
        if (role == null) throw KbException.badRequest("INVALID_ROLE", "成员角色不能为空");
        repository.upsertMember(kbId, userId, role);
    }

    public void updateMember(Caller caller, UUID kbId, UUID userId, KnowledgeBase.Role role) throws SQLException {
        KnowledgeBase kb = requireRole(caller, kbId, KnowledgeBase.Role.OWNER);
        if (userId == null || role == null) throw KbException.badRequest("INVALID_MEMBER", "成员与角色不能为空");
        if (kb.defaultKb()) throw KbException.conflict("DEFAULT_KB_PROTECTED", "默认政策库不支持成员管理");
        List<KnowledgeBaseRepository.Member> members = repository.listMembers(kbId);
        assertNotLastOwner(members, userId, role == KnowledgeBase.Role.OWNER);
        repository.upsertMember(kbId, userId, role);
    }

    public void removeMember(Caller caller, UUID kbId, UUID userId) throws SQLException {
        KnowledgeBase kb = requireRole(caller, kbId, KnowledgeBase.Role.OWNER);
        if (kb.defaultKb()) throw KbException.conflict("DEFAULT_KB_PROTECTED", "默认政策库不支持成员管理");
        if (userId == null) throw KbException.badRequest("INVALID_USER", "成员账号不能为空");
        assertNotLastOwner(repository.listMembers(kbId), userId, false);
        repository.removeMember(kbId, userId);
    }

    private static void assertNotLastOwner(List<KnowledgeBaseRepository.Member> members, UUID target, boolean keepOwner) {
        long owners = members.stream().filter(m -> m.role() == KnowledgeBase.Role.OWNER).count();
        boolean targetIsOwner = members.stream().anyMatch(m -> m.userId().equals(target) && m.role() == KnowledgeBase.Role.OWNER);
        if (targetIsOwner && !keepOwner && owners <= 1) {
            throw KbException.conflict("LAST_OWNER", "至少保留一名知识库所有者");
        }
    }

    private static KnowledgeBase.Role effectiveRole(Caller caller, KnowledgeBase kb, KnowledgeBase.Role memberRole) {
        if (caller != null && caller.admin()) return KnowledgeBase.Role.OWNER;
        if (memberRole != null) return memberRole;
        if (kb.publicReadable()) return KnowledgeBase.Role.VIEWER;
        return null;
    }

    private static String cleanName(String name) {
        String value = name == null ? "" : name.trim();
        if (value.isEmpty() || value.length() > 80) throw KbException.badRequest("INVALID_KB_NAME", "知识库名称需为 1 至 80 个字符");
        return value;
    }

    private static String cleanDescription(String description) {
        String value = description == null ? "" : description.trim();
        if (value.length() > 500) throw KbException.badRequest("INVALID_KB_DESCRIPTION", "知识库描述不能超过 500 个字符");
        return value;
    }
}

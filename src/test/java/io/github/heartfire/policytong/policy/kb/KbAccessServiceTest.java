package io.github.heartfire.policytong.policy.kb;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

class KbAccessServiceTest {
    private KnowledgeBaseRepository repository;
    private KbAccessService service;

    private static final UUID PRIVATE_ID = UUID.fromString("11111111-1111-1111-1111-111111111111");
    private static final UUID ALICE = UUID.fromString("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa");
    private static final UUID BOB = UUID.fromString("bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb");

    private static KnowledgeBase kb(UUID id, KnowledgeBase.Visibility visibility, boolean defaultKb) {
        Instant now = Instant.parse("2026-12-19T00:00:00Z");
        return new KnowledgeBase(id, defaultKb ? "北京政策库" : "团队资料",
                "", visibility, KnowledgeBase.Status.ACTIVE, defaultKb, null, now, now, null);
    }

    @BeforeEach
    void setUp() throws Exception {
        repository = mock(KnowledgeBaseRepository.class);
        service = new KbAccessService(repository);
        when(repository.memberRole(any(), any())).thenReturn(Optional.empty());
        when(repository.memberRoles(any())).thenReturn(Map.of());
        when(repository.findById(KnowledgeBase.DEFAULT_ID)).thenReturn(Optional.of(kb(KnowledgeBase.DEFAULT_ID, KnowledgeBase.Visibility.PUBLIC, true)));
    }

    @Test
    void guestSeesOnlyPublicKnowledgeBases() throws Exception {
        when(repository.listNotDeleted()).thenReturn(List.of(
                kb(KnowledgeBase.DEFAULT_ID, KnowledgeBase.Visibility.PUBLIC, true),
                kb(PRIVATE_ID, KnowledgeBase.Visibility.PRIVATE, false)));

        var visible = service.listVisible(KbAccessService.Caller.guest());

        assertEquals(1, visible.size());
        assertEquals(KnowledgeBase.DEFAULT_ID, visible.getFirst().knowledgeBase().id());
        assertEquals(KnowledgeBase.Role.VIEWER, visible.getFirst().role());
    }

    @Test
    void privateKnowledgeBaseRequiresMembership() throws Exception {
        when(repository.findById(PRIVATE_ID)).thenReturn(Optional.of(kb(PRIVATE_ID, KnowledgeBase.Visibility.PRIVATE, false)));
        when(repository.memberRole(PRIVATE_ID, ALICE)).thenReturn(Optional.of(KnowledgeBase.Role.EDITOR));

        assertEquals(KnowledgeBase.Role.EDITOR, service.visible(KbAccessService.Caller.user(ALICE, false), PRIVATE_ID).role());
        KbException editorCannotManage = assertThrows(KbException.class,
                () -> service.requireRole(KbAccessService.Caller.user(ALICE, false), PRIVATE_ID, KnowledgeBase.Role.OWNER));
        assertEquals(403, editorCannotManage.status());

        KbException guestDenied = assertThrows(KbException.class,
                () -> service.requireReadable(KbAccessService.Caller.guest(), PRIVATE_ID));
        assertEquals(401, guestDenied.status());

        KbException nonMemberDenied = assertThrows(KbException.class,
                () -> service.requireReadable(KbAccessService.Caller.user(BOB, false), PRIVATE_ID));
        assertEquals(403, nonMemberDenied.status());
    }

    @Test
    void platformAdminCanManageAnyActiveKnowledgeBase() throws Exception {
        when(repository.findById(PRIVATE_ID)).thenReturn(Optional.of(kb(PRIVATE_ID, KnowledgeBase.Visibility.PRIVATE, false)));

        var kb = service.requireRole(KbAccessService.Caller.user(ALICE, true), PRIVATE_ID, KnowledgeBase.Role.OWNER);

        assertEquals(PRIVATE_ID, kb.id());
    }

    @Test
    void retrievalScopeDefaultsToPublicPolicyKnowledgeBase() throws Exception {
        KbScope scope = service.retrievalScope(KbAccessService.Caller.guest(), List.of());

        assertEquals(List.of(KnowledgeBase.DEFAULT_ID), scope.kbIds());
    }

    @Test
    void retrievalScopeRejectsUnauthorizedAndOversizedSelection() throws Exception {
        when(repository.findById(PRIVATE_ID)).thenReturn(Optional.of(kb(PRIVATE_ID, KnowledgeBase.Visibility.PRIVATE, false)));
        when(repository.memberRole(PRIVATE_ID, ALICE)).thenReturn(Optional.of(KnowledgeBase.Role.VIEWER));

        KbScope scope = service.retrievalScope(KbAccessService.Caller.user(ALICE, false),
                List.of(KnowledgeBase.DEFAULT_ID, PRIVATE_ID, PRIVATE_ID));
        assertEquals(List.of(KnowledgeBase.DEFAULT_ID, PRIVATE_ID), scope.kbIds());

        KbException denied = assertThrows(KbException.class, () -> service.retrievalScope(
                KbAccessService.Caller.user(BOB, false), List.of(KnowledgeBase.DEFAULT_ID, PRIVATE_ID)));
        assertEquals(403, denied.status());

        List<UUID> tooMany = java.util.stream.IntStream.range(0, 11).mapToObj(i -> UUID.randomUUID()).toList();
        KbException oversized = assertThrows(KbException.class,
                () -> service.retrievalScope(KbAccessService.Caller.guest(), tooMany));
        assertEquals(400, oversized.status());
    }

    @Test
    void createMakesCreatorOwnerOfPrivateKnowledgeBase() throws Exception {
        when(repository.create(any(), eq("团队资料"), eq("内部制度"), eq(KnowledgeBase.Visibility.PRIVATE), eq(ALICE)))
                .thenReturn(kb(PRIVATE_ID, KnowledgeBase.Visibility.PRIVATE, false));

        var created = service.create(KbAccessService.Caller.user(ALICE, false), "团队资料", "内部制度", null);

        assertEquals(PRIVATE_ID, created.id());
        verify(repository).create(any(), eq("团队资料"), eq("内部制度"), eq(KnowledgeBase.Visibility.PRIVATE), eq(ALICE));
    }

    @Test
    void guestCannotCreateOrDelete() throws Exception {
        KbException createDenied = assertThrows(KbException.class,
                () -> service.create(KbAccessService.Caller.guest(), "x", "", null));
        assertEquals(401, createDenied.status());

        KbException deleteDenied = assertThrows(KbException.class,
                () -> service.delete(KbAccessService.Caller.guest(), KnowledgeBase.DEFAULT_ID));
        assertEquals(401, deleteDenied.status());
    }

    @Test
    void defaultKnowledgeBaseCannotBeDeletedOrMadePrivate() throws Exception {
        var admin = KbAccessService.Caller.user(ALICE, true);

        KbException deleteDenied = assertThrows(KbException.class,
                () -> service.delete(admin, KnowledgeBase.DEFAULT_ID));
        assertEquals(409, deleteDenied.status());

        KbException privateDenied = assertThrows(KbException.class,
                () -> service.update(admin, KnowledgeBase.DEFAULT_ID, null, null, KnowledgeBase.Visibility.PRIVATE));
        assertEquals(409, privateDenied.status());
        verify(repository, never()).markDeleting(any());
        verify(repository, never()).update(any(), any(), any(), any());
    }

    @Test
    void deletePrivateKnowledgeBaseMarksAndPurges() throws Exception {
        when(repository.findById(PRIVATE_ID)).thenReturn(Optional.of(kb(PRIVATE_ID, KnowledgeBase.Visibility.PRIVATE, false)));
        when(repository.memberRole(PRIVATE_ID, ALICE)).thenReturn(Optional.of(KnowledgeBase.Role.OWNER));

        service.delete(KbAccessService.Caller.user(ALICE, false), PRIVATE_ID);

        verify(repository).markDeleting(PRIVATE_ID);
        verify(repository).purge(PRIVATE_ID);
    }

    @Test
    void lastOwnerCannotBeRemovedOrDemoted() throws Exception {
        when(repository.findById(PRIVATE_ID)).thenReturn(Optional.of(kb(PRIVATE_ID, KnowledgeBase.Visibility.PRIVATE, false)));
        when(repository.memberRole(PRIVATE_ID, ALICE)).thenReturn(Optional.of(KnowledgeBase.Role.OWNER));
        var owner = new KnowledgeBaseRepository.Member(PRIVATE_ID, ALICE, KnowledgeBase.Role.OWNER, null);
        when(repository.listMembers(PRIVATE_ID)).thenReturn(List.of(owner));

        KbException removeDenied = assertThrows(KbException.class,
                () -> service.removeMember(KbAccessService.Caller.user(ALICE, false), PRIVATE_ID, ALICE));
        assertEquals(409, removeDenied.status());
        KbException demoteDenied = assertThrows(KbException.class,
                () -> service.updateMember(KbAccessService.Caller.user(ALICE, false), PRIVATE_ID, ALICE, KnowledgeBase.Role.VIEWER));
        assertEquals(409, demoteDenied.status());
        verify(repository, never()).removeMember(any(), any());
        verify(repository, never()).upsertMember(any(), any(), any());
    }

    @Test
    void scopeRejectsNullAndEmptyKbList() {
        assertThrows(IllegalArgumentException.class, () -> new KbScope(null));
        assertThrows(IllegalArgumentException.class, () -> new KbScope(List.of()));
    }
}

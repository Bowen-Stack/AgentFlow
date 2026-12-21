package com.agentflow.connector.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.agentflow.common.error.BusinessException;
import com.agentflow.common.error.ErrorCode;
import com.agentflow.connector.domain.ConnectorRepository;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**  / 管理端服务层映射、404 语义与管理动作审计。 */
class SideEffectAdminServiceTest {

    private final ConnectorRepository repo = mock(ConnectorRepository.class);
    private final ConnectorAudit audit = mock(ConnectorAudit.class);
    private final SideEffectAdminService service = new SideEffectAdminService(repo, audit);

    private static ConnectorRepository.SideEffectRow row(String key) {
        return new ConnectorRepository.SideEffectRow(key, "space", "c1", "op",
                "IN_PROGRESS", null, null);
    }

    @Test
    void listMapsRepositoryViewsAndClampsLimit() {
        when(repo.listSideEffects("space", null, 500)).thenReturn(java.util.List.of(
                new ConnectorRepository.SideEffectView("k", "space", "c", "op", "IN_PROGRESS",
                        null, null, null, null)));

        var rows = service.list("space", null, 10_000);

        assertEquals(1, rows.size());
        assertEquals("k", rows.get(0).idempotencyKey());
    }

    @Test
    void markUnknownAndDeleteSurface404WhenMissing() {
        when(repo.findSideEffect("ghost")).thenReturn(Optional.empty());

        assertEquals(ErrorCode.WF_NOT_FOUND_001, assertThrows(BusinessException.class,
                () -> service.markUnknown("ghost", "admin-1", "r")).errorCode());
        assertEquals(ErrorCode.WF_NOT_FOUND_001, assertThrows(BusinessException.class,
                () -> service.delete("ghost", "admin-1", "DELETE")).errorCode());

        when(repo.findSideEffect("k")).thenReturn(Optional.of(row("k")));
        when(repo.markSideEffectUnknownByAdmin("k")).thenReturn(1);
        when(repo.deleteSideEffect("k")).thenReturn(1);
        service.markUnknown("k", "admin-1", "investigating");
        service.delete("k", "admin-1", "confirmed duplicated side effect");
        verify(repo).markSideEffectUnknownByAdmin("k");
        verify(repo).deleteSideEffect("k");
        verify(audit).recordActor(eq("space"), eq("admin-1"),
                eq("ADMIN_SIDE_EFFECT_MARK_UNKNOWN"), anyMap());
        verify(audit).recordActor(eq("space"), eq("admin-1"),
                eq("ADMIN_SIDE_EFFECT_DELETED"), anyMap());
    }
}

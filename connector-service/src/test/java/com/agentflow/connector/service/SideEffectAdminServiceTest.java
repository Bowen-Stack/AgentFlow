package com.agentflow.connector.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.agentflow.common.error.BusinessException;
import com.agentflow.common.error.ErrorCode;
import com.agentflow.connector.domain.ConnectorRepository;
import org.junit.jupiter.api.Test;

/** AF3-19：管理端服务层映射与 404 语义。 */
class SideEffectAdminServiceTest {

    private final ConnectorRepository repo = mock(ConnectorRepository.class);
    private final SideEffectAdminService service = new SideEffectAdminService(repo);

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
        when(repo.markSideEffectUnknownByAdmin("ghost")).thenReturn(0);
        when(repo.deleteSideEffect("ghost")).thenReturn(0);

        assertEquals(ErrorCode.WF_NOT_FOUND_001, assertThrows(BusinessException.class,
                () -> service.markUnknown("ghost")).errorCode());
        assertEquals(ErrorCode.WF_NOT_FOUND_001, assertThrows(BusinessException.class,
                () -> service.delete("ghost")).errorCode());

        when(repo.markSideEffectUnknownByAdmin("k")).thenReturn(1);
        when(repo.deleteSideEffect("k")).thenReturn(1);
        service.markUnknown("k");
        service.delete("k");
        verify(repo).markSideEffectUnknownByAdmin("k");
        verify(repo).deleteSideEffect("k");
    }
}

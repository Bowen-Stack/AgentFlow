package com.agentflow.connector.service;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.agentflow.connector.domain.ConnectorRepository;
import org.junit.jupiter.api.Test;

/** AF3-19：定时回收超时未完成的外部调用租约。 */
class SideEffectLeaseReaperTest {

    private final ConnectorRepository repo = mock(ConnectorRepository.class);
    private final SideEffectLeaseReaper reaper = new SideEffectLeaseReaper(repo, 50);

    @Test
    void callsBatchExpiry() {
        when(repo.expireStaleInProgressBatch(50)).thenReturn(2);
        reaper.reap();
        verify(repo).expireStaleInProgressBatch(50);
    }

    @Test
    void databaseErrorIsSwallowedForNextRound() {
        when(repo.expireStaleInProgressBatch(50)).thenThrow(new RuntimeException("db down"));
        org.junit.jupiter.api.Assertions.assertDoesNotThrow(reaper::reap);
    }
}
package com.agentflow.workflow.lease;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Duration;
import org.junit.jupiter.api.Test;

class DbLeaderLeaseTest {

    private final LeaderLeaseMapper mapper = mock(LeaderLeaseMapper.class);
    private final DbLeaderLease lease = new DbLeaderLease(mapper);

    @Test
    void renewOrTakeoverSuccessMeansHeld() {
        when(mapper.renewOrTakeover(eq("af:projector:leader"), anyStringHolder(), eq(60_000L)))
                .thenReturn(1);

        assertTrue(lease.hold("af:projector:leader", Duration.ofSeconds(60)));
    }

    @Test
    void fallsBackToInsertWhenRowDoesNotExist() {
        when(mapper.renewOrTakeover(eq("k"), anyStringHolder(), eq(5_000L))).thenReturn(0);
        when(mapper.insertIfAbsent(eq("k"), anyStringHolder(), eq(5_000L))).thenReturn(1);

        assertTrue(lease.hold("k", Duration.ofSeconds(5)));
    }

    @Test
    void anotherLiveHolderMeansNotHeld() {
        when(mapper.renewOrTakeover(eq("k"), anyStringHolder(), anyLong())).thenReturn(0);
        when(mapper.insertIfAbsent(eq("k"), anyStringHolder(), anyLong())).thenReturn(0);

        assertFalse(lease.hold("k", Duration.ofSeconds(5)));
    }

    @Test
    void ttlIsClampedToAtLeastOneMillisecond() {
        lease.hold("k", Duration.ZERO);

        verify(mapper).renewOrTakeover(eq("k"), anyStringHolder(), eq(1L));
    }

    @Test
    void releaseUsesSameHolderId() {
        lease.hold("k", Duration.ofSeconds(5));
        lease.release("k");

        verify(mapper).release(eq("k"), anyStringHolder());
    }

    @Test
    void sameHolderIdIsReusedAcrossCallsSoRenewRecognisesItself() {
        lease.hold("k", Duration.ofSeconds(5));
        lease.hold("k", Duration.ofSeconds(5));

        var captor = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(mapper, org.mockito.Mockito.times(2))
                .renewOrTakeover(eq("k"), captor.capture(), anyLong());
        assertEquals(captor.getAllValues().get(0), captor.getAllValues().get(1));
    }

    private static String anyStringHolder() {
        return org.mockito.ArgumentMatchers.anyString();
    }
}

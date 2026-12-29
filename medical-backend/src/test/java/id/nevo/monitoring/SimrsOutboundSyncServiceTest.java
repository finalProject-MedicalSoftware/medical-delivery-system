package id.nevo.monitoring;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;

class SimrsOutboundSyncServiceTest {
    @Test
    void idempotencyKeyIsStablePerRequestAndTransition() {
        UUID mission = UUID.randomUUID();
        String first = SimrsOutboundSyncService.key(mission, "REQ-A", "MOCK_IN_TRANSIT");
        assertEquals(first, SimrsOutboundSyncService.key(mission, "REQ-A", "MOCK_IN_TRANSIT"));
        assertNotEquals(first, SimrsOutboundSyncService.key(mission, "REQ-B", "MOCK_IN_TRANSIT"));
        assertNotEquals(first, SimrsOutboundSyncService.key(mission, "REQ-A", "MOCK_ARRIVED_AT_ROOM"));
        assertTrue(first.matches("[A-Za-z0-9._:-]{1,64}"));
    }

    @Test
    void remoteProofNeverTreatsCancellationOrHandoverAsTransitOrTimeout() {
        assertTrue(SimrsOutboundSyncService.provesStatus("PENDING_INTEGRATION", "ARRIVED_AT_ROOM"));
        assertTrue(SimrsOutboundSyncService.provesStatus("NOT_COLLECTED", "NOT_COLLECTED"));
        assertFalse(SimrsOutboundSyncService.provesStatus("IN_TRANSIT", "CANCELLED"));
        assertFalse(SimrsOutboundSyncService.provesStatus("NOT_COLLECTED", "HANDOVER_CONFIRMED"));
        assertFalse(SimrsOutboundSyncService.provesStatus("ARRIVED_AT_ROOM", "IN_TRANSIT"));
    }

    @Test
    void oneMissionTransitionCreatesOneIntentPerRequest() {
        JdbcTemplate db = mock(JdbcTemplate.class);
        when(db.queryForList(contains("t_mission_delivery_request"), eq(String.class), any(UUID.class), any(UUID.class), any(UUID.class)))
                .thenReturn(List.of("REQ-A", "REQ-B"));
        var service = new SimrsOutboundSyncService(db, mock(SimrsClientService.class),
                mock(PlatformTransactionManager.class));
        UUID mission = UUID.randomUUID();
        service.enqueueMission(mission, "MOCK_IN_TRANSIT", "[SIMULASI] transit", null);
        verify(db, times(2)).update(contains("INSERT INTO t_simrs_outbound_sync"), any(Object[].class));
    }
}

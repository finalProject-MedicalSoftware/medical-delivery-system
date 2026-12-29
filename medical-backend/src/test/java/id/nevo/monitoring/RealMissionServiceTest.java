package id.nevo.monitoring;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class RealMissionServiceTest {
    private final JdbcTemplate db = mock(JdbcTemplate.class);
    private final InternalPublisher publisher = mock(InternalPublisher.class);
    private final SimrsOutboundSyncService outbox = mock(SimrsOutboundSyncService.class);
    private final RealMissionService service = new RealMissionService(db, publisher, outbox,
            mock(PlatformTransactionManager.class), 6, 60, "0.5, -1.0, 1.57");

    @Test
    void parsesHomeBaseOrIgnoresBrokenValue() {
        assertEquals(Map.of("x", 0.5, "y", -1.0, "yaw", 1.57), RealMissionService.parseHomeBase("0.5, -1.0, 1.57"));
        assertNull(RealMissionService.parseHomeBase(""));
        assertNull(RealMissionService.parseHomeBase("1,2"));
        assertNull(RealMissionService.parseHomeBase("a,b,c"));
    }

    @Test
    void legacyRobotFramesCannotChangeMissionOrGenerateHandoff() {
        service.onRobotEvent("ACK", Map.of("robot_id", "SIM-CAPSTONE", "command_id", "OP", "status", "ENQUEUED"));
        service.onRobotEvent("GOAL_COMPLETE", Map.of("robot_id", "SIM-CAPSTONE", "sequence", 1));
        service.onRobotEvent("PICKUP_CONFIRM", Map.of("robot_id", "SIM-CAPSTONE", "sequence", 1, "collected", false));
        service.onRobotEvent("PICKUP_CONFIRM", Map.of("robot_id", "SIM-CAPSTONE", "sequence", 1, "collected", true));
        verifyNoInteractions(db, publisher, outbox);
    }

    @Test
    void unverifiedRobotCannotBeDispatched() {
        when(db.queryForList(contains("registration_status"), eq(String.class), eq("SIM-CAPSTONE")))
                .thenReturn(List.of("DRAFT"));
        ResponseStatusException ex = assertThrows(ResponseStatusException.class,
                () -> service.requireDispatchable("SIM-CAPSTONE"));
        assertEquals(409, ex.getStatusCode().value());
        verifyNoInteractions(publisher, outbox);
    }

    @Test
    void transportFailureDoesNotReportCancellationOrPhysicalStop() {
        UUID missionId = UUID.randomUUID();
        RealMissionService missions = mock(RealMissionService.class);
        when(missions.cancelMission(missionId, "fixture-perawat")).thenReturn("CAPSTONE-SOCKET");
        @SuppressWarnings("unchecked") org.springframework.beans.factory.ObjectProvider<SimulatedRobotService> provider =
                mock(org.springframework.beans.factory.ObjectProvider.class);
        RobotAdapter adapter = mock(RobotAdapter.class);
        doThrow(new IllegalStateException("transport offline")).when(adapter)
                .executeCommand(any(UUID.class), eq("CAPSTONE-SOCKET"), eq("CMD_CANCEL_MISSION"), eq("fixture-perawat"), eq(Map.of()));
        var api = new MissionApi(db, provider, adapter, null, null);
        api.setRealMissionService(missions);
        var principal = mock(org.springframework.security.core.Authentication.class);
        when(principal.getName()).thenReturn("fixture-perawat");
        Map<String, Object> response = api.cancelMission(missionId, principal);
        assertEquals("UNKNOWN", response.get("status"));
        assertEquals("UNKNOWN", response.get("commandOutcome"));
        assertEquals(true, response.get("reconciliationRequired"));
    }

    @Test
    void cancelOnlyRecordsUncertaintyAndDoesNotSynchronizeClinicalStatus() {
        UUID mission = UUID.randomUUID();
        when(db.queryForList(contains("SELECT robot_id FROM t_mission"), eq(String.class), eq(mission)))
                .thenReturn(List.of("SIM-CAPSTONE"));
        when(db.queryForObject(contains("SELECT count(*) FROM t_mission"), eq(Integer.class), eq(mission)))
                .thenReturn(1);
        when(db.queryForList(contains("SET status='UNKNOWN'"), eq(UUID.class), eq("SIM-CAPSTONE")))
                .thenReturn(List.of(mission));
        assertEquals("SIM-CAPSTONE", service.cancelMission(mission, "fixture-perawat"));
        verify(db).update(contains("INSERT INTO h_mission_event"), eq(mission), eq("UNKNOWN"), eq("PERAWAT"), anyString());
        verifyNoInteractions(publisher, outbox);
    }
}

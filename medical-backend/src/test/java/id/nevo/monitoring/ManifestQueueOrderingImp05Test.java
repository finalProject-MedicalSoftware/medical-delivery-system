package id.nevo.monitoring;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ManifestQueueOrderingImp05Test {
    @Test
    void queuePositionUsesTheSameManifestSequenceAndIdOrderingAsDispatch() {
        JdbcTemplate db = mock(JdbcTemplate.class);
        UUID missionId = UUID.randomUUID();
        when(db.queryForList(anyString(), eq(Long.class), eq(missionId), eq(missionId)))
                .thenReturn(List.of(2L));
        var simulator = new SimulatedRobotService(db, mock(RobotWebSocketHandler.class),
                mock(SimrsClientService.class), new ObjectMapper());

        assertEquals(2, simulator.queuePosition(missionId));
        verify(db).queryForList(argThat(sql -> sql.contains(
                "ORDER BY created_at ASC, manifest_sequence ASC NULLS LAST, id ASC")),
                eq(Long.class), eq(missionId), eq(missionId));
        simulator.shutdownSimrsWriter();
    }

    @Test
    void missingManifestWaypointHoldsQueueInsteadOfSkippingToNextStop() {
        JdbcTemplate db = mock(JdbcTemplate.class);
        RobotWebSocketHandler socket = mock(RobotWebSocketHandler.class);
        UUID missionId = UUID.randomUUID();
        Map<String, Object> invalid = new HashMap<>();
        invalid.put("id", missionId);
        invalid.put("manifest_id", UUID.randomUUID());
        invalid.put("waypoint_id", null);
        when(db.queryForObject(contains("status='UNKNOWN'"), eq(Integer.class), eq("NEVO-01")))
                .thenReturn(0);
        when(db.queryForList(contains("FROM t_mission m LEFT JOIN"), eq("NEVO-01")))
                .thenReturn(List.of(invalid));
        var simulator = new SimulatedRobotService(db, socket,
                mock(SimrsClientService.class), new ObjectMapper());

        simulator.activateCommittedManifest();

        verify(db).update(contains("SET status='UNKNOWN'"), eq(missionId));
        verify(socket, never()).broadcast(eq("MISSION_EVENT"), any());
        simulator.shutdownSimrsWriter();
    }
}

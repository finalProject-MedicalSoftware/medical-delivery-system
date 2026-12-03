package id.nevo.monitoring;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class RobotCommandTransportEventApiTest {
    private final JdbcTemplate db = mock(JdbcTemplate.class);
    private final RobotCommandTransportEventApi api = new RobotCommandTransportEventApi(db, new ObjectMapper(), "test-only");
    private final UUID commandId = UUID.randomUUID();
    private final UUID eventId = UUID.randomUUID();

    private RobotCommandTransportEventApi.TransportEvent sent() {
        return new RobotCommandTransportEventApi.TransportEvent(eventId, commandId, "NEVO-TEST",
                "GATEWAY_SENT_UNCONFIRMED", "SENT_UNCONFIRMED", "GATEWAY", 2L, "2026-01-01T00:00:00Z");
    }

    private void command(String robot, String status) {
        when(db.queryForList(contains("FROM t_robot_command WHERE"), eq(commandId)))
                .thenReturn(List.of(Map.of("robot_id", robot, "status", status)));
        when(db.queryForList(contains("FROM t_robot_command_transport_event WHERE"), eq(String.class), eq(eventId)))
                .thenReturn(List.of());
    }

    private void status(HttpStatus expected, Runnable action) {
        assertEquals(expected, assertThrows(ResponseStatusException.class, action::run).getStatusCode());
    }

    @Test void acceptsUnconfirmedTransportWithoutChangingCommandState() {
        command("NEVO-TEST", "RECEIVED");
        when(db.update(contains("INSERT INTO t_robot_command_transport_event"), any(), any(), any(), any(), any()))
                .thenReturn(1);
        assertEquals("TRANSPORT_EVIDENCE_ONLY", api.ingest("test-only", sent()).get("outcome"));
        verify(db, never()).update(contains("UPDATE t_robot_command"), (Object[]) any());
    }

    @Test void rejectsUnauthorizedMissingUnknownAndMismatchedCommand() {
        status(HttpStatus.UNAUTHORIZED, () -> api.ingest(null, sent()));
        status(HttpStatus.BAD_REQUEST, () -> api.ingest("test-only", new RobotCommandTransportEventApi.TransportEvent(
                eventId, null, "NEVO-TEST", "GATEWAY_SENT_UNCONFIRMED", "SENT_UNCONFIRMED", "GATEWAY", 1L, null)));
        when(db.queryForList(contains("FROM t_robot_command WHERE"), eq(commandId))).thenReturn(List.of());
        status(HttpStatus.NOT_FOUND, () -> api.ingest("test-only", sent()));
        command("OTHER-ROBOT", "RECEIVED");
        status(HttpStatus.CONFLICT, () -> api.ingest("test-only", sent()));
    }

    @Test void duplicateIsIdempotentAndCollisionRejected() throws Exception {
        command("NEVO-TEST", "RECEIVED");
        String payload = new ObjectMapper().writeValueAsString(sent());
        when(db.queryForList(contains("FROM t_robot_command_transport_event WHERE"), eq(String.class), eq(eventId)))
                .thenReturn(List.of(payload));
        assertEquals(true, api.ingest("test-only", sent()).get("duplicate"));
        var collision = new RobotCommandTransportEventApi.TransportEvent(eventId, commandId, "NEVO-TEST",
                "GATEWAY_SENT_UNCONFIRMED", "SENT_UNCONFIRMED", "GATEWAY", 3L, sent().occurredAt());
        status(HttpStatus.CONFLICT, () -> api.ingest("test-only", collision));
        verify(db, never()).update(anyString(), (Object[]) any());
    }

    @Test void refusesPhysicalConfirmationAndTerminalRegression() {
        command("NEVO-TEST", "RECEIVED");
        var physical = new RobotCommandTransportEventApi.TransportEvent(eventId, commandId, "NEVO-TEST",
                "EXECUTION_CONFIRMED", "EXECUTION_CONFIRMED", "GATEWAY", 2L, null);
        status(HttpStatus.BAD_REQUEST, () -> api.ingest("test-only", physical));
        command("NEVO-TEST", "REJECTED");
        status(HttpStatus.CONFLICT, () -> api.ingest("test-only", sent()));
    }

    @Test void replayAfterTerminalChangeRemainsIdempotent() throws Exception {
        command("NEVO-TEST", "UNKNOWN");
        String payload = new ObjectMapper().writeValueAsString(sent());
        when(db.queryForList(contains("FROM t_robot_command_transport_event WHERE"), eq(String.class), eq(eventId)))
                .thenReturn(List.of(payload));
        assertEquals(true, api.ingest("test-only", sent()).get("duplicate"));
        verify(db, never()).update(anyString(), (Object[]) any());
    }
}

package id.nevo.monitoring;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.server.ResponseStatusException;

import java.util.LinkedHashMap;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class WebhookImp02Test {
    @Test
    void matchingSimrsDummyHandoffCreatesOnlyMockEvidence() {
        JdbcTemplate db = mock(JdbcTemplate.class);
        UUID eventId = UUID.randomUUID();
        UUID missionId = UUID.randomUUID();
        when(db.update(anyString(), any(Object[].class))).thenReturn(1);
        when(db.queryForList(contains("FOR UPDATE OF m"), any(Object[].class))).thenReturn(List.of(Map.of(
                "id", missionId, "request_code", "REQ-1", "patient_mrn", "SYN-1",
                "room_code", "ROOM-1", "bed_id", "BED-1", "compartment_no", 2,
                "navigation_status", "SUCCEEDED", "simulated", true,
                "updated_at", Timestamp.from(Instant.parse("2026-11-22T00:00:00Z")))));
        Map<String, Object> event = new LinkedHashMap<>(payload(eventId, "HANDOVER_CONFIRMED"));
        event.put("requestCode", "REQ-1");
        event.put("occurredAt", "2026-11-23T00:00:00Z");
        event.put("data", Map.of("patientMrn", "SYN-1", "roomCode", "ROOM-1",
                "bedId", "BED-1", "compartmentNo", 2, "method", "QR_SCAN"));

        var response = controller(db).receive("test-token", event);

        assertEquals("MOCK_CONFIRMED", response.getBody().get("mockHandoffProjection"));
        verify(db).update(contains("h_mission_mock_handoff_evidence"), any(Object[].class));
        verify(db, never()).update(contains("UPDATE t_mission SET status"), any(Object[].class));
    }

    @Test
    void incompleteHandoffRemainsForReconciliationWithoutFalseConfirmation() {
        JdbcTemplate db = mock(JdbcTemplate.class);
        when(db.update(anyString(), any(Object[].class))).thenReturn(1);
        Map<String, Object> event = new LinkedHashMap<>(payload(UUID.randomUUID(), "HANDOVER_CONFIRMED"));
        event.put("requestCode", "REQ-1");
        event.put("occurredAt", "2026-11-23T00:00:00Z");
        event.put("data", Map.of("patientMrn", "SYN-1", "method", "QR_SCAN"));

        var response = controller(db).receive("test-token", event);

        assertEquals("PENDING_RECONCILIATION", response.getBody().get("mockHandoffProjection"));
        verify(db, never()).update(contains("h_mission_mock_handoff_evidence"), any(Object[].class));
    }
    @Test
    void newEventIsAccepted() {
        JdbcTemplate db = mock(JdbcTemplate.class);
        when(db.update(anyString(), any(Object[].class))).thenReturn(1);
        var response = controller(db).receive("test-token", payload(UUID.randomUUID(), "DELIVERY_CREATED"));
        assertEquals(HttpStatus.OK, response.getStatusCode());
        assertEquals(true, response.getBody().get("accepted"));
        verify(db, never()).queryForObject(anyString(), eq(String.class), any(UUID.class));
    }

    @Test
    void identicalReplayIgnoresObjectKeyOrder() {
        JdbcTemplate db = mock(JdbcTemplate.class);
        UUID id = UUID.randomUUID();
        when(db.update(anyString(), any(Object[].class))).thenReturn(0);
        when(db.queryForObject(contains("payload::text"), eq(String.class), eq(id))).thenReturn(
                "{\"type\":\"DELIVERY_CREATED\",\"data\":{\"b\":2,\"a\":1},\"eventId\":\"" + id +
                "\",\"v\":1,\"requestCode\":\"REQ-1\",\"occurredAt\":\"2026-11-23T00:00:00Z\"}");
        when(db.queryForObject(contains("projection_status"), eq(String.class), eq(id))).thenReturn("IGNORED");
        var response = controller(db).receive("test-token", payload(id, "DELIVERY_CREATED"));
        assertEquals(HttpStatus.OK, response.getStatusCode());
        assertEquals(false, response.getBody().get("accepted"));
        assertEquals(true, response.getBody().get("duplicate"));
    }

    @Test
    void conflictingReplayDoesNotOverwrite() {
        JdbcTemplate db = mock(JdbcTemplate.class);
        UUID id = UUID.randomUUID();
        when(db.update(anyString(), any(Object[].class))).thenReturn(0);
        when(db.queryForObject(anyString(), eq(String.class), eq(id))).thenReturn(
                "{\"type\":\"OTHER\",\"eventId\":\"" + id + "\"}");
        var response = controller(db).receive("test-token", payload(id, "DELIVERY_CREATED"));
        assertEquals(HttpStatus.CONFLICT, response.getStatusCode());
        assertEquals("EVENT_ID_CONFLICT", response.getBody().get("error"));
        verify(db).update(contains("DO NOTHING"), any(Object[].class));
    }

    @Test
    void wrongTokenDoesNotTouchDatabase() {
        JdbcTemplate db = mock(JdbcTemplate.class);
        assertEquals(HttpStatus.UNAUTHORIZED,
                controller(db).receive("wrong", payload(UUID.randomUUID(), "DELIVERY_CREATED")).getStatusCode());
        verifyNoInteractions(db);
    }

    @Test
    void differentEventWithReusedIdempotencyKeyHasDistinctConflictCode() {
        JdbcTemplate db = mock(JdbcTemplate.class);
        when(db.update(anyString(), any(Object[].class))).thenReturn(0);
        var response = controller(db).receive("test-token", payload(UUID.randomUUID(), "DELIVERY_CREATED"));
        assertEquals(HttpStatus.CONFLICT, response.getStatusCode());
        assertEquals("IDEMPOTENCY_KEY_CONFLICT", response.getBody().get("error"));
        verify(db).queryForObject(anyString(), eq(String.class), any(UUID.class));
    }

    @Test
    void malformedEventNeverTouchesDatabase() {
        JdbcTemplate db = mock(JdbcTemplate.class);
        ResponseStatusException error = assertThrows(ResponseStatusException.class,
                () -> controller(db).receive("test-token", Map.of("eventId", "invalid", "type", "DELIVERY_CREATED")));
        assertEquals(HttpStatus.BAD_REQUEST, error.getStatusCode());
        verifyNoInteractions(db);
    }

    private WebhookSimrsController controller(JdbcTemplate db) {
        SimrsProperties props = new SimrsProperties();
        props.setWebhookToken("test-token");
        return new WebhookSimrsController(db, props);
    }

    private Map<String, Object> payload(UUID id, String type) {
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("eventId", id.toString());
        value.put("v", 1);
        value.put("requestCode", "REQ-1");
        value.put("occurredAt", "2026-11-23T00:00:00Z");
        value.put("type", type);
        value.put("data", Map.of("a", 1, "b", 2));
        return value;
    }
}

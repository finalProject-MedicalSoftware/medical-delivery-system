package id.nevo.monitoring;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.sql.Timestamp;
import java.time.Instant;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class PatientCommunicationSecurityTest {
    private static Authentication role(String name, String role) {
        return new UsernamePasswordAuthenticationToken(name, "unused",
                List.of(new SimpleGrantedAuthority("ROLE_" + role)));
    }

    @Test
    void operatorCannotReadOrAcknowledgePatientIntent() {
        PatientCommunicationService service = mock(PatientCommunicationService.class);
        PatientCommunicationApi api = new PatientCommunicationApi(service,
                mock(HmiIntegrationService.class), new ObjectMapper());
        assertEquals(HttpStatus.FORBIDDEN, assertThrows(ResponseStatusException.class,
                () -> api.pending(20, role("operator", "OPERATOR"))).getStatusCode());
        assertEquals(HttpStatus.FORBIDDEN, assertThrows(ResponseStatusException.class,
                () -> api.acknowledge(UUID.randomUUID(), role("operator", "OPERATOR"))).getStatusCode());
        assertEquals(HttpStatus.FORBIDDEN, assertThrows(ResponseStatusException.class,
                () -> api.pending(20, null)).getStatusCode());
        verifyNoInteractions(service);
    }

    @Test
    void deviceIngressRequiresHttpsAndSignedSessionBeforeParsing() {
        JdbcTemplate db = mock(JdbcTemplate.class);
        HmiIntegrationService hmi = new HmiIntegrationService(db, mock(SimrsClientService.class));
        PatientCommunicationApi api = new PatientCommunicationApi(
                mock(PatientCommunicationService.class), hmi, new ObjectMapper());
        MockHttpServletRequest plain = new MockHttpServletRequest("POST", "/api/v1/voice/device/patient-requests");
        assertEquals(HttpStatus.FORBIDDEN, assertThrows(ResponseStatusException.class,
                () -> api.request("{}", plain)).getStatusCode());
        MockHttpServletRequest secure = new MockHttpServletRequest("POST", "/api/v1/voice/device/patient-requests");
        secure.setSecure(true);
        assertEquals(HttpStatus.UNAUTHORIZED, assertThrows(ResponseStatusException.class,
                () -> api.request("{}", secure)).getStatusCode());
        verifyNoInteractions(db);
    }

    @Test
    void defaultOffAndRealModeCannotCreateOrReadIntent() {
        JdbcTemplate db = mock(JdbcTemplate.class);
        HmiIntegrationService.Principal device = new HmiIntegrationService.Principal(
                UUID.randomUUID(), UUID.randomUUID(), "TEST_ROBOT");
        for (PatientCommunicationService service : List.of(
                new PatientCommunicationService(db, false, true, true, "sim"),
                new PatientCommunicationService(db, true, false, true, "sim"),
                new PatientCommunicationService(db, true, true, false, "sim"),
                new PatientCommunicationService(db, true, true, true, "real"))) {
            assertEquals(HttpStatus.SERVICE_UNAVAILABLE, assertThrows(ResponseStatusException.class,
                    () -> service.request(device, UUID.randomUUID())).getStatusCode());
            assertEquals(HttpStatus.SERVICE_UNAVAILABLE, assertThrows(ResponseStatusException.class,
                    () -> service.pending(20)).getStatusCode());
        }
        verifyNoInteractions(db);
    }

    @Test
    void nurseCanReadOnlyPatientIntentWithoutStartingCall() {
        PatientCommunicationService service = mock(PatientCommunicationService.class);
        when(service.pending(20)).thenReturn(List.of(Map.of("robotId", "TEST_ROBOT")));
        PatientCommunicationApi api = new PatientCommunicationApi(service,
                mock(HmiIntegrationService.class), new ObjectMapper());
        assertEquals("TEST_ROBOT", api.pending(20, role("nurse", "PERAWAT")).get(0).get("robotId"));
        verify(service).pending(20);
        verifyNoMoreInteractions(service);
    }

    @Test
    void repeatedRequestIdReturnsSameIntentWithoutCreatingCall() {
        JdbcTemplate db = mock(JdbcTemplate.class);
        PatientCommunicationService service = new PatientCommunicationService(db, true, true, true, "sim");
        UUID deviceId = UUID.randomUUID();
        UUID requestId = UUID.randomUUID();
        var device = new HmiIntegrationService.Principal(deviceId, UUID.randomUUID(), "TEST_ROBOT");
        Map<String, Object> row = Map.of("request_id", requestId, "robot_id", "TEST_ROBOT",
                "device_id", deviceId, "state", "PENDING",
                "created_at", Timestamp.from(Instant.now()),
                "expires_at", Timestamp.from(Instant.now().plusSeconds(120)));
        when(db.queryForList(startsWith("SELECT robot_id FROM m_robot"), eq(String.class), eq("TEST_ROBOT")))
                .thenReturn(List.of("TEST_ROBOT"));
        when(db.queryForList(startsWith("SELECT request_id,robot_id,device_id,state,created_at,expires_at " +
                "FROM h_patient_communication_request WHERE request_id=?"), eq(requestId)))
                .thenReturn(List.of(row));
        Map<String, Object> result = service.request(device, requestId);
        assertEquals(requestId, result.get("requestId"));
        assertEquals(true, result.get("deduplicated"));
        verify(db, never()).update(startsWith("INSERT INTO h_patient_communication_request"), any(), any(), any(), any());
    }

    @Test
    void repeatedGestureUsesPendingRobotIntent() {
        JdbcTemplate db = mock(JdbcTemplate.class);
        PatientCommunicationService service = new PatientCommunicationService(db, true, true, true, "sim");
        UUID deviceId = UUID.randomUUID();
        UUID priorId = UUID.randomUUID();
        UUID newId = UUID.randomUUID();
        var device = new HmiIntegrationService.Principal(deviceId, UUID.randomUUID(), "TEST_ROBOT");
        Map<String, Object> row = Map.of("request_id", priorId, "robot_id", "TEST_ROBOT",
                "device_id", deviceId, "state", "PENDING",
                "created_at", Timestamp.from(Instant.now()),
                "expires_at", Timestamp.from(Instant.now().plusSeconds(120)));
        when(db.queryForList(startsWith("SELECT robot_id FROM m_robot"), eq(String.class), eq("TEST_ROBOT")))
                .thenReturn(List.of("TEST_ROBOT"));
        when(db.queryForList(contains("FROM h_patient_communication_request WHERE request_id=?"), eq(newId)))
                .thenReturn(List.of());
        when(db.queryForList(startsWith("SELECT m.id FROM t_mission"), eq("TEST_ROBOT")))
                .thenReturn(List.of(Map.of("id", UUID.randomUUID())));
        when(db.queryForObject(startsWith("SELECT count(*) FROM h_voice_call"), eq(Integer.class), eq("TEST_ROBOT")))
                .thenReturn(0);
        when(db.queryForList(contains("WHERE robot_id=? AND state='PENDING'"), eq("TEST_ROBOT")))
                .thenReturn(List.of(row));
        Map<String, Object> result = service.request(device, newId);
        assertEquals(priorId, result.get("requestId"));
        assertEquals(true, result.get("deduplicated"));
        verify(db, never()).update(startsWith("INSERT INTO h_patient_communication_request"), any(), any(), any(), any());
    }

    @Test
    void expiredRequestIsNotReturnedToNurse() {
        JdbcTemplate db = mock(JdbcTemplate.class);
        PatientCommunicationService service = new PatientCommunicationService(db, true, true, true, "sim");
        when(db.queryForList(contains("state='PENDING' AND expires_at>now()"), eq(20)))
                .thenReturn(List.of());
        assertTrue(service.pending(20).isEmpty());
        service.expire();
        verify(db).update(contains("state='EXPIRED'"));
    }
}

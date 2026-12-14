package id.nevo.monitoring;

import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.web.server.ResponseStatusException;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.sql.Timestamp;
import java.time.Instant;
import org.springframework.dao.DataIntegrityViolationException;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.security.spec.ECGenParameterSpec;
import java.nio.charset.StandardCharsets;
import java.util.Base64;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class VoiceCallSecurityTest {
    private static Authentication role(String name, String role) {
        return new UsernamePasswordAuthenticationToken(name, "unused",
                List.of(new SimpleGrantedAuthority("ROLE_" + role)));
    }

    @Test
    void operatorAndAnonymousCannotControlCalls() {
        VoiceCallService service = mock(VoiceCallService.class);
        VoiceCallApi api = new VoiceCallApi(service, mock(HmiIntegrationService.class),
                new com.fasterxml.jackson.databind.ObjectMapper());
        assertEquals(HttpStatus.FORBIDDEN, assertThrows(ResponseStatusException.class,
                () -> api.request(Map.of("robotId", "TFRB5"), role("operator", "OPERATOR"))).getStatusCode());
        assertEquals(HttpStatus.FORBIDDEN, assertThrows(ResponseStatusException.class,
                () -> api.webSignal(UUID.randomUUID(), Map.of("kind", "offer", "payload", "m=audio"),
                        role("operator", "OPERATOR"))).getStatusCode());
        assertEquals(HttpStatus.FORBIDDEN, assertThrows(ResponseStatusException.class,
                () -> new VoiceCallLogApi(service).logs(10, null)).getStatusCode());
        verifyNoInteractions(service);
    }

    @Test
    void operatorMayReadCallMetadataEvenWhenCallingIsOff() {
        JdbcTemplate db = mock(JdbcTemplate.class);
        VoiceCallLogApi logs = new VoiceCallLogApi(new VoiceCallService(db, false, false, "sim"));
        when(db.queryForList(contains("FROM h_voice_call ORDER BY created_at DESC"), eq(10)))
                .thenReturn(List.of());
        assertTrue(logs.logs(10, role("operator", "OPERATOR")).isEmpty());
        verify(db).queryForList(contains("FROM h_voice_call ORDER BY created_at DESC"), eq(10));
    }

    @Test
    void restartClosesStaleCallsEvenIfFeatureIsNowOff() {
        JdbcTemplate db = mock(JdbcTemplate.class);
        new VoiceCallService(db, false, false, "sim").recoverAfterRestart();
        verify(db).update(contains("end_reason='SERVER_RESTART'"));
    }

    @Test
    void hmiNeedsHttpsAndSignedSession() {
        JdbcTemplate db = mock(JdbcTemplate.class);
        HmiIntegrationService hmi = new HmiIntegrationService(db, mock(SimrsClientService.class));
        VoiceCallApi api = new VoiceCallApi(mock(VoiceCallService.class), hmi,
                new com.fasterxml.jackson.databind.ObjectMapper());
        MockHttpServletRequest plain = new MockHttpServletRequest("GET", "/api/v1/voice/device/events");
        assertEquals(HttpStatus.FORBIDDEN, assertThrows(ResponseStatusException.class,
                () -> api.deviceEvents(0, plain)).getStatusCode());
        MockHttpServletRequest secure = new MockHttpServletRequest("GET", "/api/v1/voice/device/events");
        secure.setSecure(true);
        assertEquals(HttpStatus.UNAUTHORIZED, assertThrows(ResponseStatusException.class,
                () -> api.deviceEvents(0, secure)).getStatusCode());
    }

    @Test
    void validP256SignedHmiRequestRejectsNonceReplay() throws Exception {
        JdbcTemplate db = mock(JdbcTemplate.class);
        HmiIntegrationService hmi = new HmiIntegrationService(db, mock(SimrsClientService.class));
        UUID sessionId = UUID.randomUUID();
        UUID deviceId = UUID.randomUUID();
        String nonce = "syntheticNonce01234567890123";
        String timestamp = Long.toString(Instant.now().getEpochSecond());
        String path = "/api/v1/voice/device/events";
        var generator = KeyPairGenerator.getInstance("EC");
        generator.initialize(new ECGenParameterSpec("secp256r1"));
        var keys = generator.generateKeyPair();
        String key = Base64.getUrlEncoder().withoutPadding().encodeToString(keys.getPublic().getEncoded());
        String canonical = "GET\n" + path + "\n" + HmiIntegrationService.sha256("") + "\n" +
                sessionId + "\n" + nonce + "\n" + timestamp;
        Signature signer = Signature.getInstance("SHA256withECDSA");
        signer.initSign(keys.getPrivate());
        signer.update(canonical.getBytes(StandardCharsets.UTF_8));
        String proof = Base64.getUrlEncoder().withoutPadding().encodeToString(signer.sign());
        when(db.queryForList(contains("SELECT s.device_id"), eq(sessionId)))
                .thenReturn(List.of(Map.of("device_id", deviceId, "robot_id", "TFRB5", "public_key", key)));
        when(db.update(contains("INSERT INTO h_hmi_request_nonce"), eq(sessionId), eq(nonce)))
                .thenReturn(1, 0);
        MockHttpServletRequest request = new MockHttpServletRequest("GET", path);
        request.setSecure(true);
        request.addHeader("X-HMI-Session", sessionId.toString());
        request.addHeader("X-HMI-Nonce", nonce);
        request.addHeader("X-HMI-Timestamp", timestamp);
        request.addHeader("X-HMI-Signature", proof);
        assertEquals(deviceId, hmi.authenticate(request, "").deviceId());
        assertEquals(HttpStatus.CONFLICT, assertThrows(ResponseStatusException.class,
                () -> hmi.authenticate(request, "")).getStatusCode());
    }

    @Test
    void realRobotModeAndDisabledFeatureFailClosed() {
        JdbcTemplate db = mock(JdbcTemplate.class);
        VoiceCallService real = new VoiceCallService(db, true, true, "real");
        assertEquals("VOICE_SAFETY_APPROVAL_PENDING", real.availability("TFRB5").get("reason"));
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, assertThrows(ResponseStatusException.class,
                () -> real.request("TFRB5", "perawat")).getStatusCode());
        VoiceCallService off = new VoiceCallService(db, false, false, "sim");
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, assertThrows(ResponseStatusException.class,
                () -> off.request("TFRB5", "perawat")).getStatusCode());
        verifyNoInteractions(db);
    }

    @Test
    void offlineDeviceAndDatabaseBusyBothRejectCall() {
        JdbcTemplate db = mock(JdbcTemplate.class);
        VoiceCallService service = new VoiceCallService(db, true, true, "sim");
        UUID deviceId = UUID.randomUUID();
        when(db.queryForList(contains("SELECT d.device_id"), eq("TFRB5")))
                .thenReturn(List.of(Map.of("device_id", deviceId)));
        assertEquals("HMI_OFFLINE_OR_UNBOUND", service.availability("TFRB5").get("reason"));
        assertEquals(HttpStatus.CONFLICT, assertThrows(ResponseStatusException.class,
                () -> service.request("TFRB5", "perawat")).getStatusCode());
        service.deviceEvents(new HmiIntegrationService.Principal(deviceId, UUID.randomUUID(), "TFRB5"), 0);
        when(db.queryForList(contains("SELECT m.id FROM t_mission"), eq("TFRB5")))
                .thenReturn(List.of(Map.of("id", UUID.randomUUID())));
        when(db.queryForObject(contains("caller_username=?"), eq(Integer.class), eq("perawat")))
                .thenReturn(0);
        when(db.update(startsWith("INSERT INTO h_voice_call"), any(), any(), any(), any(), any()))
                .thenThrow(new DataIntegrityViolationException("unique active robot"));
        assertEquals(HttpStatus.CONFLICT, assertThrows(ResponseStatusException.class,
                () -> service.request("TFRB5", "perawat")).getStatusCode());
    }

    @Test
    void expiredCallIsMarkedTimedOut() {
        JdbcTemplate db = mock(JdbcTemplate.class);
        VoiceCallService service = new VoiceCallService(db, true, true, "sim");
        UUID id = UUID.randomUUID();
        UUID deviceId = UUID.randomUUID();
        when(db.queryForList(contains("AS device_active FROM h_voice_call c")))
                .thenReturn(List.of(Map.of("call_id", id, "device_id", deviceId,
                        "state", "REQUESTED", "expires_at", Timestamp.from(Instant.now().minusSeconds(1)))));
        service.expire();
        verify(db).update(contains("SET state=?,ended_at=now()"), eq("TIMED_OUT"), eq("TIMEOUT"), eq(id));
    }

    @Test
    void syntheticCallChecksBindingOrderAudioOnlyAndEnd() {
        JdbcTemplate db = mock(JdbcTemplate.class);
        VoiceCallService service = new VoiceCallService(db, true, true, "sim");
        UUID deviceId = UUID.randomUUID();
        HmiIntegrationService.Principal device =
                new HmiIntegrationService.Principal(deviceId, UUID.randomUUID(), "TFRB5");
        // A signed device poll is the presence proof; these unit-test identities are synthetic.
        service.deviceEvents(device, 0);
        when(db.queryForList(contains("SELECT d.device_id"), eq("TFRB5")))
                .thenReturn(List.of(Map.of("device_id", deviceId)));
        UUID stopId = UUID.randomUUID();
        when(db.queryForList(contains("SELECT m.id FROM t_mission"), eq("TFRB5")))
                .thenReturn(List.of(Map.of("id", stopId)));
        when(db.queryForObject(contains("caller_username=?"), eq(Integer.class), eq("perawat")))
                .thenReturn(0);
        Map<String, Object> created = service.request("TFRB5", "perawat");
        UUID id = (UUID) created.get("callId");
        Map<String, Object> row = new HashMap<>(Map.of("call_id", id, "device_id", deviceId,
                "robot_id", "TFRB5", "caller_username", "perawat", "state", "REQUESTED"));
        when(db.queryForList(startsWith("SELECT call_id,robot_id,device_id"), eq(id)))
                .thenReturn(List.of(row));
        when(db.update(startsWith("UPDATE h_voice_call SET state='CONNECTING'"), eq(id))).thenReturn(1);
        assertEquals("CONNECTING", service.accept(id, device).get("state"));
        row.put("state", "CONNECTING");
        assertEquals(HttpStatus.CONFLICT, assertThrows(ResponseStatusException.class,
                () -> service.signal(id, "perawat", null, "ice", "{}")).getStatusCode());
        assertEquals(HttpStatus.BAD_REQUEST, assertThrows(ResponseStatusException.class,
                () -> service.signal(id, "perawat", null, "offer", "m=audio\nm=video")).getStatusCode());
        assertEquals(HttpStatus.FORBIDDEN, assertThrows(ResponseStatusException.class,
                () -> service.signal(id, "operator", null, "offer", "m=audio")).getStatusCode());
        assertEquals(HttpStatus.FORBIDDEN, assertThrows(ResponseStatusException.class,
                () -> service.signal(id, null,
                        new HmiIntegrationService.Principal(UUID.randomUUID(), UUID.randomUUID(), "TFRB5"),
                        "answer", "m=audio")).getStatusCode());
        assertTrue((Boolean) service.signal(id, "perawat", null, "offer", "m=audio").get("accepted"));
        assertEquals(HttpStatus.CONFLICT, assertThrows(ResponseStatusException.class,
                () -> service.signal(id, "perawat", null, "offer", "m=audio")).getStatusCode());
        assertTrue((Boolean) service.signal(id, null, device, "answer", "m=audio").get("accepted"));
        assertEquals("CONNECTED", service.connected(id, "perawat").get("state"));
        assertEquals("ENDED", service.end(id, "perawat", null, "HANGUP").get("state"));
        row.put("state", "ENDED");
        assertEquals("ENDED", service.end(id, "perawat", null, "HANGUP").get("state"));
    }
}

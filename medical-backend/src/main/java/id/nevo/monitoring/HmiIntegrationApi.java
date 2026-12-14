package id.nevo.monitoring;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.util.Map;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/** HTTPS HMI preparation. Absent entirely unless explicitly enabled after owner approval. */
@RestController
@RequestMapping("/api/v1/hmi")
@ConditionalOnProperty(prefix = "nevo.hmi", name = "integration-enabled", havingValue = "true")
public class HmiIntegrationApi {
    private final HmiIntegrationService hmi;
    private final SimulatorVoiceIdentityService simulatorIdentity;
    private final ReauthenticationService reauth;
    private final AccessAuditService audit;
    private final ObjectMapper json;
    private final int pickupTimeoutSeconds;
    private final boolean clinicalEnabled;

    public HmiIntegrationApi(HmiIntegrationService hmi, SimulatorVoiceIdentityService simulatorIdentity,
                             ReauthenticationService reauth,
                             AccessAuditService audit, ObjectMapper json,
                             @Value("${nevo.hmi.pickup-timeout-seconds:15}") int pickupTimeoutSeconds,
                             @Value("${nevo.hmi.clinical-enabled:false}") boolean clinicalEnabled) {
        this.hmi = hmi;
        this.simulatorIdentity = simulatorIdentity;
        this.reauth = reauth;
        this.audit = audit;
        this.json = json;
        this.pickupTimeoutSeconds = pickupTimeoutSeconds;
        this.clinicalEnabled = clinicalEnabled;
    }

    private static void tls(HttpServletRequest request) {
        if (!request.isSecure()) throw HmiIntegrationService.reject(HttpStatus.FORBIDDEN, "HTTPS wajib untuk HMI");
    }

    @GetMapping("/admin/devices")
    public List<Map<String, Object>> devices(HttpServletRequest request) {
        tls(request);
        return hmi.devices();
    }

    @PostMapping("/admin/devices")
    @Transactional
    public Map<String, Object> register(@RequestBody Map<String, String> body, HttpServletRequest request, Authentication actor) {
        tls(request);
        reauth.consume(request, actor, "HMI_PAIR");
        Map<String, Object> result = hmi.register(body.get("robotId"), body.get("publicKey"));
        audit.record(actor.getName(), "HMI_REGISTER", "HMI", String.valueOf(result.get("deviceId")), "ACCEPTED");
        return result;
    }

    @PostMapping("/admin/simulator-voice-attestations")
    @Transactional
    public Map<String, Object> attestSimulator(@RequestBody Map<String, String> body,
                                                HttpServletRequest request, Authentication actor) {
        tls(request);
        if (body == null || !body.keySet().equals(Set.of("robotId")))
            throw HmiIntegrationService.reject(HttpStatus.BAD_REQUEST, "Field attestation tidak valid");
        reauth.consume(request, actor, "HMI_PAIR");
        Map<String, Object> result = simulatorIdentity.issue(body.get("robotId"), actor.getName());
        audit.record(actor.getName(), "SIMULATOR_VOICE_ATTEST", "SIMULATOR",
                String.valueOf(result.get("attestationId")), "ACCEPTED");
        return result;
    }

    @PostMapping("/admin/simulator-voice-attestations/{id}/revoke")
    @Transactional
    public Map<String, Object> revokeSimulator(@PathVariable UUID id, HttpServletRequest request, Authentication actor) {
        tls(request);
        reauth.consume(request, actor, "HMI_PAIR");
        simulatorIdentity.revoke(id, actor.getName());
        audit.record(actor.getName(), "SIMULATOR_VOICE_REVOKE", "SIMULATOR", id.toString(), "ACCEPTED");
        return Map.of("attestationId", id, "status", "REVOKED");
    }

    @PostMapping("/admin/simulator-voice-devices")
    @Transactional
    public Map<String, Object> registerSimulatorVoiceDevice(@RequestBody Map<String, String> body,
                                                              HttpServletRequest request, Authentication actor) {
        tls(request);
        if (body == null || !body.keySet().equals(Set.of("robotId", "publicKey")))
            throw HmiIntegrationService.reject(HttpStatus.BAD_REQUEST, "Field perangkat tidak valid");
        reauth.consume(request, actor, "HMI_PAIR");
        Map<String, Object> result = hmi.registerSimulatorVoice(body.get("robotId"), body.get("publicKey"));
        audit.record(actor.getName(), "HMI_SIMULATOR_VOICE_REGISTER", "HMI",
                String.valueOf(result.get("deviceId")), "ACCEPTED");
        return result;
    }

    @PostMapping("/admin/devices/{deviceId}/approve")
    @Transactional
    public Map<String, Object> approve(@PathVariable UUID deviceId, HttpServletRequest request, Authentication actor) {
        tls(request);
        reauth.consume(request, actor, "HMI_PAIR");
        hmi.approve(deviceId, actor.getName());
        audit.record(actor.getName(), "HMI_APPROVE", "HMI", deviceId.toString(), "ACCEPTED");
        return Map.of("deviceId", deviceId, "status", "ACTIVE");
    }

    @PostMapping("/admin/devices/{deviceId}/revoke")
    @Transactional
    public Map<String, Object> revoke(@PathVariable UUID deviceId, HttpServletRequest request, Authentication actor) {
        tls(request);
        reauth.consume(request, actor, "HMI_PAIR");
        hmi.revoke(deviceId);
        audit.record(actor.getName(), "HMI_REVOKE", "HMI", deviceId.toString(), "ACCEPTED");
        return Map.of("deviceId", deviceId, "status", "REVOKED");
    }

    @PostMapping("/device/challenges")
    public Map<String, Object> challenge(@RequestBody Map<String, String> body, HttpServletRequest request) {
        tls(request);
        return hmi.challenge(HmiIntegrationService.uuid(body.get("deviceId")));
    }

    @PostMapping("/device/sessions")
    public Map<String, Object> session(@RequestBody Map<String, String> body, HttpServletRequest request) {
        tls(request);
        return hmi.prove(HmiIntegrationService.uuid(body.get("deviceId")),
                HmiIntegrationService.uuid(body.get("challengeId")), body.get("proof"));
    }

    @GetMapping("/device/context")
    public Map<String, Object> context(HttpServletRequest request) {
        tls(request);
        if (!clinicalEnabled) throw HmiIntegrationService.reject(HttpStatus.SERVICE_UNAVAILABLE, "Bedside klinis belum diaktifkan");
        if (pickupTimeoutSeconds < 10 || pickupTimeoutSeconds > 15)
            throw HmiIntegrationService.reject(HttpStatus.SERVICE_UNAVAILABLE, "Timeout HMI di luar rentang aman");
        return hmi.context(hmi.authenticate(request, ""), pickupTimeoutSeconds);
    }

    @PostMapping("/device/verify-qr")
    public Map<String, Object> verifyQr(@RequestBody String body, HttpServletRequest request) {
        tls(request);
        if (!clinicalEnabled) throw HmiIntegrationService.reject(HttpStatus.SERVICE_UNAVAILABLE, "Verifikasi klinis belum diaktifkan");
        if (body.length() > 2048) throw HmiIntegrationService.reject(HttpStatus.PAYLOAD_TOO_LARGE, "Scan terlalu besar");
        HmiIntegrationService.Principal principal = hmi.authenticate(request, body);
        Map<String, Object> data;
        try {
            data = json.readValue(body, new TypeReference<>() {});
        } catch (Exception e) { throw HmiIntegrationService.reject(HttpStatus.BAD_REQUEST, "JSON scan tidak valid"); }
        if (data == null || !data.keySet().equals(Set.of("stopMissionId", "contextVersion", "scanUrl")))
            throw HmiIntegrationService.reject(HttpStatus.BAD_REQUEST, "Field scan tidak sesuai kontrak");
        return hmi.verifyQr(principal, HmiIntegrationService.uuid(String.valueOf(data.get("stopMissionId"))),
                String.valueOf(data.get("contextVersion")), String.valueOf(data.get("scanUrl")));
    }

    @PostMapping("/device/events")
    public Map<String, Object> event(@RequestBody String body, HttpServletRequest request) {
        tls(request);
        if (!clinicalEnabled) throw HmiIntegrationService.reject(HttpStatus.SERVICE_UNAVAILABLE, "Event klinis belum diaktifkan");
        if (body.length() > 8192) throw HmiIntegrationService.reject(HttpStatus.PAYLOAD_TOO_LARGE, "Event terlalu besar");
        HmiIntegrationService.Principal principal = hmi.authenticate(request, body);
        Map<String, Object> data;
        try {
            data = json.readValue(body, new TypeReference<>() {});
        } catch (Exception e) { throw HmiIntegrationService.reject(HttpStatus.BAD_REQUEST, "JSON event tidak valid"); }
        if (data == null || !data.keySet().equals(Set.of("eventId", "stopMissionId", "eventType", "contextVersion")))
            throw HmiIntegrationService.reject(HttpStatus.BAD_REQUEST, "Field event tidak sesuai kontrak");
        return hmi.record(principal, HmiIntegrationService.uuid(String.valueOf(data.get("eventId"))),
                HmiIntegrationService.uuid(String.valueOf(data.get("stopMissionId"))),
                String.valueOf(data.get("eventType")), String.valueOf(data.get("contextVersion")), body);
    }

    @GetMapping("/device/events/{eventId}")
    public Map<String, Object> eventStatus(@PathVariable UUID eventId, HttpServletRequest request) {
        tls(request);
        return hmi.event(hmi.authenticate(request, ""), eventId);
    }
}

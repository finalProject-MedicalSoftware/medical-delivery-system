package id.nevo.monitoring;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Signed HMI gesture intent and PERAWAT-only inbox. Distinct from CALL_REQUEST. */
@RestController
@RequestMapping("/api/v1/voice")
@ConditionalOnProperty(prefix = "nevo.voice", name = "enabled", havingValue = "true")
public class PatientCommunicationApi {
    private final PatientCommunicationService requests;
    private final HmiIntegrationService hmi;
    private final ObjectMapper json;

    public PatientCommunicationApi(PatientCommunicationService requests, HmiIntegrationService hmi,
                                   ObjectMapper json) {
        this.requests = requests;
        this.hmi = hmi;
        this.json = json;
    }

    private static String nurse(Authentication auth) {
        if (auth == null || auth.getAuthorities().stream().noneMatch(a -> "ROLE_PERAWAT".equals(a.getAuthority())))
            throw VoiceCallService.reject(HttpStatus.FORBIDDEN, "PERAWAT_ONLY");
        return auth.getName();
    }

    @PostMapping("/device/patient-requests")
    @ResponseStatus(HttpStatus.CREATED)
    public Map<String, Object> request(@RequestBody String raw, HttpServletRequest http) {
        if (!http.isSecure()) throw VoiceCallService.reject(HttpStatus.FORBIDDEN, "HTTPS_REQUIRED");
        HmiIntegrationService.Principal principal = hmi.authenticateVoice(http, raw);
        if (raw.length() > 256) throw VoiceCallService.reject(HttpStatus.PAYLOAD_TOO_LARGE, "BODY_TOO_LARGE");
        try {
            Map<?, ?> body = json.readValue(raw, Map.class);
            if (body == null || body.size() != 1 || !(body.get("requestId") instanceof String id))
                throw new IllegalArgumentException();
            return requests.request(principal, UUID.fromString(id));
        } catch (IllegalArgumentException ex) {
            throw VoiceCallService.reject(HttpStatus.BAD_REQUEST, "BODY_INVALID");
        } catch (com.fasterxml.jackson.core.JsonProcessingException ex) {
            throw VoiceCallService.reject(HttpStatus.BAD_REQUEST, "BODY_INVALID");
        }
    }

    @GetMapping("/web/patient-requests")
    public List<Map<String, Object>> pending(@RequestParam(defaultValue = "20") int limit,
                                             Authentication auth) {
        nurse(auth);
        return requests.pending(limit);
    }

    @PostMapping("/web/patient-requests/{id}/ack")
    public Map<String, Object> acknowledge(@PathVariable UUID id, Authentication auth) {
        return requests.acknowledge(id, nurse(auth));
    }
}

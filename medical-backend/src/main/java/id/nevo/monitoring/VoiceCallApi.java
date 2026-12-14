package id.nevo.monitoring;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

import java.util.Map;
import java.util.UUID;

/** HTTPS signaling only. No media, robot commands, or clinical status changes. */
@RestController
@RequestMapping("/api/v1/voice")
@ConditionalOnProperty(prefix = "nevo.voice", name = "enabled", havingValue = "true")
public class VoiceCallApi {
    private final VoiceCallService calls;
    private final HmiIntegrationService hmi;
    private final ObjectMapper json;

    public VoiceCallApi(VoiceCallService calls, HmiIntegrationService hmi, ObjectMapper json) {
        this.calls = calls;
        this.hmi = hmi;
        this.json = json;
    }

    private static String caller(Authentication auth) {
        if (auth == null || auth.getAuthorities().stream().noneMatch(a -> "ROLE_PERAWAT".equals(a.getAuthority())))
            throw VoiceCallService.reject(HttpStatus.FORBIDDEN, "PERAWAT_ONLY");
        return auth.getName();
    }

    private static void tls(HttpServletRequest request) {
        if (!request.isSecure()) throw VoiceCallService.reject(HttpStatus.FORBIDDEN, "HTTPS_REQUIRED");
    }

    private HmiIntegrationService.Principal device(HttpServletRequest req, String body) {
        tls(req);
        return hmi.authenticateVoice(req, body);
    }

    private Map<String, String> body(String raw) {
        if (raw == null || raw.length() > 20000) throw VoiceCallService.reject(HttpStatus.PAYLOAD_TOO_LARGE, "BODY_TOO_LARGE");
        try {
            Map<String, String> parsed = json.readValue(raw, new TypeReference<>() {});
            if (parsed == null) throw new IllegalArgumentException();
            return parsed;
        } catch (Exception ex) {
            throw VoiceCallService.reject(HttpStatus.BAD_REQUEST, "BODY_INVALID");
        }
    }

    @GetMapping("/web/availability/{robotId}")
    public Map<String, Object> availability(@PathVariable String robotId, Authentication auth) {
        caller(auth);
        return calls.availability(robotId);
    }

    @PostMapping("/web/calls")
    @ResponseStatus(HttpStatus.CREATED)
    public Map<String, Object> request(@RequestBody Map<String, String> body, Authentication auth) {
        String user = caller(auth);
        if (body == null || body.size() != 1 || !body.containsKey("robotId"))
            throw VoiceCallService.reject(HttpStatus.BAD_REQUEST, "BODY_INVALID");
        return calls.request(body.get("robotId"), user);
    }

    @GetMapping("/web/calls/{id}/events")
    public Map<String, Object> webEvents(@PathVariable UUID id, @RequestParam(defaultValue = "0") int since,
                                         Authentication auth) {
        return calls.webEvents(id, caller(auth), since);
    }

    @PostMapping("/web/calls/{id}/signal")
    public Map<String, Object> webSignal(@PathVariable UUID id, @RequestBody Map<String, String> body,
                                          Authentication auth) {
        if (body == null || !body.keySet().equals(java.util.Set.of("kind", "payload")))
            throw VoiceCallService.reject(HttpStatus.BAD_REQUEST, "BODY_INVALID");
        return calls.signal(id, caller(auth), null, body.get("kind"), body.get("payload"));
    }

    @PostMapping("/web/calls/{id}/connected")
    public Map<String, Object> connected(@PathVariable UUID id, Authentication auth) {
        return calls.connected(id, caller(auth));
    }

    @PostMapping("/web/calls/{id}/end")
    public Map<String, Object> webEnd(@PathVariable UUID id, @RequestBody(required = false) Map<String, String> body,
                                       Authentication auth) {
        return calls.end(id, caller(auth), null, body == null ? "HANGUP" : body.get("reason"));
    }

    @GetMapping("/device/events")
    public Map<String, Object> deviceEvents(@RequestParam(defaultValue = "0") int since, HttpServletRequest req) {
        return calls.deviceEvents(device(req, ""), since);
    }

    @PostMapping("/device/calls/{id}/accept")
    public Map<String, Object> accept(@PathVariable UUID id, @RequestBody String raw, HttpServletRequest req) {
        HmiIntegrationService.Principal principal = device(req, raw);
        if (!body(raw).isEmpty()) throw VoiceCallService.reject(HttpStatus.BAD_REQUEST, "BODY_INVALID");
        return calls.accept(id, principal);
    }

    @PostMapping("/device/calls/{id}/decline")
    public Map<String, Object> decline(@PathVariable UUID id, @RequestBody String raw, HttpServletRequest req) {
        HmiIntegrationService.Principal principal = device(req, raw);
        if (!body(raw).isEmpty()) throw VoiceCallService.reject(HttpStatus.BAD_REQUEST, "BODY_INVALID");
        return calls.decline(id, principal);
    }

    @PostMapping("/device/calls/{id}/signal")
    public Map<String, Object> deviceSignal(@PathVariable UUID id, @RequestBody String raw, HttpServletRequest req) {
        HmiIntegrationService.Principal principal = device(req, raw);
        Map<String, String> data = body(raw);
        if (!data.keySet().equals(java.util.Set.of("kind", "payload")))
            throw VoiceCallService.reject(HttpStatus.BAD_REQUEST, "BODY_INVALID");
        return calls.signal(id, null, principal, data.get("kind"), data.get("payload"));
    }

    @PostMapping("/device/calls/{id}/end")
    public Map<String, Object> deviceEnd(@PathVariable UUID id, @RequestBody String raw, HttpServletRequest req) {
        HmiIntegrationService.Principal principal = device(req, raw);
        Map<String, String> data = body(raw);
        if (!data.keySet().equals(java.util.Set.of("reason")))
            throw VoiceCallService.reject(HttpStatus.BAD_REQUEST, "BODY_INVALID");
        return calls.end(id, null, principal, data.get("reason"));
    }
}

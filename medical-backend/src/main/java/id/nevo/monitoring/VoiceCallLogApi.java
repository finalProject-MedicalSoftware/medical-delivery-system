package id.nevo.monitoring;

import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/** Read-only metadata remains available when voice calling is disabled. */
@RestController
@RequestMapping("/api/v1/voice/logs")
public class VoiceCallLogApi {
    private final VoiceCallService calls;

    public VoiceCallLogApi(VoiceCallService calls) { this.calls = calls; }

    @GetMapping
    public List<Map<String, Object>> logs(@RequestParam(defaultValue = "100") int limit, Authentication auth) {
        if (auth == null || auth.getAuthorities().stream().noneMatch(a ->
                "ROLE_PERAWAT".equals(a.getAuthority()) || "ROLE_OPERATOR".equals(a.getAuthority())))
            throw VoiceCallService.reject(HttpStatus.FORBIDDEN, "CALL_LOG_FORBIDDEN");
        return calls.logs(limit);
    }
}

package id.nevo.monitoring;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/integrations/simrs/webhooks")
public class SimrsWebhookReconciliationApi {
    private final WebhookSimrsController receiver;

    public SimrsWebhookReconciliationApi(WebhookSimrsController receiver) { this.receiver = receiver; }

    @GetMapping("/pending")
    public List<Map<String, Object>> pending(@RequestParam(defaultValue = "100") int limit) {
        return receiver.pendingProjections(limit);
    }

    @PostMapping("/{eventId}/replay")
    public Map<String, Object> replay(@PathVariable UUID eventId, Authentication actor) {
        String state = receiver.replayProjection(eventId, actor.getName());
        return Map.of("eventId", eventId, "projectionStatus", state);
    }
}

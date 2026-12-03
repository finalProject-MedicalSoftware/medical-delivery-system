package id.nevo.monitoring;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/** Operator-facing reconciliation. Authorization is enforced by SecurityConfiguration. */
@RestController
@RequestMapping("/api/v1/integrations/simrs/outbox")
public class SimrsSyncApi {
    private final SimrsOutboundSyncService sync;

    public SimrsSyncApi(SimrsOutboundSyncService sync) { this.sync = sync; }

    @GetMapping
    public List<Map<String, Object>> list(@RequestParam(defaultValue = "100") int limit) {
        return sync.list(limit);
    }

    @PostMapping("/{id}/retry")
    public Map<String, Object> retry(@PathVariable UUID id, Authentication authentication) {
        if (!sync.retry(id, authentication.getName()))
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Hanya sinkronisasi yang memerlukan rekonsiliasi dapat di-retry");
        return Map.of("accepted", true, "syncId", id, "state", "RETRY_PENDING");
    }
}

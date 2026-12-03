package id.nevo.monitoring;

import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1/missions/schedules")
public class ScheduledManifestApi {
    private final ScheduledManifestService service;
    public ScheduledManifestApi(ScheduledManifestService service) { this.service = service; }

    @GetMapping
    public List<Map<String, Object>> list(@RequestParam(defaultValue = "100") int limit) { return service.list(limit); }

    @GetMapping("/{id}")
    public Map<String, Object> detail(@PathVariable UUID id) { return service.detail(id); }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public Map<String, Object> create(@RequestBody ScheduledManifestService.ScheduleRequest body, Authentication actor) {
        return service.create(body, actor.getName());
    }

    @PutMapping("/{id}")
    public Map<String, Object> reschedule(@PathVariable UUID id, @RequestBody RescheduleRequest body,
                                          Authentication actor) {
        return service.reschedule(id, body.scheduledAt(), body.timezone(), body.version(), actor.getName());
    }

    @PostMapping("/{id}/cancel")
    public Map<String, Object> cancel(@PathVariable UUID id, Authentication actor) {
        return service.cancel(id, actor.getName());
    }

    public record RescheduleRequest(String scheduledAt, String timezone, long version) { }
}

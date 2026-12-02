package id.nevo.monitoring;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/** Gateway transport evidence. Never promotes a command to physical execution success. */
@RestController
@RequestMapping("/internal/robot-command-events")
public class RobotCommandTransportEventApi {
    private final JdbcTemplate db;
    private final ObjectMapper json;
    private final String secret;

    public RobotCommandTransportEventApi(JdbcTemplate db, ObjectMapper json,
            @Value("${nevo.internal-publish.secret:}") String secret) {
        this.db = db;
        this.json = json;
        this.secret = secret;
    }

    public record TransportEvent(UUID eventId, UUID commandId, String robotId, String eventType,
                                 String status, String provenance, Long sessionEpoch, String occurredAt) { }

    @PostMapping
    @Transactional
    public Map<String, Object> ingest(@RequestHeader(value = "X-Internal-Secret", required = false) String supplied,
                                      @RequestBody TransportEvent event) {
        if (secret == null || secret.isBlank() || supplied == null ||
                !MessageDigest.isEqual(secret.getBytes(StandardCharsets.UTF_8), supplied.getBytes(StandardCharsets.UTF_8))) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
        }
        if (event == null || event.eventId() == null || event.commandId() == null ||
                event.robotId() == null || event.robotId().isBlank() ||
                !"GATEWAY".equals(event.provenance()) ||
                !("GATEWAY_SENT_UNCONFIRMED".equals(event.eventType()) && "SENT_UNCONFIRMED".equals(event.status()) ||
                  "GATEWAY_REJECTED".equals(event.eventType()) && "REJECTED".equals(event.status()))) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "INVALID_TRANSPORT_EVENT");
        }
        if (event.occurredAt() != null) {
            try { Instant.parse(event.occurredAt()); }
            catch (Exception e) { throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "INVALID_OCCURRED_AT"); }
        }
        List<Map<String, Object>> commands = db.queryForList(
                "SELECT robot_id,status FROM t_robot_command WHERE command_id=? FOR UPDATE", event.commandId());
        if (commands.isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "UNKNOWN_COMMAND");
        Map<String, Object> command = commands.get(0);
        if (!Objects.equals(command.get("robot_id"), event.robotId()))
            throw new ResponseStatusException(HttpStatus.CONFLICT, "ROBOT_MISMATCH");

        try {
            String payload = json.writeValueAsString(event);
            List<String> prior = db.queryForList(
                    "SELECT payload::text FROM t_robot_command_transport_event WHERE event_id=?",
                    String.class, event.eventId());
            if (!prior.isEmpty()) return replay(prior.get(0), payload);
            if ("GATEWAY_SENT_UNCONFIRMED".equals(event.eventType()) &&
                    ("REJECTED".equals(command.get("status")) || "UNKNOWN".equals(command.get("status"))))
                throw new ResponseStatusException(HttpStatus.CONFLICT, "TERMINAL_COMMAND");
            int inserted = db.update("INSERT INTO t_robot_command_transport_event(event_id,command_id,robot_id,event_type,payload) " +
                    "VALUES (?,?,?,?,?::jsonb) ON CONFLICT(event_id) DO NOTHING",
                    event.eventId(), event.commandId(), event.robotId(), event.eventType(), payload);
            if (inserted == 1) return Map.of("accepted", true, "duplicate", false, "outcome", "TRANSPORT_EVIDENCE_ONLY");
            String existing = db.queryForObject(
                    "SELECT payload::text FROM t_robot_command_transport_event WHERE event_id=?", String.class, event.eventId());
            return replay(existing, payload);
        } catch (ResponseStatusException e) {
            throw e;
        } catch (Exception e) {
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "EVENT_PERSIST_FAILED", e);
        }
    }

    private Map<String, Object> replay(String existing, String payload) throws Exception {
        JsonNode before = json.readTree(existing);
        JsonNode after = json.readTree(payload);
        if (!before.equals(after)) throw new ResponseStatusException(HttpStatus.CONFLICT, "EVENT_ID_CONFLICT");
        return Map.of("accepted", true, "duplicate", true, "outcome", "TRANSPORT_EVIDENCE_ONLY");
    }
}

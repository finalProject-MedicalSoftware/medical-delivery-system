package id.nevo.monitoring;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.Set;

/**
 * Receiver untuk webhook keluaran SIMRS Dummy.
 * Kontrak: POST /webhooks/simrs dengan header x-simrs-token dan body Envelope outbox (V1).
 * Dedupe via eventId (UNIQUE constraint). Idempotent — duplikat langsung OK agar relay tidak retry forever.
 */
@RestController
@RequestMapping("/webhooks")
public class WebhookSimrsController {

    private static final Logger log = LoggerFactory.getLogger(WebhookSimrsController.class);
    private static final Set<String> TYPES = Set.of("DELIVERY_CREATED", "DELIVERY_STATUS_CHANGED",
            "DELIVERY_ARRIVED", "HANDOVER_CONFIRMED", "DELIVERY_CANCELLED");

    private final JdbcTemplate db;
    private final String webhookToken;

    public WebhookSimrsController(JdbcTemplate db, SimrsProperties props) {
        this.db = db;
        this.webhookToken = props.getWebhookToken();
    }

    @PostMapping("/simrs")
    @Transactional
    public ResponseEntity<Map<String, Object>> receive(
            @RequestHeader("x-simrs-token") String token,
            @RequestBody Map<String, Object> payload) {

        // Validasi token
        if (webhookToken == null || webhookToken.isBlank() || !webhookToken.equals(token)) {
            log.warn("[webhook-simrs] token salah atau tidak tersedia");
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(Map.of("error", "invalid token"));
        }

        // Pars envelope
        if (payload == null) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "payload wajib ada");
        Object eventId = payload.get("eventId");
        Object idempotencyKey = payload.get("idempotencyKey");
        Object type = payload.get("type");
        Object occurredAt = payload.get("occurredAt");
        Object requestCode = payload.get("requestCode");
        Object data = payload.get("data");

        if (eventId == null || !isValidUuid(String.valueOf(eventId))) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "eventId wajib UUID");
        }
        if (!(payload.get("v") instanceof Number version) || version.doubleValue() != 1.0 ||
                !(type instanceof String eventType) || !TYPES.contains(eventType) ||
                !(requestCode instanceof String code) || code.isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "envelope SIMRS v1 tidak valid");
        }

        java.time.OffsetDateTime parsedOccurredAt;
        try {
            parsedOccurredAt = occurredAt == null ? null : java.time.OffsetDateTime.parse(String.valueOf(occurredAt));
        } catch (Exception e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "occurredAt tidak valid");
        }
        try {
            // Unique event_id serializes concurrent replay without changing the original payload.
            ObjectMapper mapper = new ObjectMapper();
            String payloadJson = mapper.writeValueAsString(payload);
            int inserted = db.update(
                    "INSERT INTO h_webhook_simrs_event (event_id, idempotency_key, type, occurred_at, request_code, payload, received_at) VALUES (?, ?, ?, ?, ?, CAST(? AS jsonb), now()) ON CONFLICT DO NOTHING",
                    UUID.fromString(String.valueOf(eventId)),
                    idempotencyKey != null ? String.valueOf(idempotencyKey) : null,
                    String.valueOf(type),
                    parsedOccurredAt,
                    requestCode != null ? String.valueOf(requestCode) : null,
                    payloadJson
            );
            if (inserted == 1) {
                log.info("[webhook-simrs] event baru diterima id={}", eventId);
                if ("HANDOVER_CONFIRMED".equals(String.valueOf(type))) {
                    String projection = projectMockHandoff(UUID.fromString(String.valueOf(eventId)),
                            requestCode, data, parsedOccurredAt);
                    db.update("UPDATE h_webhook_simrs_event SET projection_status=?,projection_attempts=1," +
                            "projection_updated_at=now() WHERE event_id=?", projection, UUID.fromString(String.valueOf(eventId)));
                    return ResponseEntity.ok(Map.of("accepted", true, "eventId", eventId,
                            "mockHandoffProjection", projection));
                }
                db.update("UPDATE h_webhook_simrs_event SET projection_status='IGNORED'," +
                        "projection_updated_at=now() WHERE event_id=?", UUID.fromString(String.valueOf(eventId)));
                return ResponseEntity.ok(Map.of("accepted", true, "eventId", eventId));
            }
            String original = db.queryForObject("SELECT payload::text FROM h_webhook_simrs_event WHERE event_id=?",
                    String.class, UUID.fromString(String.valueOf(eventId)));
            if (original == null) return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of(
                    "accepted", false, "error", "IDEMPOTENCY_KEY_CONFLICT", "eventId", eventId));
            JsonNode previous = mapper.readTree(original);
            JsonNode incoming = mapper.readTree(payloadJson);
            if (previous.equals(incoming)) {
                String state = db.queryForObject("SELECT projection_status FROM h_webhook_simrs_event WHERE event_id=?",
                        String.class, UUID.fromString(String.valueOf(eventId)));
                return ResponseEntity.ok(Map.of("accepted", false, "duplicate", true, "eventId", eventId,
                        "mockHandoffProjection", state == null ? "PENDING_RECONCILIATION" : state));
            }
            return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("accepted", false,
                    "error", "EVENT_ID_CONFLICT", "eventId", eventId));
        } catch (org.springframework.dao.DataIntegrityViolationException e) {
            // A database constraint error requires transaction rollback.
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Webhook constraint violation");
        } catch (ResponseStatusException e) {
            throw e;
        } catch (Exception e) {
            log.error("[webhook-simrs] gagal simpan", e);
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "gagal simpan event");
        }
    }

    private String projectMockHandoff(UUID eventId, Object requestCode, Object data,
                                       java.time.OffsetDateTime occurredAt) {
        if (!(requestCode instanceof String code) || code.isBlank() ||
                !(data instanceof Map<?, ?> values) || occurredAt == null ||
                !(values.get("patientMrn") instanceof String mrn) || mrn.isBlank() ||
                !(values.get("roomCode") instanceof String roomCode) || roomCode.isBlank() ||
                !(values.get("bedId") instanceof String bedId) || bedId.isBlank() ||
                !(values.get("compartmentNo") instanceof Number compartment) ||
                !(values.get("method") instanceof String method) ||
                compartment.intValue() < 0 || compartment.doubleValue() != compartment.intValue()) {
            return "PENDING_RECONCILIATION";
        }
        List<Map<String, Object>> candidates = db.queryForList(
                "SELECT m.id, m.request_code, m.patient_mrn, m.room_code, m.bed_id, " +
                        "m.status::text AS navigation_status, m.simulated, m.updated_at, dc.compartment_no " +
                        "FROM t_mission m JOIN t_delivery_compartment dc ON dc.mission_id=m.id " +
                        "JOIN t_mission_delivery_request mr ON mr.mission_id=m.id " +
                        "WHERE mr.request_code=? AND m.patient_mrn=? AND m.room_code=? AND m.bed_id=? " +
                        "AND dc.compartment_no=? FOR UPDATE OF m",
                code, mrn, roomCode, bedId, compartment.intValue());
        if (candidates.size() != 1) return "PENDING_RECONCILIATION";
        Map<String, Object> row = candidates.get(0);
        Object timestamp = row.get("updated_at");
        Instant navigationUpdatedAt = timestamp instanceof java.sql.Timestamp time ? time.toInstant() : null;
        var expected = new MissionHandoffCorrelation.Expected((UUID) row.get("id"),
                code, (String) row.get("patient_mrn"),
                (String) row.get("room_code"), (String) row.get("bed_id"),
                ((Number) row.get("compartment_no")).intValue(),
                Boolean.TRUE.equals(row.get("simulated")), (String) row.get("navigation_status"),
                navigationUpdatedAt);
        var evidence = new MissionHandoffCorrelation.Evidence(eventId, code, mrn, roomCode,
                bedId, compartment.intValue(), method, occurredAt.toInstant());
        if (!MissionHandoffCorrelation.matches(expected, evidence)) return "PENDING_RECONCILIATION";
        int recorded = db.update(
                "INSERT INTO h_mission_mock_handoff_evidence(event_id,mission_id,request_code,observed_at) " +
                        "VALUES (?,?,?,?) ON CONFLICT DO NOTHING",
                eventId, expected.missionId(), code, occurredAt);
        return recorded == 1 ? "MOCK_CONFIRMED" : "ALREADY_RECORDED";
    }

    public List<Map<String, Object>> pendingProjections(int limit) {
        return db.queryForList("SELECT event_id,request_code,type,received_at,projection_status," +
                "projection_attempts,projection_updated_at FROM h_webhook_simrs_event " +
                "WHERE projection_status='PENDING_RECONCILIATION' ORDER BY received_at,id LIMIT ?",
                Math.max(1, Math.min(limit, 200)));
    }

    @Transactional
    public String replayProjection(UUID eventId, String actor) {
        List<Map<String, Object>> rows = db.queryForList("SELECT payload::text AS payload,projection_status " +
                "FROM h_webhook_simrs_event WHERE event_id=? FOR UPDATE", eventId);
        if (rows.isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Event SIMRS tidak ditemukan");
        if (!"PENDING_RECONCILIATION".equals(rows.get(0).get("projection_status")))
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Projection tidak dalam status pending");
        try {
            JsonNode payload = new ObjectMapper().readTree((String) rows.get(0).get("payload"));
            if (payload.path("v").asInt() != 1 || !"HANDOVER_CONFIRMED".equals(payload.path("type").asText()))
                throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, "Event bukan handoff v1");
            Map<String, Object> data = new ObjectMapper().convertValue(payload.path("data"), Map.class);
            String projected = projectMockHandoff(eventId, payload.path("requestCode").asText(), data,
                    java.time.OffsetDateTime.parse(payload.path("occurredAt").asText()));
            db.update("UPDATE h_webhook_simrs_event SET projection_status=?,projection_attempts=projection_attempts+1," +
                    "projection_updated_at=now() WHERE event_id=?", projected, eventId);
            db.update("INSERT INTO h_simrs_sync_action(actor,action) VALUES (?,'WEBHOOK_REPLAY')", actor);
            return projected;
        } catch (ResponseStatusException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, "Payload webhook tidak sesuai kontrak");
        }
    }

    @GetMapping("/simrs/health")
    public Map<String, Object> health() {
        return Map.of(
                "status", "ok",
                "configured", webhookToken != null && !webhookToken.isBlank()
        );
    }

    private boolean isValidUuid(String s) {
        try {
            UUID.fromString(s);
            return true;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }
}

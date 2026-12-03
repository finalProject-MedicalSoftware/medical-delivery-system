package id.nevo.monitoring;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/** Durable simulator-only manifest intent. A due time never grants robot movement. */
@Service
public class ScheduledManifestService {
    private final JdbcTemplate db;
    private final MissionPlanningService planner;
    private final AccessAuditService audit;
    private final ObjectMapper json;
    private final TransactionTemplate transactions;

    public ScheduledManifestService(JdbcTemplate db, MissionPlanningService planner,
                                    AccessAuditService audit, ObjectMapper json,
                                    PlatformTransactionManager manager) {
        this.db = db; this.planner = planner; this.audit = audit; this.json = json;
        this.transactions = new TransactionTemplate(manager);
    }

    public record ScheduleRequest(MissionPlanningService.ManifestRequest manifest, String scheduledAt, String timezone) { }

    public Map<String, Object> create(ScheduleRequest request, String actor) {
        requireFarmasi(actor);
        if (request == null || request.manifest() == null || request.manifest().requestId() == null)
            throw bad("Manifest dan requestId wajib diisi");
        Instant due = due(request.scheduledAt(), request.timezone());
        planner.validateForSchedule(request.manifest());
        String fingerprint = MissionPlanningService.fingerprint(request.manifest());
        String payload = encode(request.manifest());
        UUID id = UUID.randomUUID();
        return transactions.execute(status -> {
            db.query("SELECT pg_advisory_xact_lock(hashtext(?))", (rs, n) -> 0,
                    request.manifest().requestId().toString());
            Integer existingMission = db.queryForObject("SELECT count(*) FROM t_manifest_request WHERE request_id=?",
                    Integer.class, request.manifest().requestId());
            if (existingMission != null && existingMission > 0) throw conflict("requestId sudah digunakan untuk manifest langsung");
            int inserted = db.update("INSERT INTO t_scheduled_manifest" +
                    "(id,request_id,payload_fingerprint,manifest_payload,robot_id,created_by,scheduled_at,timezone,state) " +
                    "VALUES (?,?,?,CAST(? AS jsonb),?,?,?,?,'SCHEDULED') ON CONFLICT (request_id) DO NOTHING",
                    id, request.manifest().requestId(), fingerprint, payload, request.manifest().robotId(), actor,
                    Timestamp.from(due), request.timezone());
            if (inserted == 0) {
                Map<String, Object> old = byRequestId(request.manifest().requestId());
                if (!Objects.equals(old.get("payload_fingerprint"), fingerprint) ||
                        !Objects.equals(((Timestamp) old.get("scheduled_at")).toInstant(), due) ||
                        !Objects.equals(old.get("timezone"), request.timezone()))
                    throw conflict("requestId sudah digunakan untuk jadwal berbeda");
                return view(old);
            }
            audit.record(actor, "SCHEDULE_CREATE", "SCHEDULE", id.toString(), "ACCEPTED");
            return detail(id);
        });
    }

    public List<Map<String, Object>> list(int limit) {
        return db.queryForList("SELECT id,request_id,robot_id,created_by,scheduled_at,timezone,state,version," +
                        "manifest_id,last_error_code,activation_attempts,last_attempt_at,created_at FROM t_scheduled_manifest " +
                        "ORDER BY created_at DESC,id DESC LIMIT ?", Math.max(1, Math.min(limit, 200)));
    }

    public Map<String, Object> detail(UUID id) { return view(byId(id)); }

    public Map<String, Object> reschedule(UUID id, String scheduledAt, String timezone, long expectedVersion, String actor) {
        requireFarmasi(actor);
        Instant due = due(scheduledAt, timezone);
        return transactions.execute(status -> {
            Map<String, Object> row = byId(id);
            if (!List.of("SCHEDULED", "VALIDATION_HOLD").contains(row.get("state")))
                throw conflict("Jadwal sudah dalam proses aktivasi");
            if (((Number) row.get("version")).longValue() != expectedVersion) throw conflict("Versi jadwal berubah");
            MissionPlanningService.ManifestRequest manifest = decode(row.get("manifest_payload"));
            planner.validateForSchedule(manifest);
            int updated = db.update("UPDATE t_scheduled_manifest SET scheduled_at=?,timezone=?,state='SCHEDULED'," +
                            "last_error_code=NULL,version=version+1,updated_at=now() " +
                            "WHERE id=? AND version=? AND state IN ('SCHEDULED','VALIDATION_HOLD')",
                    Timestamp.from(due), timezone, id, expectedVersion);
            if (updated != 1) throw conflict("Jadwal berubah secara bersamaan");
            audit.record(actor, "SCHEDULE_RESCHEDULE", "SCHEDULE", id.toString(), "ACCEPTED");
            return detail(id);
        });
    }

    public Map<String, Object> cancel(UUID id, String actor) {
        requireFarmasi(actor);
        return transactions.execute(status -> {
            int updated = db.update("UPDATE t_scheduled_manifest SET state='CANCELLED',version=version+1," +
                    "lease_until=NULL,updated_at=now() WHERE id=? AND state IN ('SCHEDULED','VALIDATION_HOLD')", id);
            if (updated != 1) throw conflict("Jadwal sudah diproses; gunakan pembatalan misi yang berlaku");
            audit.record(actor, "SCHEDULE_CANCEL", "SCHEDULE", id.toString(), "ACCEPTED");
            return detail(id);
        });
    }

    /** Retry a committed intent after restart; requestId dedupes a crash after dispatch. */
    @Scheduled(fixedDelay = 5000)
    public void activateDue() {
        Map<String, Object> claimed;
        UUID leaseOwner = UUID.randomUUID();
        try {
            claimed = transactions.execute(status -> {
                var rows = db.queryForList("WITH due AS (SELECT id FROM t_scheduled_manifest " +
                        "WHERE scheduled_at<=now() AND (state='SCHEDULED' OR " +
                        "(state='ACTIVATION_PENDING' AND lease_until<now())) " +
                        "ORDER BY scheduled_at,id FOR UPDATE SKIP LOCKED LIMIT 1) " +
                        "UPDATE t_scheduled_manifest s SET state='ACTIVATION_PENDING'," +
                        "lease_until=now()+interval '5 minutes',lease_owner=?,activation_attempts=activation_attempts+1," +
                        "last_attempt_at=now(),updated_at=now() FROM due WHERE s.id=due.id " +
                        "RETURNING s.id,s.created_by,s.manifest_payload::text AS manifest_payload", leaseOwner);
                return rows.isEmpty() ? null : rows.get(0);
            });
        } catch (RuntimeException unavailable) { return; }
        if (claimed == null) return;
        UUID id = (UUID) claimed.get("id");
        String actor = (String) claimed.get("created_by");
        try {
            requireFarmasi(actor);
            MissionPlanningService.ManifestRequest manifest = decode(claimed.get("manifest_payload"));
            planner.validateForSchedule(manifest);
            Map<String, Object> outcome = planner.dispatchScheduled(manifest, actor, id, leaseOwner);
            int updated = db.update("UPDATE t_scheduled_manifest SET state='QUEUED',manifest_id=?,lease_until=NULL," +
                            "lease_owner=NULL,last_error_code=NULL,updated_at=now() WHERE id=? " +
                            "AND state='ACTIVATION_PENDING' AND lease_owner=?",
                    outcome.get("manifestId"), id, leaseOwner);
            if (updated == 1) audit.record(actor, "SCHEDULE_ACTIVATE", "SCHEDULE", id.toString(), "ACCEPTED");
        } catch (RuntimeException rejected) {
            // A failed lookup, changed patient/bed/request, unavailable robot or revoked
            // actor always holds the intent for manual FARMASI review.
            try {
                var committed = db.queryForList("SELECT manifest_id FROM t_manifest_request WHERE request_id=" +
                        "(SELECT request_id FROM t_scheduled_manifest WHERE id=?)", id);
                if (!committed.isEmpty()) {
                    db.update("UPDATE t_scheduled_manifest SET state='QUEUED',manifest_id=?,lease_until=NULL," +
                                    "lease_owner=NULL,last_error_code=NULL,updated_at=now() WHERE id=? " +
                                    "AND state='ACTIVATION_PENDING' AND lease_owner=?",
                            committed.get(0).get("manifest_id"), id, leaseOwner);
                } else {
                    int updated = db.update("UPDATE t_scheduled_manifest SET state='VALIDATION_HOLD',lease_until=NULL," +
                                    "lease_owner=NULL,last_error_code=?,updated_at=now() WHERE id=? " +
                                    "AND state='ACTIVATION_PENDING' AND lease_owner=?",
                            rejected instanceof ResponseStatusException ? "VALIDATION_FAILED" : "ACTIVATION_UNAVAILABLE", id, leaseOwner);
                    if (updated == 1) audit.record(actor, "SCHEDULE_ACTIVATE", "SCHEDULE", id.toString(), "REJECTED");
                }
            } catch (RuntimeException unavailable) {
                // Keep the lease for restart recovery; never claim an outcome without DB evidence.
            }
        }
    }

    private void requireFarmasi(String actor) {
        Integer count = db.queryForObject("SELECT count(*) FROM m_user WHERE username=? AND active AND role='FARMASI'",
                Integer.class, actor);
        if (count == null || count != 1) throw new ResponseStatusException(HttpStatus.FORBIDDEN,
                "Pembuat jadwal bukan FARMASI aktif");
    }

    private Instant due(String timestamp, String zone) {
        try {
            if (zone == null || zone.isBlank()) throw new IllegalArgumentException();
            ZoneId.of(zone);
            Instant value = Instant.parse(timestamp);
            if (!value.isAfter(Instant.now())) throw new IllegalArgumentException();
            return value;
        } catch (RuntimeException invalid) { throw bad("Tanggal, waktu, atau timezone jadwal tidak valid"); }
    }

    private String encode(MissionPlanningService.ManifestRequest manifest) {
        try { return json.writeValueAsString(manifest); }
        catch (Exception invalid) { throw bad("Manifest tidak dapat disimpan"); }
    }

    private MissionPlanningService.ManifestRequest decode(Object payload) {
        try { return json.readValue(String.valueOf(payload), MissionPlanningService.ManifestRequest.class); }
        catch (Exception invalid) { throw conflict("Snapshot jadwal tidak valid"); }
    }

    private Map<String, Object> byId(UUID id) {
        var rows = db.queryForList("SELECT id,request_id,payload_fingerprint,manifest_payload::text AS manifest_payload," +
                "robot_id,created_by,scheduled_at,timezone,state,version,manifest_id,last_error_code," +
                "activation_attempts,last_attempt_at,created_at FROM t_scheduled_manifest WHERE id=?", id);
        if (rows.isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Jadwal tidak ditemukan");
        return rows.get(0);
    }

    private Map<String, Object> byRequestId(UUID id) {
        var rows = db.queryForList("SELECT id,request_id,payload_fingerprint,manifest_payload::text AS manifest_payload," +
                "robot_id,created_by,scheduled_at,timezone,state,version,manifest_id,last_error_code," +
                "activation_attempts,last_attempt_at,created_at FROM t_scheduled_manifest WHERE request_id=?", id);
        if (rows.isEmpty()) throw conflict("Jadwal requestId tidak konsisten");
        return rows.get(0);
    }

    private Map<String, Object> view(Map<String, Object> row) {
        var result = new java.util.LinkedHashMap<>(row);
        result.remove("manifest_payload");
        result.remove("payload_fingerprint");
        return result;
    }

    private static ResponseStatusException bad(String message) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, message);
    }
    private static ResponseStatusException conflict(String message) {
        return new ResponseStatusException(HttpStatus.CONFLICT, message);
    }
}

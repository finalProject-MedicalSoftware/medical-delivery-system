package id.nevo.monitoring;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.*;

/**
 * Hasil interaksi pasien di tablet (frame HMI_REPORT lewat gateway). Laporan yang sama dikirim beberapa kali
 * dengan revisi naik; revisi lama diabaikan. Tidak mengubah status misi maupun SIMRS.
 */
@RestController
@RequestMapping("/api/v1/hmi-reports")
public class HmiReportApi {
    private static final Set<String> OUTCOMES = Set.of("IN_PROGRESS", "IDENTITY_BLOCKED", "HANDED_OVER", "NOT_COLLECTED", "ABORTED");
    private static final Set<String> PICKUP_METHODS = Set.of("NURSE_MANUAL", "WRISTBAND_RESCAN", "NURSE_SKIP", "AUTO_NO_RESPONSE");
    private static final Set<String> IDENTITY_METHODS = Set.of("camera", "keyboard", "nurse_override", "not_required");

    private final JdbcTemplate db;

    public HmiReportApi(JdbcTemplate db) { this.db = db; }

    /** Dipanggil RobotEventApi setelah rahasia internal diperiksa. stored=false = penolakan tetap, tidak perlu dikirim ulang. */
    Map<String, Object> store(Map<String, Object> d) {
        UUID missionId;
        Timestamp arrived, presented, finished;
        try {
            missionId = UUID.fromString(Objects.toString(d.get("missionId"), ""));
            arrived = time(d.get("arrivedAt"));
            presented = time(d.get("presentDoneAt"));
            finished = time(d.get("finishedAt"));
        } catch (IllegalArgumentException | DateTimeParseException ex) {
            return rejected("INVALID_REPORT");
        }
        Map<?, ?> identity = d.get("identity") instanceof Map<?, ?> m ? m : Map.of();
        Map<?, ?> teachBack = d.get("teachBack") instanceof Map<?, ?> m ? m : Map.of();
        String outcome = Objects.toString(d.get("outcome"), "");
        String pickup = allowed(d.get("pickupMethod"), PICKUP_METHODS);
        if (!OUTCOMES.contains(outcome)) return rejected("INVALID_REPORT");
        String robotId = Objects.toString(d.get("robot_id"), "");
        List<String> owner = db.queryForList("SELECT robot_id FROM t_mission WHERE id=?", String.class, missionId);
        if (owner.isEmpty()) return rejected("MISSION_NOT_FOUND");
        if (!robotId.equals(owner.get(0))) return rejected("ROBOT_MISMATCH");
        db.update("INSERT INTO h_hmi_report(mission_id,robot_id,revision,is_final,outcome,arrived_at,present_done_at,finished_at," +
                        "pickup_method,identity_required,identity_verified,identity_method,identity_mismatches,allergy_shown,replays," +
                        "nurse_called,teachback_asked,teachback_correct,schedule_qr_shown) " +
                        "VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?) " +
                        "ON CONFLICT (mission_id) DO UPDATE SET revision=EXCLUDED.revision,is_final=EXCLUDED.is_final,outcome=EXCLUDED.outcome," +
                        "arrived_at=EXCLUDED.arrived_at,present_done_at=EXCLUDED.present_done_at,finished_at=EXCLUDED.finished_at," +
                        "pickup_method=EXCLUDED.pickup_method,identity_required=EXCLUDED.identity_required," +
                        "identity_verified=EXCLUDED.identity_verified,identity_method=EXCLUDED.identity_method," +
                        "identity_mismatches=EXCLUDED.identity_mismatches,allergy_shown=EXCLUDED.allergy_shown,replays=EXCLUDED.replays," +
                        "nurse_called=EXCLUDED.nurse_called,teachback_asked=EXCLUDED.teachback_asked," +
                        "teachback_correct=EXCLUDED.teachback_correct,schedule_qr_shown=EXCLUDED.schedule_qr_shown,updated_at=now() " +
                        "WHERE h_hmi_report.revision < EXCLUDED.revision",
                missionId, robotId, count(d.get("revision")), yes(d.get("final")), outcome, arrived, presented, finished, pickup,
                yes(identity.get("required")), yes(identity.get("verified")), allowed(identity.get("method"), IDENTITY_METHODS),
                count(identity.get("mismatches")), yes(d.get("allergyShown")), count(d.get("replays")), yes(d.get("doctorCalled")),
                yes(teachBack.get("asked")), teachBack.get("correct") instanceof Boolean b ? b : null, yes(d.get("scheduleQrShown")));
        return Map.of("handled", true, "stored", true);
    }

    @GetMapping
    public List<Map<String, Object>> list(@RequestParam(defaultValue = "100") int limit) {
        return db.queryForList("SELECT r.mission_id AS \"missionId\", r.robot_id AS \"robotId\", m.room_code AS \"roomCode\", " +
                "m.manifest_sequence AS \"sequence\", m.simulated, r.is_final AS \"final\", r.outcome, " +
                "r.arrived_at AS \"arrivedAt\", r.present_done_at AS \"presentDoneAt\", r.finished_at AS \"finishedAt\", " +
                "r.pickup_method AS \"pickupMethod\", r.identity_required AS \"identityRequired\", " +
                "r.identity_verified AS \"identityVerified\", r.identity_method AS \"identityMethod\", " +
                "r.identity_mismatches AS \"identityMismatches\", r.allergy_shown AS \"allergyShown\", r.replays, " +
                "r.nurse_called AS \"nurseCalled\", r.teachback_asked AS \"teachbackAsked\", " +
                "r.teachback_correct AS \"teachbackCorrect\", r.schedule_qr_shown AS \"scheduleQrShown\", " +
                "r.created_at AS \"createdAt\" FROM h_hmi_report r JOIN t_mission m ON m.id=r.mission_id " +
                "ORDER BY r.created_at DESC LIMIT ?", Math.max(1, Math.min(limit, 1000)));
    }

    private static Map<String, Object> rejected(String reason) {
        return Map.of("handled", true, "stored", false, "reason", reason);
    }

    private static Timestamp time(Object v) { return v == null ? null : Timestamp.from(Instant.parse(v.toString())); }
    private static boolean yes(Object v) { return Boolean.TRUE.equals(v); }
    private static int count(Object v) { return v instanceof Number n ? Math.max(0, Math.min(n.intValue(), 1000)) : 0; }
    private static String allowed(Object v, Set<String> values) { return v instanceof String s && values.contains(s) ? s : null; }
}

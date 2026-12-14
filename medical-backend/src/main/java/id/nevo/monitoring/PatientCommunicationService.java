package id.nevo.monitoring;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.sql.Timestamp;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Durable patient intent. It never creates a call or changes a mission. */
@Service
public class PatientCommunicationService {
    private final JdbcTemplate db;
    private final boolean enabled;
    private final boolean syntheticEnabled;
    private final boolean hmiEnabled;
    private final String robotMode;
    private final SimulatorVoiceIdentityService simulatorIdentity;

    @Autowired
    public PatientCommunicationService(JdbcTemplate db, SimulatorVoiceIdentityService simulatorIdentity,
            @Value("${nevo.voice.enabled:false}") boolean enabled,
            @Value("${nevo.voice.synthetic-enabled:false}") boolean syntheticEnabled,
            @Value("${nevo.hmi.integration-enabled:false}") boolean hmiEnabled,
            @Value("${nevo.robot.mode:sim}") String robotMode) {
        this.db = db;
        this.enabled = enabled;
        this.syntheticEnabled = syntheticEnabled;
        this.hmiEnabled = hmiEnabled;
        this.robotMode = robotMode;
        this.simulatorIdentity = simulatorIdentity;
    }

    /** Package-private constructor retained for isolated service unit tests. */
    PatientCommunicationService(JdbcTemplate db, boolean enabled, boolean syntheticEnabled,
                                boolean hmiEnabled, String robotMode) {
        this(db, null, enabled, syntheticEnabled, hmiEnabled, robotMode);
    }

    private static ResponseStatusException reject(HttpStatus status, String reason) {
        return new ResponseStatusException(status, reason);
    }

    private void requireSynthetic() {
        if (!enabled || !syntheticEnabled || !hmiEnabled || !"sim".equalsIgnoreCase(robotMode))
            throw reject(HttpStatus.SERVICE_UNAVAILABLE, "PATIENT_COMMUNICATION_DISABLED");
    }

    @Transactional
    public Map<String, Object> request(HmiIntegrationService.Principal device, UUID requestId) {
        requireSynthetic();
        String robotId = device.robotId();
        if (simulatorIdentity != null) simulatorIdentity.current(robotId);
        // Serialize gestures for the same robot even across backend instances.
        List<String> robot = db.queryForList(
                "SELECT robot_id FROM m_robot WHERE robot_id=? AND registration_status IN ('DRAFT','PENDING_VERIFICATION') FOR UPDATE",
                String.class, robotId);
        if (robot.size() != 1) throw reject(HttpStatus.CONFLICT, "SIMULATOR_REGISTRY_INELIGIBLE");
        expireRobot(robotId);
        List<Map<String, Object>> same = db.queryForList(
                "SELECT request_id,robot_id,device_id,state,created_at,expires_at FROM h_patient_communication_request WHERE request_id=?",
                requestId);
        if (!same.isEmpty()) {
            if (!device.deviceId().equals(same.get(0).get("device_id")) ||
                    !robotId.equals(same.get(0).get("robot_id")))
                throw reject(HttpStatus.CONFLICT, "REQUEST_ID_IN_USE");
            return view(same.get(0), true);
        }
        List<Map<String, Object>> stops = db.queryForList(
                "SELECT m.id FROM t_mission m WHERE m.robot_id=? AND m.manifest_id IS NOT NULL " +
                "AND m.simulated=true AND m.status='SUCCEEDED' AND m.updated_at>now()-interval '10 minutes' " +
                "AND NOT EXISTS (SELECT 1 FROM t_mission newer WHERE newer.manifest_id=m.manifest_id " +
                "AND newer.manifest_sequence>m.manifest_sequence AND newer.status IN ('EXECUTING','SUCCEEDED')) " +
                "ORDER BY m.updated_at DESC LIMIT 2", robotId);
        if (stops.size() != 1) throw reject(HttpStatus.CONFLICT, "STOP_NOT_VERIFIABLE");
        Integer activeCalls = db.queryForObject(
                "SELECT count(*) FROM h_voice_call WHERE robot_id=? AND state IN ('REQUESTED','CONNECTING','CONNECTED')",
                Integer.class, robotId);
        if (activeCalls != null && activeCalls > 0) throw reject(HttpStatus.CONFLICT, "ROBOT_BUSY");
        List<Map<String, Object>> pending = db.queryForList(
                "SELECT request_id,robot_id,device_id,state,created_at,expires_at " +
                "FROM h_patient_communication_request WHERE robot_id=? AND state='PENDING'", robotId);
        if (!pending.isEmpty()) return view(pending.get(0), true);
        Integer recent = db.queryForObject(
                "SELECT count(*) FROM h_patient_communication_request WHERE robot_id=? AND created_at>now()-interval '30 seconds'",
                Integer.class, robotId);
        if (recent != null && recent > 0) throw reject(HttpStatus.TOO_MANY_REQUESTS, "PATIENT_REQUEST_COOLDOWN");
        try {
            db.update("INSERT INTO h_patient_communication_request" +
                            "(request_id,robot_id,device_id,stop_mission_id,state,expires_at) " +
                            "VALUES (?,?,?,?,'PENDING',now()+interval '2 minutes')",
                    requestId, robotId, device.deviceId(), stops.get(0).get("id"));
        } catch (DataIntegrityViolationException ex) {
            throw reject(HttpStatus.CONFLICT, "PATIENT_REQUEST_CONFLICT");
        }
        return view(db.queryForMap("SELECT request_id,robot_id,device_id,state,created_at,expires_at " +
                "FROM h_patient_communication_request WHERE request_id=?", requestId), false);
    }

    public List<Map<String, Object>> pending(int limit) {
        requireSynthetic();
        return db.queryForList("SELECT request_id,robot_id,device_id,state,created_at,expires_at " +
                        "FROM h_patient_communication_request WHERE state='PENDING' AND expires_at>now() " +
                        "ORDER BY created_at DESC LIMIT ?", Math.max(1, Math.min(limit, 50)))
                .stream().map(row -> view(row, false)).toList();
    }

    @Transactional
    public Map<String, Object> acknowledge(UUID requestId, String nurse) {
        requireSynthetic();
        int updated = db.update("UPDATE h_patient_communication_request SET state='ACKNOWLEDGED'," +
                        "acknowledged_at=now(),acknowledged_by=? " +
                        "WHERE request_id=? AND state='PENDING' AND expires_at>now()", nurse, requestId);
        List<Map<String, Object>> rows = db.queryForList(
                "SELECT request_id,robot_id,device_id,state,created_at,expires_at,acknowledged_by " +
                "FROM h_patient_communication_request WHERE request_id=?", requestId);
        if (rows.isEmpty()) throw reject(HttpStatus.NOT_FOUND, "PATIENT_REQUEST_NOT_FOUND");
        Map<String, Object> row = rows.get(0);
        if (updated == 0 && (!"ACKNOWLEDGED".equals(row.get("state")) ||
                !nurse.equals(row.get("acknowledged_by"))))
            throw reject(HttpStatus.CONFLICT, "PATIENT_REQUEST_NOT_PENDING");
        return view(row, false);
    }

    private void expireRobot(String robotId) {
        db.update("UPDATE h_patient_communication_request SET state='EXPIRED' " +
                "WHERE robot_id=? AND state='PENDING' AND expires_at<=now()", robotId);
    }

    @Scheduled(fixedDelay = 10000)
    public void expire() {
        if (!enabled) return;
        db.update("UPDATE h_patient_communication_request SET state='EXPIRED' " +
                "WHERE state='PENDING' AND expires_at<=now()");
    }

    private static Map<String, Object> view(Map<String, Object> row, boolean deduplicated) {
        return Map.of("requestId", row.get("request_id"), "robotId", row.get("robot_id"),
                "state", row.get("state"), "createdAt", ((Timestamp) row.get("created_at")).toInstant(),
                "expiresAt", ((Timestamp) row.get("expires_at")).toInstant(),
                "locationVerified", false, "locationLabel", "Lokasi belum terverifikasi",
                "deduplicated", deduplicated);
    }
}

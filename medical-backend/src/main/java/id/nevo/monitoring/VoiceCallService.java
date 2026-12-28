package id.nevo.monitoring;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * A single-instance, short-lived signaling mailbox. Only call metadata is durable.
 * The feature is off by default. Real-robot calls need a second flag (gateway-enabled): the gateway then
 * carries the same mailbox to the paired tablet, only while the robot stands at a bed.
 */
@Service
public class VoiceCallService {
    private static final List<String> ACTIVE = List.of("REQUESTED", "CONNECTING", "CONNECTED");
    private final JdbcTemplate db;
    private final boolean enabled;
    private final boolean syntheticEnabled;
    private final String robotMode;
    private final SimulatorVoiceIdentityService simulatorIdentity;
    private final boolean gatewayEnabled;
    private final InternalPublisher publisher;
    private final ObjectMapper json = new ObjectMapper();
    private final ConcurrentHashMap<UUID, Mailbox> mailboxes = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, Instant> deviceSeen = new ConcurrentHashMap<>();

    @Autowired
    public VoiceCallService(JdbcTemplate db, SimulatorVoiceIdentityService simulatorIdentity,
                            @Value("${nevo.voice.enabled:false}") boolean enabled,
                            @Value("${nevo.voice.synthetic-enabled:false}") boolean syntheticEnabled,
                            @Value("${nevo.robot.mode:sim}") String robotMode,
                            @Value("${nevo.voice.gateway-enabled:false}") boolean gatewayEnabled,
                            InternalPublisher publisher) {
        this.gatewayEnabled = gatewayEnabled;
        this.publisher = publisher;
        this.db = db;
        this.enabled = enabled;
        this.syntheticEnabled = syntheticEnabled;
        this.robotMode = robotMode;
        this.simulatorIdentity = simulatorIdentity;
    }

    /** Package-private constructor retained for isolated state-machine unit tests. */
    VoiceCallService(JdbcTemplate db, boolean enabled, boolean syntheticEnabled, String robotMode) {
        this(db, null, enabled, syntheticEnabled, robotMode, false, null);
    }

    static ResponseStatusException reject(HttpStatus status, String reason) {
        return new ResponseStatusException(status, reason);
    }

    private void requireEnabled() {
        if (!enabled) throw reject(HttpStatus.SERVICE_UNAVAILABLE, "VOICE_DISABLED");
    }

    private static final class Mailbox {
        final List<Map<String, Object>> events = new ArrayList<>();
        volatile Instant webSeen = Instant.now();
        volatile String gatewayRobot; // terisi = tablet dicapai lewat gateway
        boolean offerSent;
        boolean answerSent;
        int signalCount;
        int sequence;
    }

    private void emit(UUID callId, String code, Map<String, Object> data) {
        Mailbox box = mailboxes.computeIfAbsent(callId, ignored -> new Mailbox());
        synchronized (box) {
            Map<String, Object> event = new LinkedHashMap<>();
            event.put("seq", ++box.sequence);
            event.put("code", code);
            event.put("data", data);
            box.events.add(event);
            if (box.events.size() > 256) box.events.remove(0);
        }
        if (box.gatewayRobot != null) toTablet(box.gatewayRobot, callId, code, data);
    }

    /** Hanya sinyal dari web dan akhir panggilan yang diteruskan; CALL_REQUEST dikirim terperiksa di request(). */
    private void toTablet(String robotId, UUID callId, String code, Map<String, Object> data) {
        Map<String, Object> frame = new LinkedHashMap<>();
        frame.put("robot_id", robotId);
        frame.put("code", code);
        frame.put("call_id", callId.toString());
        if ("CALL_END".equals(code)) frame.put("reason", data.get("reason"));
        else if ("CALL_SIGNAL".equals(code) && "WEB".equals(data.get("from"))) {
            String kind = String.valueOf(data.get("kind")), payload = String.valueOf(data.get("payload"));
            frame.put("kind", kind);
            try {
                frame.put("payload", "ice".equals(kind) ? json.readValue(payload, Map.class) : Map.of("type", kind, "sdp", payload));
            } catch (JsonProcessingException ex) {
                return; // kandidat rusak diabaikan; kandidat lain tetap dipakai
            }
        } else return;
        publisher.publishHmiCall(frame);
    }

    /** Frame CALL_* dari tablet terpasang (gateway sudah memeriksa token perangkatnya). */
    public Map<String, Object> tabletEvent(String code, Map<String, Object> data) {
        requireEnabled();
        if (!gatewayEnabled) throw reject(HttpStatus.SERVICE_UNAVAILABLE, "VOICE_GATEWAY_DISABLED");
        UUID id;
        try { id = UUID.fromString(Objects.toString(data.get("call_id"), "")); }
        catch (IllegalArgumentException ex) { throw reject(HttpStatus.BAD_REQUEST, "CALL_ID_INVALID"); }
        HmiIntegrationService.Principal tablet =
                new HmiIntegrationService.Principal(null, null, Objects.toString(data.get("robot_id"), ""));
        return switch (code) {
            case "CALL_ACCEPT" -> accept(id, tablet);
            case "CALL_DECLINE" -> decline(id, tablet);
            case "CALL_END" -> end(id, null, tablet, Objects.toString(data.get("reason"), null));
            case "CALL_SIGNAL" -> {
                String kind = Objects.toString(data.get("kind"), "");
                Object payload = data.get("payload");
                try {
                    yield signal(id, null, tablet, kind, "ice".equals(kind) ? json.writeValueAsString(payload)
                            : payload instanceof Map<?, ?> m ? Objects.toString(m.get("sdp"), null) : null);
                } catch (JsonProcessingException ex) {
                    throw reject(HttpStatus.BAD_REQUEST, "SIGNAL_INVALID");
                }
            }
            default -> throw reject(HttpStatus.BAD_REQUEST, "CALL_CODE_INVALID");
        };
    }

    private Map<String, Object> call(UUID callId) {
        List<Map<String, Object>> rows = db.queryForList(
                "SELECT call_id,robot_id,device_id,caller_username,state,created_at,expires_at FROM h_voice_call WHERE call_id=?",
                callId);
        if (rows.size() != 1) throw reject(HttpStatus.NOT_FOUND, "CALL_NOT_FOUND");
        return rows.get(0);
    }

    private Map<String, Object> callerCall(UUID id, String username) {
        Map<String, Object> row = call(id);
        if (!username.equals(row.get("caller_username")))
            throw reject(HttpStatus.FORBIDDEN, "CALL_NOT_PARTICIPANT");
        return row;
    }

    private Map<String, Object> deviceCall(UUID id, HmiIntegrationService.Principal device) {
        Map<String, Object> row = call(id);
        // device_id kosong di kedua sisi = panggilan lewat gateway; perangkat P-256 selalu punya deviceId.
        if (!Objects.equals(device.deviceId(), row.get("device_id")) || !device.robotId().equals(row.get("robot_id")))
            throw reject(HttpStatus.FORBIDDEN, "CALL_DEVICE_MISMATCH");
        return row;
    }

    private static boolean active(Map<String, Object> row) {
        return ACTIVE.contains(row.get("state"));
    }

    /** Robot fisik: tablet terpasang tersambung dan robot berhenti di bed menurut gateway, dan misinya tercatat tiba. */
    private Map<String, Object> eligibleGateway(String robotId) {
        if (robotId == null || !robotId.matches("[A-Za-z0-9_-]{1,50}"))
            throw reject(HttpStatus.BAD_REQUEST, "ROBOT_ID_INVALID");
        List<UUID> stops = db.queryForList(
                "SELECT m.id FROM t_mission m WHERE m.robot_id=? AND m.simulated=false AND m.status='SUCCEEDED' " +
                "AND m.updated_at>now()-interval '60 minutes' ORDER BY m.updated_at DESC LIMIT 1", UUID.class, robotId);
        if (stops.isEmpty()) throw reject(HttpStatus.CONFLICT, "STOP_NOT_VERIFIABLE");
        publisher.publishHmiCallChecked(Map.of("robot_id", robotId, "code", "CALL_PROBE"));
        return Map.of("stopMissionId", stops.get(0));
    }

    private boolean viaGateway() {
        return gatewayEnabled && "real".equalsIgnoreCase(robotMode);
    }

    private Map<String, Object> eligible(String robotId) {
        requireEnabled();
        if (viaGateway()) return eligibleGateway(robotId);
        if (!syntheticEnabled || !"sim".equalsIgnoreCase(robotMode))
            throw reject(HttpStatus.SERVICE_UNAVAILABLE, "VOICE_SAFETY_APPROVAL_PENDING");
        if (robotId == null || !robotId.matches("[A-Za-z0-9_-]{1,50}"))
            throw reject(HttpStatus.BAD_REQUEST, "ROBOT_ID_INVALID");
        List<Map<String, Object>> devices = db.queryForList(
                "SELECT d.device_id,d.simulator_attestation_id FROM m_hmi_device d " +
                "WHERE d.robot_id=? AND d.status='ACTIVE' AND d.pairing_scope='SIMULATOR_VOICE_TEST' " +
                "AND EXISTS (SELECT 1 FROM h_hmi_session s WHERE s.device_id=d.device_id " +
                "AND s.expires_at>now() AND s.revoked_at IS NULL)", robotId);
        if (devices.size() != 1) throw reject(HttpStatus.CONFLICT, "HMI_OFFLINE_OR_UNBOUND");
        if (simulatorIdentity != null)
            simulatorIdentity.require(robotId, (UUID) devices.get(0).get("simulator_attestation_id"));
        UUID deviceId = (UUID) devices.get(0).get("device_id");
        Instant seen = deviceSeen.get(deviceId);
        if (seen == null || seen.isBefore(Instant.now().minusSeconds(10)))
            throw reject(HttpStatus.CONFLICT, "HMI_OFFLINE_OR_UNBOUND");
        List<Map<String, Object>> stops = db.queryForList(
                "SELECT m.id FROM t_mission m WHERE m.robot_id=? AND m.manifest_id IS NOT NULL " +
                "AND m.simulated=true AND m.status='SUCCEEDED' AND m.updated_at>now()-interval '10 minutes' " +
                "AND NOT EXISTS (SELECT 1 FROM t_mission newer WHERE newer.manifest_id=m.manifest_id " +
                "AND newer.manifest_sequence>m.manifest_sequence AND newer.status IN ('EXECUTING','SUCCEEDED')) " +
                "ORDER BY m.updated_at DESC LIMIT 2", robotId);
        if (stops.size() != 1) throw reject(HttpStatus.CONFLICT, "STOP_NOT_VERIFIABLE");
        return Map.of("deviceId", deviceId, "stopMissionId", stops.get(0).get("id"));
    }

    public Map<String, Object> availability(String robotId) {
        try {
            Map<String, Object> target = eligible(robotId);
            Integer busy = db.queryForObject(
                    "SELECT count(*) FROM h_voice_call WHERE robot_id=? AND state IN ('REQUESTED','CONNECTING','CONNECTED')",
                    Integer.class, robotId);
            return Map.of("available", busy != null && busy == 0, "reason",
                    busy != null && busy == 0 ? viaGateway() ? "READY" : "READY_SYNTHETIC_ONLY" : "ROBOT_BUSY",
                    "robotId", robotId, "simulatedOnly", !viaGateway());
        } catch (ResponseStatusException ex) {
            return Map.of("available", false, "reason", ex.getReason(), "robotId",
                    robotId == null ? "" : robotId, "simulatedOnly", !viaGateway());
        }
    }

    @Transactional
    public synchronized Map<String, Object> request(String robotId, String caller) {
        if (caller == null || caller.isBlank()) throw reject(HttpStatus.UNAUTHORIZED, "LOGIN_REQUIRED");
        Map<String, Object> target = eligible(robotId);
        Integer recent = db.queryForObject(
                "SELECT count(*) FROM h_voice_call WHERE caller_username=? AND created_at>now()-interval '1 minute'",
                Integer.class, caller);
        if (recent != null && recent >= 3) throw reject(HttpStatus.TOO_MANY_REQUESTS, "CALL_RATE_LIMIT");
        UUID id = UUID.randomUUID();
        try {
            db.update("INSERT INTO h_voice_call(call_id,robot_id,device_id,stop_mission_id,caller_username,state,expires_at) " +
                            "VALUES (?,?,?,?,?,'REQUESTED',now()+interval '45 seconds')",
                    id, robotId, target.get("deviceId"), target.get("stopMissionId"), caller);
        } catch (DataIntegrityViolationException ex) {
            throw reject(HttpStatus.CONFLICT, "ROBOT_BUSY");
        }
        emit(id, "CALL_REQUEST", Map.of("callId", id, "robotId", robotId, "from", caller,
                "audioOnly", true, "simulatedOnly", !viaGateway()));
        if (viaGateway()) {
            mailboxes.get(id).gatewayRobot = robotId;
            try {
                // Gagal terkirim = seluruh transaksi batal, jadi robot tidak tertinggal berstatus sibuk.
                publisher.publishHmiCallChecked(Map.of("robot_id", robotId, "code", "CALL_REQUEST",
                        "call_id", id.toString(), "from", Map.of("role", "NURSE", "name", caller)));
            } catch (ResponseStatusException ex) {
                mailboxes.remove(id);
                throw ex;
            }
        }
        return Map.of("callId", id, "state", "REQUESTED", "robotId", robotId);
    }

    public Map<String, Object> webEvents(UUID id, String caller, int since) {
        requireEnabled();
        Map<String, Object> row = callerCall(id, caller);
        Mailbox box = mailboxes.get(id);
        if (box != null) box.webSeen = Instant.now();
        return view(id, row, since);
    }

    public Map<String, Object> deviceEvents(HmiIntegrationService.Principal device, int since) {
        requireEnabled();
        deviceSeen.put(device.deviceId(), Instant.now());
        List<UUID> ids = db.queryForList(
                "SELECT call_id FROM h_voice_call WHERE device_id=? AND robot_id=? " +
                "AND (state IN ('REQUESTED','CONNECTING','CONNECTED') OR ended_at>now()-interval '2 minutes') " +
                "ORDER BY created_at DESC LIMIT 1", UUID.class, device.deviceId(), device.robotId());
        if (ids.isEmpty()) return Map.of("callId", "", "state", "IDLE", "events", List.of(), "latestSeq", 0);
        UUID id = ids.get(0);
        return view(id, deviceCall(id, device), since);
    }

    private Map<String, Object> view(UUID id, Map<String, Object> row, int since) {
        if (since < 0) throw reject(HttpStatus.BAD_REQUEST, "SEQUENCE_INVALID");
        Mailbox box = mailboxes.get(id);
        List<Map<String, Object>> events = new ArrayList<>();
        int latest = 0;
        if (box != null) synchronized (box) {
            latest = box.sequence;
            for (Map<String, Object> event : box.events)
                if (((Number) event.get("seq")).intValue() > since) events.add(event);
        }
        return Map.of("callId", id, "state", row.get("state"), "events", events, "latestSeq", latest);
    }

    @Transactional
    public synchronized Map<String, Object> accept(UUID id, HmiIntegrationService.Principal device) {
        requireEnabled();
        Map<String, Object> row = deviceCall(id, device);
        if (!"REQUESTED".equals(row.get("state"))) throw reject(HttpStatus.CONFLICT, "CALL_STATE_INVALID");
        int changed = db.update("UPDATE h_voice_call SET state='CONNECTING',accepted_at=now(),expires_at=now()+interval '45 seconds' " +
                "WHERE call_id=? AND state='REQUESTED' AND expires_at>now()", id);
        if (changed != 1) throw reject(HttpStatus.CONFLICT, "CALL_EXPIRED");
        emit(id, "CALL_ACCEPT", Map.of("callId", id));
        return Map.of("callId", id, "state", "CONNECTING");
    }

    @Transactional
    public synchronized Map<String, Object> decline(UUID id, HmiIntegrationService.Principal device) {
        requireEnabled();
        Map<String, Object> row = deviceCall(id, device);
        if (!"REQUESTED".equals(row.get("state"))) throw reject(HttpStatus.CONFLICT, "CALL_STATE_INVALID");
        db.update("UPDATE h_voice_call SET state='DECLINED',ended_at=now(),end_reason='DECLINED' WHERE call_id=?", id);
        emit(id, "CALL_DECLINE", Map.of("callId", id));
        return Map.of("callId", id, "state", "DECLINED");
    }

    public synchronized Map<String, Object> signal(UUID id, String actor, HmiIntegrationService.Principal device,
                                                    String kind, String payload) {
        requireEnabled();
        Map<String, Object> row = device == null ? callerCall(id, actor) : deviceCall(id, device);
        if (!"CONNECTING".equals(row.get("state")) && !"CONNECTED".equals(row.get("state")))
            throw reject(HttpStatus.CONFLICT, "CALL_STATE_INVALID");
        int max = "ice".equals(kind) ? 4096 : 16384;
        if (payload == null || payload.isBlank() || payload.length() > max)
            throw reject(HttpStatus.BAD_REQUEST, "SIGNAL_INVALID");
        if (("offer".equals(kind) || "answer".equals(kind)) &&
                (!payload.contains("m=audio") || payload.contains("m=video")))
            throw reject(HttpStatus.BAD_REQUEST, "AUDIO_ONLY_REQUIRED");
        Mailbox box = mailboxes.get(id);
        if (box == null) throw reject(HttpStatus.CONFLICT, "CALL_RESTARTED");
        synchronized (box) {
            if (box.signalCount >= 200) throw reject(HttpStatus.TOO_MANY_REQUESTS, "SIGNAL_RATE_LIMIT");
            if ("offer".equals(kind)) {
                if (device != null || box.offerSent) throw reject(HttpStatus.CONFLICT, "SIGNAL_ORDER_INVALID");
                box.offerSent = true;
            } else if ("answer".equals(kind)) {
                if (device == null || !box.offerSent || box.answerSent)
                    throw reject(HttpStatus.CONFLICT, "SIGNAL_ORDER_INVALID");
                box.answerSent = true;
            } else if ("ice".equals(kind)) {
                if (!box.offerSent) throw reject(HttpStatus.CONFLICT, "SIGNAL_ORDER_INVALID");
            } else throw reject(HttpStatus.BAD_REQUEST, "SIGNAL_KIND_INVALID");
            box.signalCount++;
        }
        emit(id, "CALL_SIGNAL", Map.of("callId", id, "kind", kind, "payload", payload,
                "from", device == null ? "WEB" : "HMI"));
        return Map.of("callId", id, "accepted", true);
    }

    @Transactional
    public synchronized Map<String, Object> connected(UUID id, String caller) {
        requireEnabled();
        Map<String, Object> row = callerCall(id, caller);
        if (!"CONNECTING".equals(row.get("state"))) throw reject(HttpStatus.CONFLICT, "CALL_STATE_INVALID");
        Mailbox box = mailboxes.get(id);
        if (box == null || !box.answerSent) throw reject(HttpStatus.CONFLICT, "SIGNAL_ORDER_INVALID");
        db.update("UPDATE h_voice_call SET state='CONNECTED',connected_at=now(),expires_at=now()+interval '15 minutes' WHERE call_id=?", id);
        return Map.of("callId", id, "state", "CONNECTED", "source", "WEBRTC_WEB_REPORTED");
    }

    @Transactional
    public synchronized Map<String, Object> end(UUID id, String actor, HmiIntegrationService.Principal device, String reason) {
        requireEnabled();
        Map<String, Object> row = device == null ? callerCall(id, actor) : deviceCall(id, device);
        if (!active(row)) return Map.of("callId", id, "state", row.get("state"));
        String safeReason = reason != null && reason.matches("[A-Z_]{1,40}") ? reason : "HANGUP";
        db.update("UPDATE h_voice_call SET state='ENDED',ended_at=now(),end_reason=? WHERE call_id=? " +
                "AND state IN ('REQUESTED','CONNECTING','CONNECTED')", safeReason, id);
        emit(id, "CALL_END", Map.of("callId", id, "reason", safeReason));
        return Map.of("callId", id, "state", "ENDED");
    }

    public List<Map<String, Object>> logs(int limit) {
        return db.queryForList("SELECT call_id,robot_id,caller_username,state,created_at,accepted_at,connected_at,ended_at," +
                        "end_reason,CASE WHEN connected_at IS NOT NULL AND ended_at IS NOT NULL " +
                        "THEN EXTRACT(EPOCH FROM ended_at-connected_at)::int ELSE NULL END AS duration_seconds " +
                        "FROM h_voice_call ORDER BY created_at DESC LIMIT ?",
                Math.max(1, Math.min(limit, 100)));
    }

    @EventListener(ApplicationReadyEvent.class)
    public void recoverAfterRestart() {
        db.update("UPDATE h_voice_call SET state='FAILED',ended_at=now(),end_reason='SERVER_RESTART' " +
                "WHERE state IN ('REQUESTED','CONNECTING','CONNECTED')");
    }

    @Scheduled(fixedDelay = 5000)
    public synchronized void expire() {
        if (!enabled) return;
        List<Map<String, Object>> rows = db.queryForList(
                "SELECT c.call_id,c.device_id,c.state,c.expires_at, " +
                "EXISTS (SELECT 1 FROM m_hmi_device d JOIN h_hmi_session s ON s.device_id=d.device_id " +
                "WHERE d.device_id=c.device_id AND d.status='ACTIVE' AND s.expires_at>now() " +
                "AND s.revoked_at IS NULL) AS device_active FROM h_voice_call c " +
                "WHERE c.state IN ('REQUESTED','CONNECTING','CONNECTED') LIMIT 100");
        Instant now = Instant.now();
        for (Map<String, Object> row : rows) {
            UUID id = (UUID) row.get("call_id");
            Mailbox box = mailboxes.get(id);
            boolean gateway = row.get("device_id") == null; // tablet terputus terlihat dari WebRTC di web
            Instant seen = gateway ? null : deviceSeen.get((UUID) row.get("device_id"));
            boolean disconnected = box == null || box.webSeen.isBefore(now.minusSeconds(20))
                    || (!gateway && (!Boolean.TRUE.equals(row.get("device_active"))
                    || seen == null || seen.isBefore(now.minusSeconds(20))));
            boolean timedOut = ((Timestamp) row.get("expires_at")).toInstant().isBefore(now);
            if (disconnected || timedOut) {
                String state = timedOut ? "TIMED_OUT" : "FAILED";
                String reason = timedOut ? "TIMEOUT" : "DISCONNECTED";
                db.update("UPDATE h_voice_call SET state=?,ended_at=now(),end_reason=? WHERE call_id=? " +
                        "AND state IN ('REQUESTED','CONNECTING','CONNECTED')", state, reason, id);
                emit(id, "CALL_END", Map.of("callId", id, "reason", reason));
            }
        }
        mailboxes.entrySet().removeIf(entry -> {
            List<Map<String, Object>> finished = db.queryForList(
                    "SELECT ended_at FROM h_voice_call WHERE call_id=? AND ended_at<now()-interval '2 minutes'",
                    entry.getKey());
            return !finished.isEmpty();
        });
        deviceSeen.entrySet().removeIf(entry -> entry.getValue().isBefore(now.minusSeconds(120)));
    }
}

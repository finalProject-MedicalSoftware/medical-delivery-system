package id.nevo.monitoring;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.JsonNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import jakarta.annotation.PreDestroy;

import java.time.Instant;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.security.spec.ECGenParameterSpec;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Robot Simulator & Navigation Dispatch Engine.
 * Fully compliant with PRD & Scaffold v2 guidelines:
 * - Clear [SIMULASI] labeling
 * - Distinct lifecycle states: SUBMITTED -> BACKEND_ACCEPTED -> ROBOT_ACKNOWLEDGED -> EXECUTING -> SUCCEEDED / FAILED / CANCELLED
 * - Real-time WebSocket telemetry broadcasting
 */
@Service
@EnableScheduling
@ConditionalOnProperty(name = "nevo.robot.mode", havingValue = "sim", matchIfMissing = true)
public class SimulatedRobotService implements RobotAdapter {
    private static final Logger log = LoggerFactory.getLogger(SimulatedRobotService.class);

    private final JdbcTemplate db;
    private final RobotWebSocketHandler wsHandler;
    private final SimrsClientService simrsService;
    private final ObjectMapper json;
    private final SimrsOutboundSyncService outboundSync;
    private final TransactionTemplate transaction;

    // Robot state
    private final String robotId = "NEVO-01";
    private final UUID identityInstanceId = UUID.randomUUID();
    private final KeyPair identityKey = newIdentityKey();
    private final String robotName = "Robot Pengantar Obat NEVO #1";

    private static KeyPair newIdentityKey() {
        try {
            KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
            generator.initialize(new ECGenParameterSpec("secp256r1"));
            return generator.generateKeyPair();
        } catch (Exception ex) { throw new IllegalStateException("Simulator identity unavailable", ex); }
    }

    /** Internal process proof; private key never leaves this simulator instance. */
    SimulatorProof signIdentityChallenge(String environmentId, String challenge) {
        try {
            String message = robotId + "\n" + identityInstanceId + "\n" + environmentId + "\n" + challenge;
            Signature signer = Signature.getInstance("SHA256withECDSA");
            signer.initSign(identityKey.getPrivate());
            signer.update(message.getBytes(StandardCharsets.UTF_8));
            return new SimulatorProof(robotId, identityInstanceId,
                    Base64.getUrlEncoder().withoutPadding().encodeToString(identityKey.getPublic().getEncoded()),
                    Base64.getUrlEncoder().withoutPadding().encodeToString(signer.sign()));
        } catch (Exception ex) { throw new IllegalStateException("Simulator proof unavailable", ex); }
    }

    record SimulatorProof(String robotId, UUID instanceId, String publicKey, String signature) { }
    private String status = "IDLE"; // IDLE, NAVIGATING, CHARGING, ERROR
    private final String mode = "AUTONOMOUS";
    private double battery = 96.5;
    private double currentX = -5.0;
    private double currentY = -5.0;
    private double currentYaw = 0.0;
    private double speed = 0.0;
    private double configuredSpeed = 0.55;
    private double teleopLinear = 0.0;
    private double teleopAngular = 0.0;
    @Value("${nevo.robot.compartment-count:6}")
    private int compartmentCount = 6;

    // Navigation tracking
    private UUID activeMissionId = null;
    private double startX = 0;
    private double startY = 0;
    private double targetX = 0;
    private double targetY = 0;
    private double targetYaw = 0;
    private double totalDistance = 0;
    private double traveledDistance = 0;

    // Routing fields for the WS bridge envelope (non-null: Map.of forbids nulls)
    private String activeRequestCode = "";
    private String activeWardCode = "";

    @Autowired
    public SimulatedRobotService(JdbcTemplate db, RobotWebSocketHandler wsHandler, SimrsClientService simrsService,
                                 ObjectMapper json, SimrsOutboundSyncService outboundSync,
                                 PlatformTransactionManager manager) {
        this.db = db;
        this.wsHandler = wsHandler;
        this.simrsService = simrsService;
        this.json = json;
        this.outboundSync = outboundSync;
        this.transaction = new TransactionTemplate(manager);
    }

    /** Existing isolated unit tests construct the simulator without Spring infrastructure. */
    SimulatedRobotService(JdbcTemplate db, RobotWebSocketHandler wsHandler, SimrsClientService simrsService, ObjectMapper json) {
        this.db = db; this.wsHandler = wsHandler; this.simrsService = simrsService; this.json = json;
        this.outboundSync = null; this.transaction = null;
    }

    private void inMissionTransaction(Runnable work) {
        if (transaction == null) work.run();
        else transaction.executeWithoutResult(status -> work.run());
    }

    // ---- SIMRS write-path (fire-and-forget; kegagalan hanya di-log, tidak menghentikan robot) ----
    private final ExecutorService simrsWriter = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "simrs-writer");
        t.setDaemon(true);
        return t;
    });

    @PreDestroy
    public void shutdownSimrsWriter() { simrsWriter.shutdown(); }

    private boolean simrsWriteLive() {
        try { return simrsService != null && simrsService.isWriteLive(); } catch (Exception ex) { return false; }
    }

    /** Dispatch (EXECUTING) -> SIMRS IN_TRANSIT; tambah PENDING_INTEGRATION dulu bila SIMRS masih DELIVERY_REQUESTED (draf-D2). */
    private void postSimrsInTransit(UUID missionId, String requestCode, String roomCode) {
        if (!simrsWriteLive() || requestCode == null || requestCode.isBlank()) return;
        simrsWriter.submit(() -> {
            try {
                String current = findSimrsStatus(requestCode);
                if (current != null && (current.equals("IN_TRANSIT") || current.equals("ARRIVED_AT_ROOM") || current.equals("CANCELLED"))) {
                    log.info("SIMRS delivery {} sudah {}; lewati IN_TRANSIT", requestCode, current);
                    return;
                }
                // Cache active-deliveries bisa stale (refresh tiap polling cycle), jadi
                // status null = belum terlihat -> perlakukan seperti DELIVERY_REQUESTED:
                // kirim PENDING_INTEGRATION dulu (kalau ternyata tidak ada, SIMRS
                // membalas 404/422 non-retryable dan tampil di log).
                if (current == null || current.equals("DELIVERY_REQUESTED")) {
                    doSimrsPost(missionId, requestCode, "PENDING_INTEGRATION", "[SIMULASI] Integrasi robot NEVO-01 mengambil permintaan pengantaran.", null);
                }
                doSimrsPost(missionId, requestCode, "IN_TRANSIT", "[SIMULASI] Robot NEVO-01 dalam transit menuju ruang " + (roomCode == null ? "sasaran" : roomCode) + ".", null);
            } catch (Exception ex) {
                log.warn("Push status SIMRS (IN_TRANSIT) gagal: {}", safeSimrsMessage(ex));
            }
        });
    }

    /** Arrival (SUCCEEDED) -> SIMRS ARRIVED_AT_ROOM; serah-terima tetap manual lewat scan manusia di SIMRS. */
    private void postSimrsArrival(UUID missionId) {
        if (!simrsWriteLive()) return;
        simrsWriter.submit(() -> {
            try {
                Map<String, Object> mission = simrsMissionLookup(missionId);
                if (mission == null) { log.warn("Misi {} tidak ditemukan; laporan kedatangan SIMRS dilewati", missionId); return; }
                String requestCode = (String) mission.get("request_code");
                if (requestCode == null || requestCode.isBlank()) return;
                String roomCode = (String) mission.get("room_code");
                doSimrsPost(missionId, requestCode, "ARRIVED_AT_ROOM", "[SIMULASI] Robot NEVO-01 tiba di ruang " + (roomCode == null ? "sasaran" : roomCode) + "; serah-terima ditentukan via scan manusia.", missionCompartment(missionId));
            } catch (Exception ex) {
                log.warn("Push status SIMRS (ARRIVED_AT_ROOM) gagal: {}", safeSimrsMessage(ex));
            }
        });
    }

    /** Cancel -> SIMRS CANCELLED. */
    private void postSimrsCancel(UUID missionId) {
        if (!simrsWriteLive()) return;
        simrsWriter.submit(() -> {
            try {
                Map<String, Object> mission = simrsMissionLookup(missionId);
                if (mission == null) { log.warn("Misi {} tidak ditemukan; laporan pembatalan SIMRS dilewati", missionId); return; }
                String requestCode = (String) mission.get("request_code");
                if (requestCode == null || requestCode.isBlank()) return;
                doSimrsPost(missionId, requestCode, "CANCELLED", "[SIMULASI] Misi pengantaran dibatalkan; robot kembali ke status siap.", null);
            } catch (Exception ex) {
                log.warn("Push status SIMRS (CANCELLED) gagal: {}", safeSimrsMessage(ex));
            }
        });
    }

    private void doSimrsPost(UUID missionId, String requestCode, String toStatus, String note, Integer compartmentNo) {
        String idempotencyKey = "m:" + missionId.toString().replace("-", "") + ":" + toStatus;
        Map<String, Object> result = simrsService.postDeliveryStatus(requestCode, toStatus, note, compartmentNo, idempotencyKey);
        Object http = result.get("httpStatus");
        int code = http instanceof Number n ? n.intValue() : 0;
        if (code >= 300) log.warn("POST delivery-status {} gagal: HTTP {} (requestCode={}, attempts={})", toStatus, code, requestCode, result.get("attempts"));
        else log.info("POST delivery-status {} terkirim (requestCode={}, attempts={})", toStatus, requestCode, result.get("attempts"));
    }

    private Map<String, Object> simrsMissionLookup(UUID missionId) {
        try {
            List<Map<String, Object>> rows = db.queryForList("SELECT request_code, room_code FROM t_mission WHERE id=?", missionId);
            return rows.isEmpty() ? null : rows.get(0);
        } catch (Exception ex) {
            log.warn("Lookup misi untuk SIMRS gagal: {}", safeSimrsMessage(ex));
            return null;
        }
    }

    /** Status current delivery di SIMRS dari cache poll 30 detik; null bila tidak ada / cache kosong. */
    private String findSimrsStatus(String requestCode) {
        try {
            for (Map<String, Object> delivery : simrsService.getActiveDeliveries()) {
                if (requestCode.equals(delivery.get("requestCode"))) return Objects.toString(delivery.get("status"), null);
            }
        } catch (Exception ex) {
            log.warn("Ambil status aktif SIMRS gagal: {}", safeSimrsMessage(ex));
        }
        return null;
    }

    private static String safeSimrsMessage(Exception ex) { return ex.getClass().getSimpleName(); }

    public Map<String, Object> getRobotState() {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("robotId", robotId);
        map.put("name", robotName);
        map.put("status", status);
        map.put("mode", mode);
        map.put("battery", Math.round(battery * 10.0) / 10.0);
        map.put("pose", Map.of("x", Math.round(currentX * 100.0) / 100.0, "y", Math.round(currentY * 100.0) / 100.0, "yaw", Math.round(currentYaw * 100.0) / 100.0));
        map.put("speed", speed);
        map.put("configuredSpeed", configuredSpeed);
        map.put("activeMissionId", activeMissionId);
        map.put("queueLength", countQueued());
        map.put("compartmentCount", compartmentCount);
        map.put("simulated", true);
        map.put("lastSeen", Instant.now().toString());
        return map;
    }

    /** Daftar /robots: robot simulasi dari state live, baris m_robot lain OFFLINE (kontrak robot-command.md §6). */
    @Override
    public List<Map<String, Object>> getRobots() {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> row : db.queryForList("SELECT robot_id, name FROM m_robot ORDER BY robot_id")) {
            String rid = (String) row.get("robot_id");
            if (this.robotId.equals(rid)) {
                out.add(getRobotState());
                continue;
            }
            Map<String, Object> offline = new LinkedHashMap<>();
            offline.put("robotId", rid);
            offline.put("name", row.get("name"));
            offline.put("status", "OFFLINE");
            offline.put("activeMissionId", null);
            offline.put("simulated", false);
            out.add(offline);
        }
        return out;
    }

    /**
     * Terima misi baru. Satu robot = satu misi aktif: bila robot sedang NAVIGATING, misi
     * berikutnya masuk status QUEUED dan otomatis mulai saat misi aktif selesai/dibatalkan.
     */
    public synchronized Map<String, Object> dispatchMission(UUID waypointId, String roomCode, String userName, String requestCode, Integer compartmentNo) {
        return dispatchMission(waypointId, roomCode, userName, requestCode, compartmentNo, null, null, null, "LEGACY", null, null);
    }

    public synchronized Map<String, Object> dispatchMission(UUID waypointId, String roomCode, String userName,
            String requestCode, Integer compartmentNo, String patientMrn, String bedId, Instant placementUpdatedAt,
            String missionSource, UUID manifestId, Integer manifestSequence) {
        if (compartmentNo != null && (compartmentNo < 0 || compartmentNo >= compartmentCount)) {
            throw new IllegalArgumentException("compartmentNo harus berada pada konfigurasi robot aktif");
        }
        Target target = loadTarget(waypointId);
        UUID missionId = UUID.randomUUID();

        // 1. Record SUBMITTED
        db.update("INSERT INTO t_mission(id, robot_id, waypoint_id, room_code, created_by, status, request_code, simulated, manifest_id, manifest_sequence, patient_mrn, bed_id, placement_updated_at, mission_source, created_at, updated_at) " +
                "VALUES (?, ?, ?, ?, ?, 'SUBMITTED', ?, true, ?, ?, ?, ?, ?, ?, now(), now())", missionId, robotId, waypointId, roomCode, userName, requestCode,
                manifestId, manifestSequence, patientMrn, bedId, placementUpdatedAt == null ? null : java.sql.Timestamp.from(placementUpdatedAt), missionSource);
        db.update("INSERT INTO h_mission_event(mission_id, status, source, message) VALUES (?, 'SUBMITTED', ?, ?)",
                missionId, "RETURN_HOME".equals(missionSource) ? "BACKEND" : "PERAWAT",
                "RETURN_HOME".equals(missionSource) ? "Permintaan pulang ke homebase oleh " + userName :
                        "Perintah navigasi diserahkan ke backend oleh " + userName);

        // 2. Transition BACKEND_ACCEPTED
        db.update("UPDATE t_mission SET status='BACKEND_ACCEPTED', updated_at=now() WHERE id=?", missionId);
        db.update("INSERT INTO h_mission_event(mission_id, status, source, message) VALUES (?, 'BACKEND_ACCEPTED', 'BACKEND', ?)",
                missionId, "Perintah divalidasi dan diterima oleh Server Monitoring NEVO");

        // 3. Kompartemen tray per misi (bukan state global: antrian bisa menumpuk beberapa misi).
        if (compartmentNo != null) {
            db.update("INSERT INTO t_delivery_compartment(id, mission_id, compartment_no, patient_mrn, filled_at) VALUES (?, ?, ?, ?, now())",
                    UUID.randomUUID(), missionId, compartmentNo, patientMrn);
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("missionId", missionId);
        result.put("robotId", robotId);
        result.put("targetWaypoint", target.name());
        result.put("targetCoordinates", Map.of("x", target.x(), "y", target.y(), "yaw", target.yaw()));
        result.put("compartmentNo", compartmentNo);
        result.put("simulated", true);

        if ("IDLE".equals(status)) {
            startMission(missionId, target, roomCode, requestCode);
            result.put("status", "EXECUTING");
            return result;
        }

        // Robot sibuk: masuk antrian. Posisi = jumlah misi QUEUED yang lebih tua + 1.
        db.update("UPDATE t_mission SET status='QUEUED', updated_at=now() WHERE id=?", missionId);
        int position = queuePosition(missionId);
        db.update("INSERT INTO h_mission_event(mission_id, status, source, message) VALUES (?, 'QUEUED', 'BACKEND', ?)",
                missionId, "Robot NEVO-01 sedang bertugas; misi masuk antrian posisi " + position);
        wsHandler.broadcast("MISSION_EVENT", Map.of(
                "missionId", missionId,
                "status", "QUEUED",
                "progress", 0,
                "message", "Menunggu robot selesai; antrian posisi " + position,
                "simulated", true,
                "requestCode", requestCode == null ? "" : requestCode,
                "wardCode", resolveWardCode(roomCode)
        ));
        result.put("status", "QUEUED");
        result.put("queuePosition", position);
        return result;
    }

    /** Persist one manifest member as QUEUED. The caller owns the transaction and publishes only after commit. */
    public synchronized Map<String, Object> enqueueManifestMission(UUID waypointId, String roomCode, String userName,
            String requestCode, Integer compartmentNo, String patientMrn, String bedId, Instant placementUpdatedAt,
            String missionSource, UUID manifestId, Integer manifestSequence) {
        if (compartmentNo == null || compartmentNo < 0 || compartmentNo >= compartmentCount)
            throw new IllegalArgumentException("compartmentNo tidak valid");
        Target target = loadTarget(waypointId);
        UUID missionId = UUID.randomUUID();
        db.update("INSERT INTO t_mission(id,robot_id,waypoint_id,room_code,created_by,status,request_code,simulated,manifest_id,manifest_sequence,patient_mrn,bed_id,placement_updated_at,mission_source,created_at,updated_at) " +
                        "VALUES (?,?,?,?,?,'QUEUED',?,true,?,?,?,?,?,?,now(),now())",
                missionId, robotId, waypointId, roomCode, userName, requestCode, manifestId, manifestSequence,
                patientMrn, bedId, java.sql.Timestamp.from(placementUpdatedAt), missionSource);
        db.update("INSERT INTO h_mission_event(mission_id,status,source,message) VALUES (?,'QUEUED','BACKEND',?)",
                missionId, "Manifest diterima dalam antrian simulasi");
        db.update("INSERT INTO t_delivery_compartment(id,mission_id,compartment_no,patient_mrn,filled_at) VALUES (?,?,?,?,now())",
                UUID.randomUUID(), missionId, compartmentNo, patientMrn);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("missionId", missionId);
        result.put("robotId", robotId);
        result.put("targetWaypoint", target.name());
        result.put("status", "QUEUED");
        result.put("simulated", true);
        result.put("compartmentNo", compartmentNo);
        return result;
    }

    /** Called after the manifest transaction commits; no robot gateway downlink is sent. */
    public synchronized void activateCommittedManifest() { startNextQueued(); }

    public int getCompartmentCount() { return compartmentCount; }

    /** Mulai eksekusi misi (dipakai dispatch langsung maupun saat antrian maju). */
    private void startMission(UUID missionId, Target target, String roomCode, String requestCode) {
        this.activeMissionId = missionId;
        this.startX = currentX;
        this.startY = currentY;
        this.targetX = target.x();
        this.targetY = target.y();
        this.targetYaw = target.yaw();
        this.totalDistance = Math.hypot(targetX - startX, targetY - startY);
        this.traveledDistance = 0;
        this.status = "NAVIGATING";
        this.speed = configuredSpeed;
        this.activeRequestCode = requestCode == null ? "" : requestCode;
        this.activeWardCode = resolveWardCode(roomCode);

        // ROBOT_ACKNOWLEDGED (SIMULASI)
        inMissionTransaction(() -> {
            db.update("UPDATE t_mission SET status='ROBOT_ACKNOWLEDGED', updated_at=now() WHERE id=?", missionId);
            db.update("INSERT INTO h_mission_event(mission_id, status, source, message) VALUES (?, 'ROBOT_ACKNOWLEDGED', 'SIMULATED_ROBOT', ?)",
                    missionId, "[SIMULASI] Robot menerima rencana rute menuju " + target.name());
            db.update("UPDATE t_mission SET status='EXECUTING', updated_at=now() WHERE id=?", missionId);
            db.update("UPDATE t_manifest_request SET activation_status='ACTIVE' WHERE manifest_id=" +
                    "(SELECT manifest_id FROM t_mission WHERE id=?)", missionId);
            db.update("INSERT INTO h_mission_event(mission_id, status, source, message) VALUES (?, 'EXECUTING', 'SIMULATED_ROBOT', ?)",
                    missionId, "[SIMULASI] Robot memulai navigasi otonom menuju titik sasaran");
            if (outboundSync != null) {
                outboundSync.enqueueMission(missionId, "PENDING_INTEGRATION", "[SIMULASI] Integrasi robot mengambil permintaan.", null);
                outboundSync.enqueueMission(missionId, "MOCK_IN_TRANSIT", "[SIMULASI] Robot menuju ruang sasaran.", null);
            }
        });

        wsHandler.broadcast("MISSION_EVENT", Map.of(
                "missionId", missionId,
                "status", "EXECUTING",
                "progress", 0,
                "message", "Memulai perjalanan menuju " + target.name(),
                "simulated", true,
                "requestCode", activeRequestCode,
                "wardCode", activeWardCode
        ));

        // The durable worker performs write-back after the mission transaction commits.
    }

    /** Misi QUEUED tertua; destination invalid ditahan agar item berikut tidak melompati stop. */
    private String approvalIssue(UUID missionId, String mrn, String roomCode, String bedId, Object placement) {
        if (mrn == null || mrn.isBlank() || placement == null) return "Identitas pasien atau placement tidak lengkap";
        try {
            JsonNode root = simrsService.getPatient(mrn);
            JsonNode patient = root.path("patient");
            if (!Objects.equals(mrn, patient.path("mrn").asText()) ||
                    !patient.path("active").asBoolean(false) || !patient.path("isInfectious").asBoolean(false) ||
                    !Objects.equals(roomCode, patient.path("roomCode").asText()) ||
                    !Objects.equals(bedId, patient.path("bedId").asText()) ||
                    !((java.sql.Timestamp) placement).toInstant().equals(
                            Instant.parse(patient.path("placementUpdatedAt").asText())))
                return "Penempatan atau eligibility pasien berubah";
            JsonNode deliveries = root.path("activeDeliveries");
            if (!deliveries.isArray()) return "Daftar persetujuan obat tidak tersedia";
            var codes = db.queryForList("SELECT request_code FROM t_mission_delivery_request WHERE mission_id=?", missionId);
            if (codes.isEmpty()) return "Manifest tidak mempunyai item obat terverifikasi";
            for (var code : codes) {
                boolean approved = false;
                for (JsonNode delivery : deliveries) {
                    if (Objects.equals(code.get("request_code"), delivery.path("requestCode").asText()) &&
                            Objects.equals(roomCode, delivery.path("roomCode").asText()) &&
                            "APPROVED".equals(delivery.path("verificationStatus").asText()) &&
                            !delivery.path("prescriptionItemId").asText("").isBlank()) {
                        approved = true;
                        break;
                    }
                }
                if (!approved) return "Persetujuan obat berubah untuk request dalam manifest";
            }
            return null;
        } catch (Exception unavailable) {
            return "Persetujuan obat tidak dapat diverifikasi dari SIMRS";
        }
    }

    private synchronized void startNextQueued() {
        if (!"IDLE".equals(status)) return;
        Integer unresolved = db.queryForObject(
                "SELECT count(*) FROM t_mission WHERE robot_id=? AND status='UNKNOWN' AND simulated=true",
                Integer.class, robotId);
        if (unresolved != null && unresolved > 0) {
            status = "ERROR";
            return;
        }
        var rows = db.queryForList(
                "SELECT m.id, m.room_code, m.bed_id, m.patient_mrn, m.placement_updated_at, m.manifest_id, m.request_code, " +
                        "w.id AS waypoint_id, w.name, w.x, w.y, w.yaw, w.enabled, " +
                        "w.room_code AS waypoint_room_code, w.bed_id AS waypoint_bed_id, " +
                        "mp.active AS map_active, mp.kind AS map_kind " +
                        "FROM t_mission m LEFT JOIN m_waypoint w ON m.waypoint_id = w.id " +
                        "LEFT JOIN m_mapping_import mp ON mp.id = w.map_id " +
                        "WHERE m.status = 'QUEUED' AND m.robot_id = ? " +
                        "ORDER BY m.created_at ASC, m.manifest_sequence ASC NULLS LAST, m.id ASC LIMIT 1", robotId);
        if (rows.isEmpty()) return;
        var row = rows.get(0);
        UUID nextId = (UUID) row.get("id");
        String approvalIssue = row.get("manifest_id") == null ? null : approvalIssue(nextId,
                (String) row.get("patient_mrn"), (String) row.get("room_code"),
                (String) row.get("bed_id"), row.get("placement_updated_at"));
        if (row.get("manifest_id") != null && approvalIssue == null) {
            Integer conflicted = db.queryForObject("SELECT count(*) FROM t_manifest_request WHERE manifest_id=? " +
                    "AND activation_status='RECONCILIATION_REQUIRED'", Integer.class, row.get("manifest_id"));
            if (conflicted != null && conflicted > 0) approvalIssue = "Manifest memerlukan rekonsiliasi persetujuan obat";
        }
        if (row.get("waypoint_id") == null || approvalIssue != null || (row.get("manifest_id") != null &&
                (!Boolean.TRUE.equals(row.get("enabled")) || !Boolean.TRUE.equals(row.get("map_active")) ||
                 !"ROS".equals(row.get("map_kind")) ||
                 !Objects.equals(row.get("room_code"), row.get("waypoint_room_code")) ||
                 !Objects.equals(row.get("bed_id"), row.get("waypoint_bed_id"))))) {
            db.update("UPDATE t_mission SET status='UNKNOWN', updated_at=now() WHERE id=? AND status='QUEUED'", nextId);
            db.update("UPDATE t_manifest_request SET activation_status='RECONCILIATION_REQUIRED' WHERE manifest_id=" +
                    "(SELECT manifest_id FROM t_mission WHERE id=?)", nextId);
            db.update("INSERT INTO h_mission_event(mission_id,status,source,message) VALUES (?,'UNKNOWN',?,?)",
                    nextId, approvalIssue == null ? "BACKEND" : "SIMRS_APPROVAL",
                    approvalIssue == null ? "Destination berubah atau tidak tersedia; antrian simulasi ditahan untuk rekonsiliasi" :
                            approvalIssue + "; antrian simulasi ditahan untuk rekonsiliasi PERAWAT");
            status = "ERROR";
            return;
        }
        Target target = new Target((String) row.get("name"),
                ((Number) row.get("x")).doubleValue(),
                ((Number) row.get("y")).doubleValue(),
                ((Number) row.get("yaw")).doubleValue());
        log.info("[SIMULASI] Antrian maju: memulai misi {}", nextId);
        startMission(nextId, target, (String) row.get("room_code"), (String) row.get("request_code"));
    }

    /** Detect revoked approvals in the durable queue before a busy robot reaches the next stop. */
    @Scheduled(fixedDelay = 15000)
    public synchronized void auditQueuedApprovals() {
        var queued = db.queryForList("SELECT id,patient_mrn,room_code,bed_id,placement_updated_at FROM t_mission " +
                "WHERE status='QUEUED' AND manifest_id IS NOT NULL AND simulated=true " +
                "ORDER BY created_at,manifest_sequence LIMIT 25");
        for (var mission : queued) {
            UUID missionId = (UUID) mission.get("id");
            String issue = approvalIssue(missionId, (String) mission.get("patient_mrn"),
                    (String) mission.get("room_code"), (String) mission.get("bed_id"),
                    mission.get("placement_updated_at"));
            if (issue == null) continue;
            inMissionTransaction(() -> {
                if (db.update("UPDATE t_mission SET status='UNKNOWN',updated_at=now() " +
                        "WHERE id=? AND status='QUEUED'", missionId) != 1) return;
                db.update("UPDATE t_manifest_request SET activation_status='RECONCILIATION_REQUIRED' " +
                        "WHERE manifest_id=(SELECT manifest_id FROM t_mission WHERE id=?)", missionId);
                db.update("INSERT INTO h_mission_event(mission_id,status,source,message) " +
                        "VALUES (?,'UNKNOWN','SIMRS_APPROVAL',?)", missionId,
                        issue + "; misi antrian ditahan untuk peninjauan PERAWAT");
            });
        }
    }

    /** Observe a changed approval while simulated navigation is underway; physical Stop is not inferred. */
    @Scheduled(fixedDelay = 5000)
    public synchronized void auditActiveApproval() {
        UUID missionId = activeMissionId;
        if (missionId == null) return;
        var missions = db.queryForList("SELECT patient_mrn,room_code,bed_id,placement_updated_at FROM t_mission " +
                "WHERE id=? AND manifest_id IS NOT NULL AND status='EXECUTING'", missionId);
        if (missions.isEmpty()) return;
        var mission = missions.get(0);
        String issue = approvalIssue(missionId, (String) mission.get("patient_mrn"),
                (String) mission.get("room_code"), (String) mission.get("bed_id"), mission.get("placement_updated_at"));
        if (issue == null) return;
        inMissionTransaction(() -> {
            Integer existing = db.queryForObject("SELECT count(*) FROM h_mission_event WHERE mission_id=? " +
                    "AND source='SIMRS_APPROVAL'", Integer.class, missionId);
            if (existing != null && existing > 0) return;
            db.update("INSERT INTO h_mission_event(mission_id,status,source,message) VALUES " +
                    "(?,'EXECUTING','SIMRS_APPROVAL',?)", missionId,
                    issue + "; petugas PERAWAT perlu meninjau. Berhentinya robot fisik belum dikonfirmasi.");
            db.update("UPDATE t_manifest_request SET activation_status='RECONCILIATION_REQUIRED' WHERE manifest_id=" +
                    "(SELECT manifest_id FROM t_mission WHERE id=?)", missionId);
        });
    }

    /** Posisi 1-based sebuah misi QUEUED dalam antrian robotnya. */
    public int queuePosition(UUID missionId) {
        var positions = db.queryForList(
                "SELECT queue_position FROM (" +
                        "SELECT id, row_number() OVER (ORDER BY created_at ASC, manifest_sequence ASC NULLS LAST, id ASC) AS queue_position " +
                        "FROM t_mission WHERE status = 'QUEUED' AND robot_id = (SELECT robot_id FROM t_mission WHERE id = ?)" +
                        ") ranked WHERE id = ?", Long.class, missionId, missionId);
        if (positions.isEmpty()) throw new IllegalArgumentException("Misi tidak berada dalam antrian");
        return Math.toIntExact(positions.get(0));
    }

    public int countQueued() {
        try {
            Integer n = db.queryForObject("SELECT count(*) FROM t_mission WHERE status = 'QUEUED' AND robot_id = ?", Integer.class, robotId);
            return n == null ? 0 : n;
        } catch (Exception ex) {
            return 0;
        }
    }

    /** Kompartemen tray misi (baris t_delivery_compartment); null bila misi tidak memakai tray. */
    private Integer missionCompartment(UUID missionId) {
        try {
            var rows = db.queryForList("SELECT compartment_no FROM t_delivery_compartment WHERE mission_id = ? ORDER BY compartment_no LIMIT 1", Integer.class, missionId);
            return rows.isEmpty() ? null : rows.get(0);
        } catch (Exception ex) {
            log.warn("Lookup kompartemen misi {} gagal: {}", missionId, safeSimrsMessage(ex));
            return null;
        }
    }

    private record Target(String name, double x, double y, double yaw) {}

    private Target loadTarget(UUID waypointId) {
        var rows = db.queryForList("SELECT name, x, y, yaw FROM m_waypoint WHERE id=?", waypointId);
        if (rows.isEmpty()) {
            throw new IllegalArgumentException("Waypoint tidak ditemukan");
        }
        var wp = rows.get(0);
        return new Target((String) wp.get("name"),
                ((Number) wp.get("x")).doubleValue(),
                ((Number) wp.get("y")).doubleValue(),
                ((Number) wp.get("yaw")).doubleValue());
    }

    /**
     * Ward code untuk routing channel WS. Direktori ruangan hanya terisi saat SIMRS live;
     * pada fase mock tabel kosong, jadi roomCode dipakai sebagai fallback.
     */
    private String resolveWardCode(String roomCode) {
        if (roomCode == null || roomCode.isBlank()) {
            return "";
        }
        try {
            var rows = db.queryForList("SELECT ward_code FROM m_simrs_room_directory WHERE room_code=?", roomCode);
            if (!rows.isEmpty()) {
                Object ward = rows.get(0).get("ward_code");
                if (ward instanceof String s && !s.isBlank()) {
                    return s;
                }
            }
        } catch (Exception e) {
            log.debug("[SIMULASI] ward_code tidak dapat diresolusi untuk room {}: {}", roomCode, e.getMessage());
        }
        return roomCode;
    }

    public synchronized Map<String, Object> cancelMission(UUID missionId, String userName) {
        if (activeMissionId != null && activeMissionId.equals(missionId)) {
            this.status = "IDLE";
            this.speed = 0.0;
            this.activeMissionId = null;
            String requestCode = activeRequestCode;
            String wardCode = activeWardCode;
            this.activeRequestCode = "";
            this.activeWardCode = "";

            markCancelled(missionId, userName);
            broadcastCancelled(missionId, requestCode, wardCode, "Misi dibatalkan oleh pengguna");

            // Slot robot bebas: misi antrian berikutnya langsung jalan.
            startNextQueued();
            return Map.of("missionId", missionId, "cancelled", true);
        }

        // Misi yang masih menunggu di antrian tetap bisa dibatalkan tanpa mengganggu misi aktif.
        Integer queued = db.queryForObject("SELECT count(*) FROM t_mission WHERE id=? AND status='QUEUED'", Integer.class, missionId);
        if (queued == null || queued == 0) {
            throw new IllegalArgumentException("Misi tidak aktif atau tidak ditemukan");
        }
        var row = db.queryForList("SELECT request_code, room_code FROM t_mission WHERE id=?", missionId).get(0);
        markCancelled(missionId, userName);
        broadcastCancelled(missionId, Objects.toString(row.get("request_code"), ""),
                resolveWardCode((String) row.get("room_code")), "Misi antrian dibatalkan oleh pengguna");
        return Map.of("missionId", missionId, "cancelled", true);
    }

    private void markCancelled(UUID missionId, String userName) {
        inMissionTransaction(() -> {
            db.update("UPDATE t_mission SET status='CANCELLED', updated_at=now() WHERE id=?", missionId);
            db.update("INSERT INTO h_mission_event(mission_id, status, source, message) VALUES (?, 'CANCELLED', 'PERAWAT', ?)",
                    missionId, "Misi dibatalkan oleh Perawat: " + userName);
            db.update("INSERT INTO h_access_audit(actor,action,target_type,target_id,outcome) " +
                    "VALUES (?,'MISSION_CANCEL','MISSION',?,'ACCEPTED')", userName, missionId.toString());
            if (outboundSync != null) outboundSync.enqueueMission(missionId, "CANCELLED",
                    "[SIMULASI] Misi pengantaran dibatalkan.", null);
        });
    }

    private void broadcastCancelled(UUID missionId, String requestCode, String wardCode, String message) {
        wsHandler.broadcast("MISSION_EVENT", Map.of(
                "missionId", missionId,
                "status", "CANCELLED",
                "message", message,
                "simulated", true,
                "requestCode", requestCode == null ? "" : requestCode,
                "wardCode", wardCode == null ? "" : wardCode
        ));
    }

    // ---- Perintah downlink (kontrak docs/api-contracts/robot-command.md) ----

    @Override
    public synchronized void executeCommand(UUID commandId, String robotId, String command, String userName, Map<String, Object> params) {
        // Insert dengan PK commandId: perintah ulang diabaikan, bukan dieksekusi dua kali (kontrak §5).
        try {
            db.update("INSERT INTO t_robot_command(command_id, robot_id, command, params, user_name) VALUES (?, ?, ?, ?::jsonb, ?)",
                    commandId, robotId, command, writeJson(params), userName);
        } catch (DuplicateKeyException e) {
            return;
        }
        if (!this.robotId.equals(robotId)) {
            finishCommand(commandId, robotId, "REJECTED", "UNKNOWN_ROBOT"); // terdaftar di m_robot, bukan robot simulasi
            throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.NOT_FOUND, "UNKNOWN_ROBOT");
        }

        try {
            validateCommand(command, params);
        } catch (IllegalStateException e) {
            finishCommand(commandId, robotId, "REJECTED", "ROBOT_BUSY");
            throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.CONFLICT, "ROBOT_BUSY");
        } catch (IllegalArgumentException e) {
            finishCommand(commandId, robotId, "REJECTED", "INVALID_PARAMS");
            throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.BAD_REQUEST, "INVALID_PARAMS");
        } catch (Exception e) {
            finishCommand(commandId, robotId, "REJECTED", "EXECUTION_ERROR");
            throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE, "EXECUTION_ERROR");
        }

        wsHandler.publishCommand("ROBOT_COMMAND", Map.of(
                "commandId", commandId, "robotId", robotId, "command", command,
                "issuedBy", userName == null ? "" : userName,
                "params", params == null ? Map.of() : params));

        String reason = "";
        org.springframework.http.HttpStatus rejectionStatus = org.springframework.http.HttpStatus.BAD_REQUEST;
        try {
            switch (command) {
                case "CMD_CANCEL_MISSION" -> {
                    UUID missionId = parseUuid(params == null ? null : params.get("missionId"));
                    if (missionId == null) throw new IllegalArgumentException("missionId wajib UUID");
                    cancelMission(missionId, userName);
                }
                case "CMD_RETURN_TO_DOCK" -> {
                    UUID dockId = parseUuid(params == null ? null : params.get("waypointId"));
                    if (dockId == null) throw new IllegalArgumentException("waypointId wajib UUID");
                    // Kontrak perintah tetap tegas: robot yang sedang bertugas menolak pulang ke dock
                    // (antrian hanya berlaku untuk POST /missions, bukan perintah downlink).
                    if (!"IDLE".equals(status)) {
                        throw new IllegalStateException("Robot NEVO-01 sedang menjalankan misi aktif lain");
                    }
                    // Perjalanan teknis tanpa room/request/pasien; tidak menghasilkan intent delivery SIMRS.
                    dispatchMission(dockId, null, userName, null, null, null, null, null, "RETURN_HOME", null, null);
                }
                case "CMD_SET_SPEED" -> {
                    double next = number(params, "speed");
                    if (next < 0 || next > 2.0) throw new IllegalArgumentException("speed harus 0..2 m/s");
                    configuredSpeed = next;
                    if ("NAVIGATING".equals(status)) speed = next;
                }
                case "CMD_TELEOP_DRIVE" -> {
                    if (!"IDLE".equals(status)) throw new IllegalStateException("Robot sedang menjalankan misi aktif");
                    double nextLinear = number(params, "linear");
                    double nextAngular = number(params, "angular");
                    if (Math.abs(nextLinear) > 1.0 || Math.abs(nextAngular) > 2.0) {
                        throw new IllegalArgumentException("teleop di luar batas");
                    }
                    teleopLinear = nextLinear;
                    teleopAngular = nextAngular;
                    currentYaw += teleopAngular * 0.5;
                    currentX += Math.cos(currentYaw) * teleopLinear * 0.5;
                    currentY += Math.sin(currentYaw) * teleopLinear * 0.5;
                }
                default -> throw new IllegalArgumentException("Perintah tidak dikenal: " + command);
            }
        } catch (IllegalStateException e) {
            reason = "ROBOT_BUSY"; // misi aktif sedang berjalan
            rejectionStatus = org.springframework.http.HttpStatus.CONFLICT;
            log.info("Perintah {} robot {} ditolak: {}", command, robotId, e.getMessage());
        } catch (IllegalArgumentException e) {
            reason = "INVALID_PARAMS"; // missionId/waypointId salah atau perintah tidak dikenal
            log.warn("Perintah {} robot {} ditolak: {}", command, robotId, e.getMessage());
        } catch (Exception e) {
            reason = "EXECUTION_ERROR";
            rejectionStatus = org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE;
            log.error("Eksekusi command simulasi {} gagal", command, e);
        }
        finishCommand(commandId, robotId, reason.isEmpty() ? "OK" : "REJECTED", reason);
        if (!reason.isEmpty()) {
            throw new org.springframework.web.server.ResponseStatusException(rejectionStatus, reason);
        }
    }

    private void validateCommand(String command, Map<String, Object> params) {
        switch (command) {
            case "CMD_CANCEL_MISSION" -> {
                UUID missionId = parseUuid(params == null ? null : params.get("missionId"));
                if (missionId == null) throw new IllegalArgumentException("missionId wajib UUID");
                if (!missionId.equals(activeMissionId)) {
                    Integer queued = db.queryForObject("SELECT count(*) FROM t_mission WHERE id=? AND status='QUEUED'", Integer.class, missionId);
                    if (queued == null || queued == 0) throw new IllegalArgumentException("Misi tidak aktif atau tidak ditemukan");
                }
            }
            case "CMD_RETURN_TO_DOCK" -> {
                UUID waypointId = parseUuid(params == null ? null : params.get("waypointId"));
                if (waypointId == null) throw new IllegalArgumentException("waypointId wajib UUID");
                if (!"IDLE".equals(status)) throw new IllegalStateException("Robot sedang menjalankan misi aktif");
                loadTarget(waypointId);
            }
            case "CMD_SET_SPEED" -> {
                double value = number(params, "speed");
                if (value < 0 || value > 2.0) throw new IllegalArgumentException("speed harus 0..2 m/s");
            }
            case "CMD_TELEOP_DRIVE" -> {
                if (!"IDLE".equals(status)) throw new IllegalStateException("Robot sedang menjalankan misi aktif");
                double linear = number(params, "linear"), angular = number(params, "angular");
                if (Math.abs(linear) > 1.0 || Math.abs(angular) > 2.0)
                    throw new IllegalArgumentException("teleop di luar batas");
            }
            default -> throw new IllegalArgumentException("Perintah tidak dikenal: " + command);
        }
    }

    private void finishCommand(UUID commandId, String robotId, String result, String reason) {
        db.update("UPDATE t_robot_command SET status=?, reason_code=?, finished_at=now() WHERE command_id=?", result, reason, commandId);
        wsHandler.publishCommand("ROBOT_COMMAND_RESULT", Map.of(
                "commandId", commandId, "robotId", robotId, "result", result, "reason", reason));
    }

    private static double number(Map<String, Object> params, String key) {
        Object raw = params == null ? null : params.get(key);
        if (raw instanceof Number n) return n.doubleValue();
        try { return Double.parseDouble(Objects.toString(raw)); }
        catch (Exception e) { throw new IllegalArgumentException(key + " wajib angka"); }
    }

    private static UUID parseUuid(Object raw) {
        try {
            return raw == null ? null : UUID.fromString(Objects.toString(raw));
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private String writeJson(Map<String, Object> params) {
        try {
            return json.writeValueAsString(params == null ? Map.of() : params);
        } catch (Exception e) {
            return "{}";
        }
    }

    /**
     * Periodic simulation ticker running every 500 ms.
     * Moves robot smoothly along line to waypoint and broadcasts telemetry.
     */
    @Scheduled(fixedRate = 500)
    public void simulationTick() {
        if ("IDLE".equals(status)) {
            try { startNextQueued(); }
            catch (Exception ex) { log.warn("Antrian simulasi belum dapat diaktifkan: {}", ex.getClass().getSimpleName()); }
        }
        if ("NAVIGATING".equals(status) && activeMissionId != null) {
            double dx = targetX - currentX;
            double dy = targetY - currentY;
            double distRemaining = Math.hypot(dx, dy);

            // Calculate angle towards target
            double angle = Math.atan2(dy, dx);
            currentYaw = angle;

            // Move step: speed (0.55 m/s) * 0.5s = ~0.275m
            double step = Math.min(speed * 0.5, distRemaining);
            currentX += Math.cos(angle) * step;
            currentY += Math.sin(angle) * step;
            traveledDistance += step;

            // Slight battery consumption
            battery = Math.max(battery - 0.02, 10.0);

            int progress = totalDistance > 0 ? (int) Math.min(Math.round((traveledDistance / totalDistance) * 100), 99) : 95;

            // Check arrival
            if (distRemaining <= 0.15) {
                auditActiveApproval();
                currentX = targetX;
                currentY = targetY;
                currentYaw = targetYaw;
                status = "IDLE";
                speed = 0.0;
                UUID completedMissionId = activeMissionId;
                activeMissionId = null;

                inMissionTransaction(() -> {
                    db.update("UPDATE t_mission SET status='SUCCEEDED', updated_at=now() WHERE id=?", completedMissionId);
                    db.update("INSERT INTO h_mission_event(mission_id, status, source, message) VALUES (?, 'SUCCEEDED', 'SIMULATED_ROBOT', ?)",
                            completedMissionId, "[SIMULASI] Robot berhasil tiba di titik tujuan.");
                    if (outboundSync != null) outboundSync.enqueueMission(completedMissionId,
                            "MOCK_ARRIVED_AT_ROOM", "[SIMULASI] Robot tiba di ruang; serah-terima memerlukan scan manusia.",
                            missionCompartment(completedMissionId));
                });

                wsHandler.broadcast("MISSION_EVENT", Map.of(
                        "missionId", completedMissionId,
                        "status", "SUCCEEDED",
                        "progress", 100,
                        "message", "Robot berhasil tiba di lokasi tujuan",
                        "simulated", true,
                        "requestCode", activeRequestCode,
                        "wardCode", activeWardCode
                ));

                // The durable worker performs mock arrival write-back after commit.
                activeRequestCode = "";
                activeWardCode = "";

                // Misi antrian berikutnya (bila ada) langsung mengambil alih.
                startNextQueued();
            } else {
                wsHandler.broadcast("MISSION_EVENT", Map.of(
                        "missionId", activeMissionId,
                        "status", "EXECUTING",
                        "progress", progress,
                        "currentPose", Map.of("x", currentX, "y", currentY, "yaw", currentYaw),
                        "simulated", true,
                        "requestCode", activeRequestCode,
                        "wardCode", activeWardCode
                ));
            }
        }

        // Broadcast telemetry heartbeat
        wsHandler.broadcast("TELEMETRY", getRobotState());
    }
}

package id.nevo.monitoring;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;
import java.security.MessageDigest;
import java.util.*;

/** Validates a patient manifest against live SIMRS placement and the active ROS map. */
@Service
public class MissionPlanningService {
    private final JdbcTemplate db;
    private final SimrsClientService simrs;
    private final SimulatedRobotService simulator;
    private final TransactionTemplate transactions;
    private final RealMissionService real;

    public MissionPlanningService(JdbcTemplate db, SimrsClientService simrs,
                                  ObjectProvider<SimulatedRobotService> simulator,
                                  PlatformTransactionManager transactionManager) {
        this(db, simrs, simulator, transactionManager, null);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public MissionPlanningService(JdbcTemplate db, SimrsClientService simrs,
                                  ObjectProvider<SimulatedRobotService> simulator,
                                  PlatformTransactionManager transactionManager,
                                  ObjectProvider<RealMissionService> real) {
        this.db = db;
        this.simrs = simrs;
        this.simulator = simulator.getIfAvailable();
        this.transactions = new TransactionTemplate(transactionManager);
        this.real = real == null ? null : real.getIfAvailable();
    }

    public Map<String, Object> dispatch(ManifestRequest request, String userName) {
        return dispatchInternal(request, userName, null, null);
    }

    Map<String, Object> dispatchScheduled(ManifestRequest request, String userName, UUID scheduleId, UUID leaseOwner) {
        return dispatchInternal(request, userName, scheduleId, leaseOwner);
    }

    /** Adapter `real` (ROBOT_MODE=real): manifest diteruskan ke RealMissionService; jadwal tetap khusus simulator. */
    private Map<String, Object> dispatchReal(ManifestRequest request, String userName, UUID scheduleId) {
        if (scheduleId != null) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Jadwal misi hanya tersedia untuk lifecycle simulator");
        if (blank(request.robotId())) throw bad("Robot target wajib diisi");
        UUID requestId = request.requestId();
        String fingerprint = requestId == null ? null : fingerprint(request);
        if (requestId != null) {
            DispatchOutcome previous = existingRequest(requestId, fingerprint);
            if (previous != null) return response(previous, "ALREADY_ACCEPTED");
        }
        real.requireDispatchable(request.robotId());
        validateShape(request.items(), real.getCompartmentCount());
        List<PreparedItem> prepared = new ArrayList<>();
        for (ManifestItem item : request.items()) prepared.add(validateLive(item));
        UUID manifestId = UUID.randomUUID();
        List<RealMissionService.Stop> stops = new ArrayList<>();
        for (PreparedItem p : prepared) stops.add(new RealMissionService.Stop(p.waypointId(), p.roomCode(), p.bedId(),
                p.patientMrn(), p.requestCode(), p.compartmentNo(), p.placementUpdatedAt(), p.source(), p.requestCodes()));
        // Kirim ulang obat yang sudah tiba boleh; klik ganda dan dua perawat bersamaan tidak boleh membuat dua perjalanan.
        // Perintah ke robot dikirim setelah commit supaya ACK robot selalu menemukan misinya.
        RealMissionService.Prepared ready = transactions.execute(ignored -> {
            db.query("SELECT pg_advisory_xact_lock(hashtext(?))", (rs, n) -> 0, "real-dispatch");
            if (requestId != null && db.update("INSERT INTO t_manifest_request(request_id,payload_fingerprint,manifest_id,robot_id,activation_status) " +
                    "VALUES (?,?,?,?,'REQUESTED') ON CONFLICT (request_id) DO NOTHING", requestId, fingerprint, manifestId, request.robotId()) == 0) return null;
            real.requireDispatchable(request.robotId());
            real.requireNotOnTheWay(stops);
            return real.prepareManifest(request.robotId(), stops, userName, manifestId);
        });
        if (ready == null) return response(existingRequest(requestId, fingerprint), "ALREADY_ACCEPTED");
        try {
            return real.sendManifest(request.robotId(), ready, userName, manifestId);
        } catch (ResponseStatusException e) {
            // Perintah tidak sampai: lepaskan klaim agar tombol Kirim bisa dicoba lagi.
            if (requestId != null) db.update("DELETE FROM t_manifest_request WHERE request_id=? AND manifest_id=?", requestId, manifestId);
            throw e;
        }
    }

    private Map<String, Object> dispatchInternal(ManifestRequest request, String userName,
                                                  UUID scheduleId, UUID leaseOwner) {
        if (simulator == null && real == null) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Dispatch manifest hanya tersedia ketika adapter navigasi mendukung lifecycle misi");
        if (request == null || request.items() == null || request.items().isEmpty()) throw bad("Manifest tidak boleh kosong");
        if (simulator == null) return dispatchReal(request, userName, scheduleId);
        if (!Objects.equals(request.robotId(), simulator.getRobotState().get("robotId"))) throw bad("Robot target tidak valid");
        String fingerprint = request.requestId() == null ? null : fingerprint(request);
        if (request.requestId() != null) {
            if (scheduleId == null && !db.queryForList(
                    "SELECT id FROM t_scheduled_manifest WHERE request_id=?", request.requestId()).isEmpty())
                throw conflict("requestId terikat jadwal misi");
            DispatchOutcome previous = existingRequest(request.requestId(), fingerprint);
            if (previous != null) return response(previous, "ALREADY_ACCEPTED");
        }
        if (!"IDLE".equals(simulator.getRobotState().get("status"))) throw conflict("Robot belum siap menerima manifest baru");

        int compartmentCount = simulator != null ? simulator.getCompartmentCount() : real.getCompartmentCount();
        validateShape(request.items(), compartmentCount);
        List<PreparedItem> prepared = new ArrayList<>();
        for (ManifestItem item : request.items()) prepared.add(validateLive(item));

        UUID manifestId = UUID.randomUUID();
        DispatchOutcome outcome = transactions.execute(ignored -> {
            if (request.requestId() != null) {
                db.query("SELECT pg_advisory_xact_lock(hashtext(?))", (rs, n) -> 0,
                        request.requestId().toString());
                var schedules = db.queryForList("SELECT id,state,lease_owner,created_by,payload_fingerprint " +
                        "FROM t_scheduled_manifest WHERE request_id=?", request.requestId());
                if (scheduleId == null && !schedules.isEmpty()) throw conflict("requestId terikat jadwal misi");
                if (scheduleId != null && (schedules.size() != 1 ||
                        !scheduleId.equals(schedules.get(0).get("id")) ||
                        !leaseOwner.equals(schedules.get(0).get("lease_owner")) ||
                        !"ACTIVATION_PENDING".equals(schedules.get(0).get("state")) ||
                        !userName.equals(schedules.get(0).get("created_by")) ||
                        !fingerprint.equals(schedules.get(0).get("payload_fingerprint"))))
                    throw conflict("Klaim aktivasi jadwal tidak sah");
                int claimed = db.update("INSERT INTO t_manifest_request(request_id,payload_fingerprint,manifest_id,robot_id) " +
                                "VALUES (?,?,?,?) ON CONFLICT (request_id) DO NOTHING",
                        request.requestId(), fingerprint, manifestId, request.robotId());
                if (claimed == 0) return existingRequest(request.requestId(), fingerprint);
            }
            List<Map<String, Object>> created = new ArrayList<>();
            for (int i = 0; i < prepared.size(); i++) {
                PreparedItem item = prepared.get(i);
                Map<String, Object> mission = new LinkedHashMap<>(simulator.enqueueManifestMission(
                        item.waypointId(), item.roomCode(), userName, item.requestCode(), item.compartmentNo(),
                        item.patientMrn(), item.bedId(), item.placementUpdatedAt(), item.source(), manifestId, i + 1));
                UUID missionId = (UUID) mission.get("missionId");
                for (String code : item.requestCodes()) {
                    // Serialize competing manifest claims for the same SIMRS request on PostgreSQL.
                    db.query("SELECT pg_advisory_xact_lock(hashtext(?))", (rs, n) -> 0, code);
                    Integer inUse = db.queryForObject(
                            "SELECT count(*) FROM t_mission_delivery_request r JOIN t_mission m ON m.id=r.mission_id " +
                                    "WHERE r.request_code=? AND m.status NOT IN ('CANCELLED','FAILED')", Integer.class, code);
                    if (inUse != null && inUse > 0) throw conflict("Request SIMRS sudah terkait workflow aktif");
                    db.update("INSERT INTO t_mission_delivery_request(mission_id,request_code,patient_mrn) VALUES (?,?,?)",
                            missionId, code, item.patientMrn());
                }
                mission.put("requestCodes", item.requestCodes());
                created.add(mission);
            }
            db.update("INSERT INTO h_access_audit(actor,action,target_type,target_id,outcome) " +
                    "VALUES (?,'MISSION_MANIFEST_CREATE','MANIFEST',?,'ACCEPTED')",
                    userName, manifestId.toString());
            return new DispatchOutcome(manifestId, created, false);
        });
        if (outcome == null) throw new IllegalStateException("Manifest transaction tidak menghasilkan respons");
        if (outcome.replayed()) return response(outcome, "ALREADY_ACCEPTED");
        String activationStatus = "REQUESTED";
        try { simulator.activateCommittedManifest(); }
        catch (Exception ignored) { activationStatus = "RETRY_PENDING"; /* committed queue remains durable */ }
        if (request.requestId() != null) {
            db.update("UPDATE t_manifest_request SET activation_status=? WHERE request_id=? " +
                            "AND activation_status NOT IN ('ACTIVE','RECONCILIATION_REQUIRED')",
                    activationStatus, request.requestId());
        }
        return response(outcome, activationStatus);
    }

    /** Validate an intent without creating a mission or activating the simulator. */
    public void validateForSchedule(ManifestRequest request) {
        if (simulator == null) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                "Jadwal hanya dapat disiapkan untuk lifecycle simulator yang tersedia");
        if (request == null || request.items() == null || request.items().isEmpty() || request.requestId() == null)
            throw bad("Manifest dan requestId wajib diisi");
        if (!Objects.equals(request.robotId(), simulator.getRobotState().get("robotId"))) throw bad("Robot target tidak valid");
        String registration = db.queryForObject("SELECT registration_status FROM m_robot WHERE robot_id=?",
                String.class, request.robotId());
        if (registration == null || "DISABLED".equals(registration) || "ARCHIVED".equals(registration))
            throw conflict("Robot tidak eligible untuk jadwal");
        validateShape(request.items(), simulator.getCompartmentCount());
        for (ManifestItem item : request.items()) validateLive(item);
    }

    private Map<String, Object> response(DispatchOutcome outcome, String activationStatus) {
        return Map.of("manifestId", outcome.manifestId(), "status", "ACCEPTED",
                "activationStatus", activationStatus, "missions", outcome.missions());
    }

    private DispatchOutcome existingRequest(UUID requestId, String fingerprint) {
        List<Map<String, Object>> rows = db.queryForList(
                "SELECT manifest_id,payload_fingerprint FROM t_manifest_request WHERE request_id=?", requestId);
        if (rows.isEmpty()) return null;
        if (!Objects.equals(fingerprint, rows.get(0).get("payload_fingerprint")))
            throw conflict("requestId sudah digunakan untuk payload manifest berbeda");
        UUID manifestId = (UUID) rows.get(0).get("manifest_id");
        List<Map<String, Object>> missions = db.queryForList(
                "SELECT m.id AS \"missionId\", m.robot_id AS \"robotId\", w.name AS \"targetWaypoint\", " +
                        "m.status::text AS status, m.simulated, dc.compartment_no AS \"compartmentNo\" " +
                        "FROM t_mission m LEFT JOIN m_waypoint w ON w.id=m.waypoint_id " +
                        "LEFT JOIN t_delivery_compartment dc ON dc.mission_id=m.id " +
                        "WHERE m.manifest_id=? ORDER BY m.manifest_sequence ASC, m.id ASC", manifestId);
        return new DispatchOutcome(manifestId, missions, true);
    }

    static String fingerprint(ManifestRequest request) {
        try {
            List<Object> canonical = new ArrayList<>();
            canonical.add(request.robotId());
            for (ManifestItem item : request.items()) {
                List<String> codes = new ArrayList<>(codes(item));
                Collections.sort(codes);
                canonical.add(Arrays.asList(item.patientMrn(), item.roomCode(), item.bedId(),
                        item.placementUpdatedAt(), item.waypointId(), item.compartmentNo(), codes));
            }
            byte[] payload = new ObjectMapper().writeValueAsBytes(canonical);
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(payload));
        } catch (Exception ex) {
            throw new IllegalStateException("Manifest fingerprint gagal", ex);
        }
    }

    static void validateShape(List<ManifestItem> items, int compartmentCount) {
        Set<String> patients = new HashSet<>();
        Set<Integer> compartments = new HashSet<>();
        Set<String> allRequests = new HashSet<>();
        for (ManifestItem item : items) {
            if (item == null || blank(item.patientMrn())) throw bad("Setiap item wajib memiliki MRN pasien");
            if (!patients.add(item.patientMrn().trim().toUpperCase(Locale.ROOT))) throw bad("Pasien yang sama tidak boleh ditambahkan dua kali");
            if (item.compartmentNo() == null || item.compartmentNo() < 0 || item.compartmentNo() >= compartmentCount) throw bad("Kompartemen tidak sesuai konfigurasi robot");
            if (!compartments.add(item.compartmentNo())) throw bad("Kompartemen tidak boleh digunakan lebih dari satu pasien");
            for (String code : codes(item)) if (!allRequests.add(code)) throw bad("Request SIMRS duplikat dalam manifest");
            if (item.waypointId() == null || blank(item.roomCode()) || blank(item.bedId()) || blank(item.placementUpdatedAt())) throw bad("Placement dan waypoint setiap pasien wajib lengkap");
        }
    }

    private PreparedItem validateLive(ManifestItem item) {
        final JsonNode root;
        try { root = simrs.getPatient(item.patientMrn().trim()); }
        catch (Exception ex) { throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Data pasien SIMRS tidak dapat diverifikasi"); }
        JsonNode patient = root.path("patient");
        // robotEligible dari SIMRS: ada pengantaran yang sudah dikirim ke robot DAN
        // (pasien menular ATAU petugas menulis alasan untuk pasien tidak menular).
        JsonNode eligibleFlag = patient.get("robotEligible");
        if (eligibleFlag == null || !eligibleFlag.isBoolean() || !eligibleFlag.asBoolean()) {
            throw conflict("Pasien tidak memiliki pengantaran yang dikirim ke robot, atau alasan/status menularnya tidak dapat diverifikasi. Muat ulang pasien dan tinjau manifest.");
        }
        if (!patient.path("active").asBoolean(false)) throw conflict("Pasien tidak memiliki placement rawat inap aktif");
        if (!root.path("activeDeliveries").isArray())
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Daftar request pasien SIMRS tidak dapat diverifikasi");
        String roomCode = patient.path("roomCode").asText("");
        String bedId = patient.path("bedId").asText("");
        String currentUpdatedAt = patient.path("placementUpdatedAt").asText("");
        if (!roomCode.equals(item.roomCode()) || !bedId.equals(item.bedId()) || !currentUpdatedAt.equals(item.placementUpdatedAt())) {
            throw conflict("Penempatan pasien berubah. Muat ulang pasien dan tinjau manifest.");
        }

        List<String> requestCodes = codes(item);
        if (requestCodes.isEmpty())
            throw conflict("Misi pengantaran memerlukan item obat SIMRS yang disetujui apoteker");
        for (String code : requestCodes) {
            boolean found = false;
            for (JsonNode delivery : root.path("activeDeliveries")) {
                if (code.equals(delivery.path("requestCode").asText()) &&
                        roomCode.equals(delivery.path("roomCode").asText()) &&
                        "APPROVED".equals(delivery.path("verificationStatus").asText()) &&
                        !delivery.path("prescriptionItemId").asText("").isBlank()) { found = true; break; }
            }
            if (!found) throw conflict("Request pengiriman SIMRS tidak lagi aktif untuk pasien/ruang");
        }

        Integer waypointCount = db.queryForObject(
                "SELECT count(*) FROM m_waypoint w JOIN m_mapping_import m ON m.id=w.map_id AND m.kind='ROS' AND m.active=true " +
                        "WHERE w.id=? AND w.enabled=true AND w.room_code=? AND w.bed_id=?",
                Integer.class, item.waypointId(), roomCode, bedId);
        if (waypointCount == null || waypointCount != 1) throw conflict("Waypoint kasur pasien belum dikonfigurasi pada peta ROS aktif");

        Instant placement;
        try { placement = Instant.parse(currentUpdatedAt); }
        catch (Exception ex) { throw conflict("Timestamp placement pasien tidak valid"); }
        return new PreparedItem(item.waypointId(), roomCode, bedId, item.patientMrn().trim(),
                requestCodes.get(0), requestCodes,
                item.compartmentNo(), placement, "SIMRS_REQUEST");
    }

    private static List<String> codes(ManifestItem item) {
        if (item == null) return List.of();
        List<String> raw = item.requestCodes() == null ? List.of() : item.requestCodes();
        if (raw.isEmpty() && !blank(item.requestCode())) raw = List.of(item.requestCode());
        List<String> result = new ArrayList<>();
        for (String code : raw) {
            if (blank(code) || !code.trim().matches("[A-Za-z0-9._:-]{1,160}")) throw bad("requestCode tidak valid");
            String normalized = code.trim();
            if (result.contains(normalized)) throw bad("Request SIMRS duplikat dalam stop");
            result.add(normalized);
        }
        if (!blank(item.requestCode()) && !result.isEmpty() && !result.contains(item.requestCode().trim()))
            throw bad("requestCode legacy tidak cocok dengan requestCodes");
        return List.copyOf(result);
    }

    private static boolean blank(String value) { return value == null || value.isBlank(); }
    private static ResponseStatusException bad(String message) { return new ResponseStatusException(HttpStatus.BAD_REQUEST, message); }
    private static ResponseStatusException conflict(String message) { return new ResponseStatusException(HttpStatus.CONFLICT, message); }

    public record ManifestRequest(String robotId, List<ManifestItem> items, UUID requestId) {
        public ManifestRequest(String robotId, List<ManifestItem> items) { this(robotId, items, null); }
    }
    public record ManifestItem(String patientMrn, String roomCode, String bedId, String placementUpdatedAt,
                               UUID waypointId, Integer compartmentNo, String requestCode, List<String> requestCodes) {
        public ManifestItem(String patientMrn, String roomCode, String bedId, String placementUpdatedAt,
                            UUID waypointId, Integer compartmentNo, String requestCode) {
            this(patientMrn, roomCode, bedId, placementUpdatedAt, waypointId, compartmentNo, requestCode, null);
        }
    }
    private record PreparedItem(UUID waypointId, String roomCode, String bedId, String patientMrn,
                                String requestCode, List<String> requestCodes, Integer compartmentNo,
                                Instant placementUpdatedAt, String source) { }
    private record DispatchOutcome(UUID manifestId, List<Map<String, Object>> missions, boolean replayed) { }
}

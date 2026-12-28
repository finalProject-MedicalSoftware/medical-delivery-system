package id.nevo.monitoring;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;
import java.util.*;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Siklus misi pengantaran untuk robot FISIK (ROBOT_MODE=real). Menggantikan SimulatedRobotService
 * di jalur manifest: satu manifest = satu perintah OP ke robot (tray_tasks berurutan), lalu
 * status misi digerakkan oleh uplink robot yang diteruskan gateway ke /internal/robot-events:
 *   ACK OP ENQUEUED -> EXECUTING + SIMRS IN_TRANSIT
 *   GOAL_COMPLETE n -> misi ke-n SUCCEEDED + SIMRS ARRIVED_AT_ROOM (serah-terima tetap oleh manusia)
 *                      + BRIEF ke tablet HMI (obat dari cache SIMRS + letak tray/kompartemen)
 * Pemetaan: GOAL_COMPLETE.sequence = manifest_sequence (robot menomori tray_tasks dari 1).
 */
@Service
@ConditionalOnExpression("'${nevo.robot.mode:sim}' == 'real'")
public class RealMissionService {
    private static final Logger log = LoggerFactory.getLogger(RealMissionService.class);
    private static final String ACTIVE = "('BACKEND_ACCEPTED','ROBOT_ACKNOWLEDGED','EXECUTING')";

    /** Satu tujuan hasil validasi MissionPlanningService. */
    public record Stop(UUID waypointId, String roomCode, String bedId, String patientMrn, String requestCode,
                       Integer compartmentNo, Instant placementUpdatedAt, String source, List<String> requestCodes) {
        public Stop(UUID waypointId, String roomCode, String bedId, String patientMrn, String requestCode,
                    Integer compartmentNo, Instant placementUpdatedAt, String source) {
            this(waypointId, roomCode, bedId, patientMrn, requestCode, compartmentNo, placementUpdatedAt, source, List.of());
        }

        /** Semua request SIMRS di kompartemen ini (1 pasien = 1 kompartemen, boleh banyak obat). */
        List<String> allRequestCodes() {
            if (requestCodes != null && !requestCodes.isEmpty()) return requestCodes;
            return requestCode == null ? List.of() : List.of(requestCode);
        }
    }

    private static final ObjectMapper JSON = new ObjectMapper();

    /** Tata letak fisik: tray 1 = atas; compartmentNo 0..(n-1) -> tray = no/per+1, kompartemen = no%per+1 (kiri ke kanan). */
    @Value("${nevo.robot.compartments-per-tray:6}")
    private int compartmentsPerTray = 6;

    /**
     * Robot berputar 180° di tujuan tanpa mengubah kode navigasi: tiap stop k dikirim sebagai dua goal,
     * 2k-1 (datang, menghadap depan) dan 2k (posisi sama, yaw + π). Matikan lewat ROBOT_TURN_AT_DESTINATION=false.
     */
    @Value("${nevo.robot.turn-at-destination:false}")
    private boolean turnAtDestination;

    private final JdbcTemplate db;
    private final InternalPublisher publisher;
    private final SimrsClientService simrs;
    private final int compartmentCount;
    private final int missionTimeoutMinutes;
    private final String homeBase;
    private final ExecutorService simrsWriter = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "real-mission-simrs-writer");
        t.setDaemon(true);
        return t;
    });

    public RealMissionService(JdbcTemplate db, InternalPublisher publisher, SimrsClientService simrs,
                              @Value("${nevo.robot.compartment-count:6}") int compartmentCount,
                              @Value("${nevo.robot.mission-timeout-minutes:60}") int missionTimeoutMinutes,
                              @Value("${nevo.robot.home-base:}") String homeBase) {
        this.db = db;
        this.publisher = publisher;
        this.simrs = simrs;
        this.compartmentCount = compartmentCount;
        this.missionTimeoutMinutes = missionTimeoutMinutes;
        this.homeBase = homeBase;
    }

    public int getCompartmentCount() { return compartmentCount; }

    /** Robot harus terdaftar VERIFIED dan tidak sedang menjalankan misi lain. */
    public void requireDispatchable(String robotId) {
        List<String> reg = db.queryForList("SELECT registration_status FROM m_robot WHERE robot_id=?", String.class, robotId);
        if (reg.isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Robot tidak terdaftar");
        if (!"VERIFIED".equals(reg.get(0))) throw new ResponseStatusException(HttpStatus.CONFLICT, "Robot belum terverifikasi untuk operasi fisik");
        // Misi macet (robot mati/restart) tidak boleh mengunci robot selamanya.
        db.update("UPDATE t_mission SET status='UNKNOWN', updated_at=now() WHERE robot_id=? AND status IN " + ACTIVE +
                " AND updated_at < now() - make_interval(mins => ?)", robotId, missionTimeoutMinutes);
        Integer busy = db.queryForObject("SELECT count(*) FROM t_mission WHERE robot_id=? AND status IN " + ACTIVE, Integer.class, robotId);
        if (busy != null && busy > 0) throw new ResponseStatusException(HttpStatus.CONFLICT, "Robot masih menjalankan misi sebelumnya");
    }

    /** Permintaan obat yang sedang dibawa robot mana pun tidak boleh dikirim lagi sebelum perjalanannya selesai. */
    void requireNotOnTheWay(List<Stop> stops) {
        for (Stop s : stops) for (String code : s.allRequestCodes()) {
            Integer running = db.queryForObject("SELECT count(*) FROM t_mission_delivery_request r JOIN t_mission m ON m.id=r.mission_id " +
                    "WHERE r.request_code=? AND m.status IN " + ACTIVE, Integer.class, code);
            if (running != null && running > 0) throw new ResponseStatusException(HttpStatus.CONFLICT, "Obat ini sedang diantar robot. Tunggu sampai tiba atau batalkan misinya.");
        }
    }

    record Prepared(List<UUID> ids, List<Map<String, Object>> missions, List<Map<String, Object>> trayTasks) { }

    /** Buat misi tiap tujuan lalu kirim SATU perintah OP ke robot lewat gateway. */
    public Map<String, Object> dispatchManifest(String robotId, List<Stop> stops, String userName, UUID manifestId) {
        return sendManifest(robotId, prepareManifest(robotId, stops, userName, manifestId), userName, manifestId);
    }

    /** Hanya menulis database; aman dijalankan di dalam transaksi. */
    Prepared prepareManifest(String robotId, List<Stop> stops, String userName, UUID manifestId) {
        List<Map<String, Object>> missions = new ArrayList<>();
        List<Map<String, Object>> trayTasks = new ArrayList<>();
        List<UUID> ids = new ArrayList<>();
        for (int i = 0; i < stops.size(); i++) {
            Stop s = stops.get(i);
            Map<String, Object> wp = db.queryForList("SELECT name, x, y, yaw FROM m_waypoint WHERE id=?", s.waypointId())
                    .stream().findFirst().orElseThrow(() -> new IllegalArgumentException("Waypoint tidak ditemukan"));
            UUID missionId = UUID.randomUUID();
            ids.add(missionId);
            db.update("INSERT INTO t_mission(id, robot_id, waypoint_id, room_code, created_by, status, request_code, simulated, manifest_id, manifest_sequence, patient_mrn, bed_id, placement_updated_at, mission_source, created_at, updated_at) " +
                            "VALUES (?, ?, ?, ?, ?, 'SUBMITTED', ?, false, ?, ?, ?, ?, ?, ?, now(), now())",
                    missionId, robotId, s.waypointId(), s.roomCode(), userName, s.requestCode(), manifestId, i + 1, s.patientMrn(), s.bedId(),
                    s.placementUpdatedAt() == null ? null : java.sql.Timestamp.from(s.placementUpdatedAt()), s.source());
            event(missionId, "SUBMITTED", "OPERATOR", "Diajukan oleh " + userName);
            db.update("UPDATE t_mission SET status='BACKEND_ACCEPTED', updated_at=now() WHERE id=?", missionId);
            event(missionId, "BACKEND_ACCEPTED", "BACKEND", "Data pasien dan tujuan sudah diperiksa");
            if (s.patientMrn() != null) {
                for (String code : s.allRequestCodes()) {
                    db.update("INSERT INTO t_mission_delivery_request(mission_id,request_code,patient_mrn) VALUES (?,?,?) ON CONFLICT DO NOTHING",
                            missionId, code, s.patientMrn());
                }
            }
            if (s.compartmentNo() != null) {
                db.update("INSERT INTO t_delivery_compartment(id, mission_id, compartment_no, patient_mrn, filled_at) VALUES (?, ?, ?, ?, now())",
                        UUID.randomUUID(), missionId, s.compartmentNo(), s.patientMrn());
            }
            Map<String, Object> dest = new LinkedHashMap<>();
            dest.put("x", ((Number) wp.get("x")).doubleValue());
            dest.put("y", ((Number) wp.get("y")).doubleValue());
            dest.put("yaw", ((Number) wp.get("yaw")).doubleValue());
            trayTasks.add(Map.of("tray", s.compartmentNo() == null ? 0 : s.compartmentNo(), "dest", dest, "goalId", i + 1));
            if (turnAtDestination) {
                double yaw = (double) dest.get("yaw") + Math.PI;
                Map<String, Object> turned = new LinkedHashMap<>(dest);
                turned.put("yaw", Math.atan2(Math.sin(yaw), Math.cos(yaw)));
                trayTasks.add(Map.of("tray", s.compartmentNo() == null ? 0 : s.compartmentNo(), "dest", turned, "goalId", i + 1));
            }
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("missionId", missionId);
            m.put("robotId", robotId);
            m.put("targetWaypoint", wp.get("name"));
            m.put("targetCoordinates", dest);
            m.put("compartmentNo", s.compartmentNo());
            m.put("status", "BACKEND_ACCEPTED");
            m.put("simulated", false);
            missions.add(m);
        }
        return new Prepared(ids, missions, trayTasks);
    }

    Map<String, Object> sendManifest(String robotId, Prepared prepared, String userName, UUID manifestId) {
        List<UUID> ids = prepared.ids();
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("trayTasks", prepared.trayTasks());
        Map<String, Object> home = parseHomeBase(homeBase);
        if (home != null) params.put("homeBase", home);
        try {
            publisher.publishCommandChecked(Map.of(
                    "commandId", UUID.randomUUID(), "robotId", robotId, "command", "CMD_DISPATCH_OP",
                    "issuedBy", userName == null ? "" : userName, "params", params));
        } catch (ResponseStatusException e) {
            for (UUID id : ids) {
                db.update("UPDATE t_mission SET status='FAILED', updated_at=now() WHERE id=?", id);
                event(id, "FAILED", "GATEWAY", "Perintah tidak sampai ke robot: " + e.getReason());
            }
            throw e;
        }
        for (UUID id : ids) event(id, "BACKEND_ACCEPTED", "GATEWAY", "Perintah dikirim ke robot " + label(robotId));
        return Map.of("manifestId", manifestId, "status", "ACCEPTED", "missions", prepared.missions());
    }

    /** Uplink robot (diteruskan gateway). Idempotent: hanya transisi dari status yang sesuai yang diproses. */
    public void onRobotEvent(String code, Map<String, Object> data) {
        if (code == null || data == null) return;
        String robotId = Objects.toString(data.get("robot_id"), "");
        if (robotId.isBlank()) return;
        switch (code) {
            case "ACK" -> {
                if (!"OP".equals(data.get("command_id"))) return;
                String status = Objects.toString(data.get("status"), "");
                if ("ENQUEUED".equals(status)) started(robotId);
                else if ("REJECTED".equals(status) || "IGNORED".equals(status)) failPending(robotId, "Robot menolak OP (" + status + ")");
            }
            case "GOAL_COMPLETE" -> {
                Object seq = data.get("sequence");
                if (seq instanceof Number n && n.intValue() >= 1) {
                    if (!turnAtDestination) arrived(robotId, n.intValue());
                    else if (n.intValue() % 2 == 1) arrived(robotId, (n.intValue() + 1) / 2);
                    else log.info("GOAL_COMPLETE seq={} robot={}: selesai berputar", n, robotId); // bukan pengantaran baru
                }
            }
            case "ERROR" -> {
                String msg = Objects.toString(data.get("error_message"), "");
                if (msg.startsWith("OP rejected")) failPending(robotId, "Robot menolak OP: " + msg);
                else note(robotId, "Robot melaporkan error " + data.get("error_code") + ": " + msg);
            }
            case "ROBOT_STUCK" -> note(robotId, "Robot tersangkut: " + data.get("reason"));
            case "PICKUP_CONFIRM" -> {
                Object seq = data.get("sequence");
                // Mode putar: seq ganjil hanya menyuruh robot berputar, bukan bukti obat diambil.
                if (seq instanceof Number n && (!turnAtDestination || n.intValue() % 2 == 0))
                    pickup(robotId, turnAtDestination ? n.intValue() / 2 : n.intValue(),
                            !Boolean.FALSE.equals(data.get("collected")), Objects.toString(data.get("method"), "UNKNOWN"));
            }
            case "HMI_ATTENTION" -> {
                // Nomor manifest (BRIEF.sequence), bukan nomor goal robot: jangan dibagi dua pada mode putar.
                if (Boolean.TRUE.equals(data.get("active")) && data.get("sequence") instanceof Number n)
                    attention(robotId, n.intValue(), Objects.toString(data.get("reason"), ""));
            }
            default -> { }
        }
    }

    /** Tablet meminta perawat datang. Hanya catatan + siaran; status misi dan SIMRS tidak berubah. */
    private void attention(String robotId, int sequence, String reason) {
        String message = switch (reason) {
            case "PICKUP_TIMEOUT" -> "Perlu tindak lanjut: obat belum diambil sampai batas waktu; robot tetap menunggu perawat";
            case "IDENTITY_BLOCKED" -> "Perlu tindak lanjut: gelang pasien tidak cocok; perawat diminta datang ke robot";
            case "NURSE_REQUEST" -> "Pasien memanggil perawat dari tablet robot";
            default -> null;
        };
        if (message == null) return;
        List<Map<String, Object>> rows = db.queryForList(
                "SELECT id, request_code, room_code FROM t_mission WHERE robot_id=? AND status='SUCCEEDED' AND manifest_sequence=? " +
                        "AND updated_at > now() - interval '2 hours' ORDER BY updated_at DESC LIMIT 1", robotId, sequence);
        if (rows.isEmpty()) { log.info("HMI_ATTENTION seq={} robot={} tanpa misi yang baru tiba; diabaikan", sequence, robotId); return; }
        event((UUID) rows.get(0).get("id"), "SUCCEEDED", "HMI", message);
        broadcast(rows.get(0), "SUCCEEDED", message);
    }

    /** Operator membatalkan: semua misi aktif robot jadi CANCELLED dan SIMRS diberi tahu. */
    public void cancelActive(String robotId, String userName) {
        for (Map<String, Object> m : activeMissions(robotId, ACTIVE)) {
            UUID id = (UUID) m.get("id");
            db.update("UPDATE t_mission SET status='CANCELLED', updated_at=now() WHERE id=?", id);
            event(id, "CANCELLED", "OPERATOR", "Misi dibatalkan oleh " + userName);
            broadcast(m, "CANCELLED", "Misi dibatalkan oleh operator");
            postSimrs(id, (String) m.get("request_code"), "CANCELLED", "Misi pengantaran dibatalkan oleh operator " + userName, null);
        }
    }

    /**
     * Perawat membatalkan misi aktif (mode real). Mengembalikan robot_id; null bila misi tidak ada/tidak aktif.
     * Robot mengosongkan seluruh antrean saat INTERRUPT_CONFIRM, jadi tujuan lain dalam manifest yang sama ikut dibatalkan;
     * bila tidak, sisanya menggantung EXECUTING dan mengunci robot sampai batas waktu.
     */
    public String cancelMission(UUID missionId, String userName) {
        List<Map<String, Object>> rows = db.queryForList(
                "SELECT id, robot_id, request_code, room_code, manifest_id FROM t_mission WHERE id=? AND status IN " + ACTIVE, missionId);
        if (rows.isEmpty()) return null;
        Map<String, Object> m = rows.get(0);
        if (!cancelOne(m, userName)) return null;
        if (m.get("manifest_id") != null) {
            for (Map<String, Object> sibling : db.queryForList(
                    "SELECT id, robot_id, request_code, room_code FROM t_mission WHERE manifest_id=? AND status IN " + ACTIVE +
                            " ORDER BY manifest_sequence", m.get("manifest_id"))) cancelOne(sibling, userName);
        }
        return (String) m.get("robot_id");
    }

    private boolean cancelOne(Map<String, Object> m, String userName) {
        UUID id = (UUID) m.get("id");
        if (db.update("UPDATE t_mission SET status='CANCELLED', updated_at=now() WHERE id=? AND status IN " + ACTIVE, id) == 0) return false;
        event(id, "CANCELLED", "OPERATOR", "Misi dibatalkan oleh " + userName);
        broadcast(m, "CANCELLED", "Misi dibatalkan oleh perawat");
        postSimrs(id, (String) m.get("request_code"), "CANCELLED", "Misi pengantaran dibatalkan oleh " + userName, null);
        return true;
    }

    private void started(String robotId) {
        for (Map<String, Object> m : activeMissions(robotId, "('BACKEND_ACCEPTED','ROBOT_ACKNOWLEDGED')")) {
            UUID id = (UUID) m.get("id");
            db.update("UPDATE t_mission SET status='ROBOT_ACKNOWLEDGED', updated_at=now() WHERE id=? AND status='BACKEND_ACCEPTED'", id);
            event(id, "ROBOT_ACKNOWLEDGED", "ROBOT", "Robot " + label(robotId) + " menerima rute");
            db.update("UPDATE t_mission SET status='EXECUTING', updated_at=now() WHERE id=?", id);
            event(id, "EXECUTING", "ROBOT", "Robot memulai navigasi");
            broadcast(m, "EXECUTING", "Robot memulai perjalanan");
            // SIMRS menolak IN_TRANSIT dari DELIVERY_REQUESTED; kalau sudah PENDING_INTEGRATION, 422 pertama ini tidak berdampak.
            postSimrs(id, (String) m.get("request_code"), "PENDING_INTEGRATION", "Robot " + label(robotId) + " mengambil permintaan pengantaran", null);
            postSimrs(id, (String) m.get("request_code"), "IN_TRANSIT", "Robot " + label(robotId) + " dalam perjalanan ke ruang " + m.get("room_code"), null);
        }
        publishRoute(robotId);
    }

    /**
     * ROUTE ke tablet HMI: ruangan tujuan tiap urutan misi yang masih EXECUTING ("Berjalan menuju ruangan X").
     * Hanya urutan + kode ruangan (tanpa MRN/nama). Best effort: gagal hanya dicatat, status misi tidak berubah.
     * Dipanggil saat robot mulai dan tiap kali tiba (menyegarkan sisa rute untuk tujuan berikutnya).
     */
    void publishRoute(String robotId) {
        try {
            List<Map<String, Object>> stops = new ArrayList<>();
            for (Map<String, Object> r : db.queryForList(
                    "SELECT manifest_sequence, room_code FROM t_mission WHERE robot_id=? AND status='EXECUTING' AND manifest_sequence IS NOT NULL AND room_code IS NOT NULL ORDER BY manifest_sequence", robotId)) {
                if (r.get("manifest_sequence") instanceof Number n && r.get("room_code") instanceof String room && !room.isBlank()) {
                    stops.add(Map.of("sequence", n.intValue(), "room", room));
                }
            }
            if (stops.isEmpty()) return;
            publisher.publishHmiRoute(Map.of("robot_id", robotId, "stops", stops));
        } catch (Exception e) {
            log.warn("ROUTE robot={} gagal: {}", robotId, e.getClass().getSimpleName());
        }
    }

    private void arrived(String robotId, int sequence) {
        List<Map<String, Object>> rows = db.queryForList(
                "SELECT m.id, m.request_code, m.room_code, (SELECT dc.compartment_no FROM t_delivery_compartment dc WHERE dc.mission_id=m.id ORDER BY dc.compartment_no LIMIT 1) AS compartment_no " +
                        "FROM t_mission m WHERE m.robot_id=? AND m.status='EXECUTING' AND m.manifest_sequence=? ORDER BY m.created_at DESC LIMIT 1", robotId, sequence);
        if (rows.isEmpty()) { log.info("GOAL_COMPLETE seq={} robot={} tanpa misi EXECUTING; diabaikan", sequence, robotId); return; }
        Map<String, Object> m = rows.get(0);
        UUID id = (UUID) m.get("id");
        if (db.update("UPDATE t_mission SET status='SUCCEEDED', updated_at=now() WHERE id=? AND status='EXECUTING'", id) == 0) return;
        event(id, "SUCCEEDED", "ROBOT", "Robot tiba di tujuan; menunggu serah-terima oleh manusia");
        broadcast(m, "SUCCEEDED", "Robot berhasil tiba di lokasi tujuan");
        Integer compartment = m.get("compartment_no") instanceof Number n ? n.intValue() : null;
        postSimrs(id, (String) m.get("request_code"), "ARRIVED_AT_ROOM", "Robot " + label(robotId) + " tiba di ruang " + m.get("room_code") + "; serah-terima oleh manusia.", compartment);
        publishBrief(robotId, sequence, id, (String) m.get("request_code"), compartment);
        publishRoute(robotId);
    }

    /**
     * BRIEF ke tablet HMI saat tiba: items[] + hmi.patient/scheduleUrl dari cache SIMRS untuk request misi ini,
     * plus letak {tray, compartment}. Best effort: gagal/data kosong hanya dicatat, status misi tidak berubah.
     * Tidak ada nama/MRN mentah (SIMRS sudah mengirim mrnHash + inisial).
     */
    void publishBrief(String robotId, int sequence, UUID missionId, String fallbackCode, Integer compartment) {
        try {
            List<String> codes = db.queryForList("SELECT request_code FROM t_mission_delivery_request WHERE mission_id=? ORDER BY request_code",
                    String.class, missionId);
            if (codes.isEmpty() && fallbackCode != null) codes = List.of(fallbackCode);
            List<Object> items = new ArrayList<>();
            JsonNode hmi = null;
            for (String code : codes) {
                for (String raw : db.queryForList("SELECT payload::text FROM t_simrs_active_delivery_cache WHERE request_code=?", String.class, code)) {
                    JsonNode p = JSON.readTree(raw);
                    p.path("items").forEach(i -> items.add(JSON.convertValue(i, Map.class)));
                    if (hmi == null && p.path("hmi").isObject()) hmi = p.path("hmi");
                }
            }
            if (items.isEmpty()) { log.warn("BRIEF seq={} robot={} dilewati: obat tidak ada di cache SIMRS", sequence, robotId); return; }
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("robot_id", robotId);
            data.put("sequence", sequence);
            data.put("missionId", missionId.toString()); // kunci laporan dan pemulihan tablet; sequence berulang antar misi
            data.put("items", items);
            if (turnAtDestination) data.put("rotateSequence", sequence * 2);
            if (hmi != null && hmi.path("patient").isObject()) data.put("patient", JSON.convertValue(hmi.path("patient"), Map.class));
            if (hmi != null && hmi.path("scheduleUrl").isTextual()) data.put("scheduleUrl", hmi.path("scheduleUrl").asText());
            if (compartment != null && compartment >= 0 && compartmentsPerTray > 0) {
                data.put("placement", Map.of("tray", compartment / compartmentsPerTray + 1, "compartment", compartment % compartmentsPerTray + 1));
            }
            publisher.publishHmiBrief(data);
            log.info("BRIEF seq={} robot={} dikirim ({} obat, kompartemen {})", sequence, robotId, items.size(), compartment);
        } catch (Exception e) {
            log.warn("BRIEF seq={} robot={} gagal: {}", sequence, robotId, e.getClass().getSimpleName());
        }
    }

    /** Metode serah obat di tablet (medical-hmi present/report.ts HandOverMethod). */
    private static final java.util.Set<String> HAND_OVER_METHODS = java.util.Set.of("NURSE_MANUAL", "WRISTBAND_RESCAN");

    /** Nama robot untuk catatan yang dibaca petugas. SIMRS membaca satu kata setelah "Robot", jadi nama berspasi memakai ID. */
    private String label(String robotId) {
        List<String> names = db.queryForList("SELECT name FROM m_robot WHERE robot_id=?", String.class, robotId);
        String name = names.isEmpty() ? null : names.get(0);
        return name != null && name.matches("\\S+") ? name : robotId;
    }

    /** Hasil pengambilan di tujuan: dikonfirmasi di tablet -> TABLET_CONFIRMED; collected=false -> NOT_COLLECTED. */
    private void pickup(String robotId, int sequence, boolean collected, String method) {
        List<Map<String, Object>> rows = db.queryForList(
                "SELECT m.id, m.request_code, m.room_code FROM t_mission m WHERE m.robot_id=? AND m.status='SUCCEEDED' AND m.manifest_sequence=? ORDER BY m.updated_at DESC LIMIT 1",
                robotId, sequence);
        if (rows.isEmpty()) { log.info("PICKUP_CONFIRM seq={} robot={} tanpa misi SUCCEEDED; diabaikan", sequence, robotId); return; }
        Map<String, Object> m = rows.get(0);
        UUID id = (UUID) m.get("id");
        if (collected) {
            event(id, "SUCCEEDED", "ROBOT", switch (method) {
                case "NURSE_MANUAL" -> "Obat diambil, dikonfirmasi di tablet (tombol perawat)";
                case "WRISTBAND_RESCAN" -> "Obat diambil, dikonfirmasi di tablet (pindai gelang ulang)";
                default -> "Robot diminta lanjut tanpa konfirmasi pengambilan obat (" + method + ")";
            });
            // Hanya tindakan manusia di tablet; perintah teknis (mis. ROTATE_ADVANCE) bukan bukti pengambilan.
            if (HAND_OVER_METHODS.contains(method)) {
                broadcast(m, "SUCCEEDED", "Pengambilan obat dikonfirmasi di tablet");
                postSimrs(id, (String) m.get("request_code"), "TABLET_CONFIRMED", "Pengambilan obat dikonfirmasi di tablet robot, ruang " + m.get("room_code") + ".", null);
            }
            return;
        }
        event(id, "SUCCEEDED", "ROBOT", "Obat tidak diambil, " + switch (method) {
            case "NURSE_SKIP" -> "dilewati perawat di tablet";
            case "AUTO_NO_RESPONSE" -> "tidak ada tanggapan di tablet";
            default -> method;
        } + "; robot membawa obat kembali");
        broadcast(m, "SUCCEEDED", "Obat tidak diambil; perawat diberi tahu");
        postSimrs(id, (String) m.get("request_code"), "NOT_COLLECTED", "Obat tidak diambil di ruang " + m.get("room_code") + "; robot membawa obat kembali.", null);
    }

    private void failPending(String robotId, String reason) {
        for (Map<String, Object> m : activeMissions(robotId, "('BACKEND_ACCEPTED','ROBOT_ACKNOWLEDGED')")) {
            UUID id = (UUID) m.get("id");
            db.update("UPDATE t_mission SET status='FAILED', updated_at=now() WHERE id=?", id);
            event(id, "FAILED", "ROBOT", reason);
            broadcast(m, "FAILED", reason);
        }
    }

    private void note(String robotId, String message) {
        for (Map<String, Object> m : activeMissions(robotId, "('EXECUTING')")) event((UUID) m.get("id"), "EXECUTING", "ROBOT", message);
    }

    private List<Map<String, Object>> activeMissions(String robotId, String statusList) {
        return db.queryForList("SELECT id, request_code, room_code FROM t_mission WHERE robot_id=? AND status IN " + statusList + " ORDER BY manifest_sequence NULLS LAST, created_at", robotId);
    }

    private void event(UUID missionId, String status, String source, String message) {
        db.update("INSERT INTO h_mission_event(mission_id, status, source, message) VALUES (?, ?::mission_status, ?, ?)", missionId, status, source, message);
    }

    private void broadcast(Map<String, Object> mission, String status, String message) {
        String room = (String) mission.get("room_code");
        String ward = "";
        if (room != null && !room.isBlank()) {
            try {
                List<String> w = db.queryForList("SELECT ward_code FROM m_simrs_room_directory WHERE room_code=?", String.class, room);
                if (!w.isEmpty() && w.get(0) != null) ward = w.get(0);
            } catch (Exception ignored) { /* direktori belum tersedia: wardCode kosong => tidak dirutekan */ }
        }
        String rc = mission.get("request_code") == null ? "" : mission.get("request_code").toString();
        publisher.publish("MISSION_EVENT", Map.of("missionId", mission.get("id"), "status", status, "message", message,
                "simulated", false, "requestCode", rc, "wardCode", ward));
    }

    /** Satu kompartemen boleh berisi beberapa permintaan obat; semuanya harus tercatat di SIMRS, bukan hanya yang pertama. */
    private void postSimrs(UUID missionId, String requestCode, String toStatus, String note, Integer compartmentNo) {
        if (!simrs.isWriteLive()) return;
        List<String> others = db.queryForList("SELECT request_code FROM t_mission_delivery_request WHERE mission_id=? ORDER BY request_code",
                String.class, missionId);
        String key = "m:" + missionId.toString().replace("-", "") + ":" + toStatus;
        postOne(requestCode, toStatus, note, compartmentNo, key);
        int n = 1;
        for (String code : others) if (!code.equals(requestCode)) postOne(code, toStatus, note, compartmentNo, key + ":" + ++n);
    }

    private void postOne(String requestCode, String toStatus, String note, Integer compartmentNo, String key) {
        if (requestCode == null || requestCode.isBlank()) return;
        simrsWriter.submit(() -> {
            try {
                Map<String, Object> r = simrs.postDeliveryStatus(requestCode, toStatus, note, compartmentNo, key);
                log.info("POST delivery-status {} requestCode={} -> {}", toStatus, requestCode, r.get("httpStatus"));
            } catch (Exception ex) {
                log.warn("Push status SIMRS ({}) gagal: {}", toStatus, ex.getClass().getSimpleName());
            }
        });
    }

    /** "x,y,yaw" (meter,meter,radian) -> peta; kosong/rusak -> null (robot tidak diperintah pulang otomatis). */
    /** robotId -> {waktu mulai (ms), jumlah percobaan}; lihat armHomeRelease. */
    private final java.util.concurrent.ConcurrentHashMap<String, long[]> homeRelease = new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * Robot yang tiba lewat MOVE HOMEBASE tunggal berhenti PAUSED menunggu PICKUP_CONFIRM(-1) dan flag move-tunggalnya tidak bersih,
     * sehingga misi berikutnya kacau dan tidak pulang sendiri di akhir. Robot mengabaikan PICKUP_CONFIRM bila tidak PAUSED, jadi
     * kirim berkala sampai ~5 menit; berhenti begitu ada misi baru agar tidak pernah menjadi konfirmasi pengambilan palsu.
     */
    public void armHomeRelease(String robotId) { homeRelease.put(robotId, new long[]{System.currentTimeMillis(), 0}); }

    @org.springframework.scheduling.annotation.Scheduled(fixedDelay = 8000)
    void releaseAtHome() {
        for (Map.Entry<String, long[]> e : homeRelease.entrySet()) {
            String robotId = e.getKey();
            long[] st = e.getValue();
            Integer newer = db.queryForObject("SELECT count(*) FROM t_mission WHERE robot_id=? AND (status IN " + ACTIVE +
                    " OR created_at > to_timestamp(?/1000.0))", Integer.class, robotId, st[0]);
            if ((newer != null && newer > 0) || ++st[1] > 40) { homeRelease.remove(robotId); continue; }
            try {
                publisher.publishCommandChecked(Map.of("commandId", UUID.randomUUID(), "robotId", robotId, "command", "CMD_PICKUP_CONFIRM",
                        "issuedBy", "SYSTEM_HOME_RELEASE", "params", Map.of("sequence", -1)));
            } catch (RuntimeException ex) { /* robot/gateway belum siap: coba lagi di tick berikut */ }
        }
    }

    /** Pose homebase dari NEVO_HOME_BASE ("x,y,yaw" frame map); null bila belum dikonfigurasi. */
    public Map<String, Object> homeBasePose() { return parseHomeBase(homeBase); }

    static Map<String, Object> parseHomeBase(String raw) {
        if (raw == null || raw.isBlank()) return null;
        String[] p = raw.split(",");
        if (p.length != 3) return null;
        try {
            return Map.of("x", Double.parseDouble(p[0].trim()), "y", Double.parseDouble(p[1].trim()), "yaw", Double.parseDouble(p[2].trim()));
        } catch (NumberFormatException e) {
            return null;
        }
    }
}

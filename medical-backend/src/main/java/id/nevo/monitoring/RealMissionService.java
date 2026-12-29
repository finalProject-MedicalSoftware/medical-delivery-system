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
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Lifecycle misi fisik. Perubahan status dari controller mensyaratkan identitas perangkat,
 * dispatch UUID, robot, peta, sesi dan urutan paket gateway yang sesuai. Gateway saat ini
 * belum menyediakan provenance fisik tersebut. ACK rute dan tiba tidak membuktikan serah-terima.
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
    private final SimrsOutboundSyncService outbox;
    private final TransactionTemplate transactions;
    private final int compartmentCount;
    private final int missionTimeoutMinutes;
    private final String homeBase;
    public RealMissionService(JdbcTemplate db, InternalPublisher publisher, SimrsOutboundSyncService outbox,
                              PlatformTransactionManager manager,
                              @Value("${nevo.robot.compartment-count:6}") int compartmentCount,
                              @Value("${nevo.robot.mission-timeout-minutes:60}") int missionTimeoutMinutes,
                              @Value("${nevo.robot.home-base:}") String homeBase) {
        this.db = db;
        this.publisher = publisher;
        this.outbox = outbox;
        this.transactions = new TransactionTemplate(manager);
        this.compartmentCount = compartmentCount;
        this.missionTimeoutMinutes = missionTimeoutMinutes;
        this.homeBase = homeBase;
    }

    public int getCompartmentCount() { return compartmentCount; }

    /** Robot harus terdaftar VERIFIED dan tidak sedang menjalankan misi lain. */
    void requireDispatchable(String robotId) {
        List<String> reg = db.queryForList("SELECT registration_status FROM m_robot WHERE robot_id=? FOR UPDATE", String.class, robotId);
        if (reg.isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Robot tidak terdaftar");
        if (!"VERIFIED".equals(reg.get(0))) throw new ResponseStatusException(HttpStatus.CONFLICT, "Robot belum terverifikasi untuk operasi fisik");
        Integer busy = db.queryForObject("SELECT count(*) FROM t_mission WHERE robot_id=? AND NOT simulated " +
                "AND (status IN " + ACTIVE + " OR status='UNKNOWN')", Integer.class, robotId);
        if (busy != null && busy > 0) throw new ResponseStatusException(HttpStatus.CONFLICT, "Robot masih menjalankan misi sebelumnya");
    }

    /** Buat misi tiap tujuan lalu kirim SATU perintah OP ke robot lewat gateway. */
    public Map<String, Object> dispatchManifest(String robotId, List<Stop> stops, String userName, UUID manifestId,
                                                UUID requestId, String fingerprint) {
        UUID commandId = UUID.randomUUID();
        List<Map<String, Object>> trayTasks = new ArrayList<>();
        MissionPlanningService.DispatchOutcome prepared = Objects.requireNonNull(transactions.execute(tx -> {
            if (requestId != null) {
                db.query("SELECT pg_advisory_xact_lock(hashtext(?))", (rs, n) -> 0, requestId.toString());
                if (!db.queryForList("SELECT id FROM t_scheduled_manifest WHERE request_id=?", requestId).isEmpty())
                    throw new ResponseStatusException(HttpStatus.CONFLICT, "requestId terikat jadwal misi");
                var replay = MissionPlanningService.existingRequest(db, requestId, fingerprint);
                if (replay != null) return replay;
                db.update("INSERT INTO t_manifest_request(request_id,payload_fingerprint,manifest_id,robot_id) VALUES (?,?,?,?)",
                        requestId, fingerprint, manifestId, robotId);
            }
            requireDispatchable(robotId);
            reserveRequests(stops);
            return new MissionPlanningService.DispatchOutcome(manifestId,
                    persistManifest(robotId, stops, userName, manifestId, commandId, trayTasks), false);
        }));
        if (prepared.replayed()) return replayManifest(prepared);
        List<Map<String, Object>> missions = prepared.missions();
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("trayTasks", trayTasks);
        Map<String, Object> home = parseHomeBase(homeBase);
        if (home != null) params.put("homeBase", home);
        try {
            // Hold the robot dispatch lock while checking for an intervening cancellation.
            transactions.executeWithoutResult(tx -> {
                lockRobot(robotId);
                Integer pending = db.queryForObject("SELECT count(*) FROM t_mission WHERE dispatch_command_id=? " +
                        "AND status='BACKEND_ACCEPTED' AND EXISTS (SELECT 1 FROM m_mapping_import map " +
                        "WHERE map.id=dispatch_map_id AND map.active=true AND map.kind='ROS')", Integer.class, commandId);
                if (pending == null || pending != stops.size())
                    throw new ResponseStatusException(HttpStatus.CONFLICT, "Outcome manifest memerlukan rekonsiliasi");
                publisher.publishCommandChecked(Map.of(
                        "commandId", commandId, "robotId", robotId, "command", "CMD_DISPATCH_OP",
                        "issuedBy", userName == null ? "" : userName, "params", params));
            });
            return Map.of("manifestId", manifestId, "status", "ACCEPTED", "missions", missions);
        } catch (RuntimeException ex) {
            transactions.executeWithoutResult(tx -> markUnknown(
                    "robot_id=? AND dispatch_command_id=?", "GATEWAY",
                    "Pengiriman rute tidak dapat dipastikan; rekonsiliasi diperlukan", robotId, commandId));
            missions.forEach(mission -> mission.put("status", "UNKNOWN"));
            return Map.of("manifestId", manifestId, "status", "RECONCILIATION_REQUIRED", "missions", missions);
        }
    }

    Map<String, Object> replayManifest(MissionPlanningService.DispatchOutcome previous) {
        boolean needsReview = previous.missions().stream().anyMatch(m -> "UNKNOWN".equals(m.get("status")));
        return Map.of("manifestId", previous.manifestId(), "status", needsReview ? "RECONCILIATION_REQUIRED" : "ACCEPTED",
                "activationStatus", "ALREADY_ACCEPTED", "missions", previous.missions());
    }

    private void reserveRequests(List<Stop> stops) {
        List<String> codes = stops.stream().flatMap(stop -> stop.allRequestCodes().stream()).distinct().sorted().toList();
        for (String code : codes) {
            db.query("SELECT pg_advisory_xact_lock(hashtext(?))", (rs, n) -> 0, code);
            Integer inUse = db.queryForObject("SELECT count(*) FROM t_mission m WHERE " +
                    "(m.request_code=? OR EXISTS (SELECT 1 FROM t_mission_delivery_request r " +
                    "WHERE r.mission_id=m.id AND r.request_code=?)) AND m.status NOT IN ('FAILED','CANCELLED')",
                    Integer.class, code, code);
            if (inUse != null && inUse > 0)
                throw new ResponseStatusException(HttpStatus.CONFLICT, "Request SIMRS sudah terkait workflow aktif");
        }
    }

    private List<Map<String, Object>> persistManifest(String robotId, List<Stop> stops, String userName, UUID manifestId,
                                                 UUID commandId, List<Map<String, Object>> trayTasks) {
        List<Map<String, Object>> missions = new ArrayList<>();
        for (int i = 0; i < stops.size(); i++) {
            Stop s = stops.get(i);
            Map<String, Object> wp = db.queryForList(
                    "SELECT w.name,w.x,w.y,w.yaw,w.map_id FROM m_waypoint w JOIN m_mapping_import map " +
                    "ON map.id=w.map_id AND map.kind='ROS' AND map.active=true " +
                    "WHERE w.id=? AND w.enabled=true AND w.room_code=? AND w.bed_id=? FOR SHARE OF w,map",
                    s.waypointId(), s.roomCode(), s.bedId()).stream().findFirst().orElseThrow(() ->
                    new ResponseStatusException(HttpStatus.CONFLICT, "Waypoint kasur pada peta aktif berubah"));
            UUID missionId = UUID.randomUUID();
            db.update("INSERT INTO t_mission(id, robot_id, waypoint_id, room_code, created_by, status, request_code, simulated, manifest_id, manifest_sequence, patient_mrn, bed_id, placement_updated_at, mission_source, dispatch_command_id, dispatch_map_id, created_at, updated_at) " +
                            "VALUES (?, ?, ?, ?, ?, 'SUBMITTED', ?, false, ?, ?, ?, ?, ?, ?, ?, ?, now(), now())",
                    missionId, robotId, s.waypointId(), s.roomCode(), userName, s.requestCode(), manifestId, i + 1, s.patientMrn(), s.bedId(),
                    s.placementUpdatedAt() == null ? null : java.sql.Timestamp.from(s.placementUpdatedAt()), s.source(), commandId, wp.get("map_id"));
            event(missionId, "SUBMITTED", "PERAWAT", "Manifest diserahkan ke backend oleh " + userName);
            db.update("UPDATE t_mission SET status='BACKEND_ACCEPTED', updated_at=now() WHERE id=?", missionId);
            event(missionId, "BACKEND_ACCEPTED", "BACKEND", "Manifest divalidasi; menunggu robot fisik " + robotId);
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

        return missions;
    }

    @Transactional
    public void onRobotEvent(String code, Map<String, Object> data) {
        if ("HMI_ATTENTION".equals(code) && data != null) {
            String robotId = Objects.toString(data.get("robot_id"), "");
            // The gateway emits this advisory for a paired tablet. Robot uplink always
            // carries gatewayReceivedAt and cannot supply this advisory.
            if (!robotId.isBlank() && "HMI".equals(data.get("source")) && !data.containsKey("gatewayReceivedAt")
                    && Boolean.TRUE.equals(data.get("active")) && data.get("sequence") instanceof Number sequence)
                attention(robotId, sequence.intValue(), Objects.toString(data.get("reason"), ""));
            return;
        }
        if (code == null || data == null || !Boolean.TRUE.equals(data.get("device_authenticated"))
                || !"FRESH".equals(data.get("freshness"))) return;
        String robotId = Objects.toString(data.get("robot_id"), "");
        String epoch = Objects.toString(data.get("sessionEpoch"), "");
        if (robotId.isBlank() || epoch.isBlank() || epoch.length() > 128
                || !(data.get("gatewayReceiveSequence") instanceof Number packet) || packet.longValue() < 1) return;
        UUID commandId;
        try {
            commandId = UUID.fromString(Objects.toString(data.get("dispatch_command_id"), ""));
            Instant received = Instant.parse(Objects.toString(data.get("gatewayReceivedAt"), ""));
            Instant now = Instant.now();
            if (received.isBefore(now.minusSeconds(30)) || received.isAfter(now.plusSeconds(5))) return;
        } catch (IllegalArgumentException | java.time.format.DateTimeParseException invalid) { return; }

        Object rawMapId = data.get("map_id");
        if (!(rawMapId instanceof Number mapId) || mapId.intValue() < 1 || mapId.doubleValue() != mapId.intValue()) return;
        lockRobot(robotId);
        if ("ACK".equals(code) && "OP".equals(data.get("command_id"))) {
            if ("ENQUEUED".equals(data.get("status"))) {
                started(robotId, commandId, epoch, packet.longValue(), mapId.intValue());
            } else if ("REJECTED".equals(data.get("status"))) {
                for (UUID id : db.queryForList("UPDATE t_mission SET status='FAILED',updated_at=now() " +
                        "WHERE robot_id=? AND NOT simulated AND dispatch_command_id=? AND status='BACKEND_ACCEPTED' AND EXISTS (SELECT 1 FROM m_mapping_import map WHERE map.id=dispatch_map_id AND map.robot_map_id=?) RETURNING id",
                        UUID.class, robotId, commandId, mapId.intValue())) event(id, "FAILED", "ROBOT", "Controller menolak rute");
            }
        } else if ("GOAL_COMPLETE".equals(code) && data.get("sequence") instanceof Number sequence
                && sequence.intValue() > 0 && sequence.doubleValue() == sequence.intValue()) {
            int goal = sequence.intValue();
            if (!turnAtDestination || goal % 2 == 1)
                arrived(robotId, commandId, epoch, packet.longValue(), mapId.intValue(), turnAtDestination ? goal / 2 + 1 : goal);
        }
    }

    /** Tablet meminta perawat datang. Hanya catatan + siaran; status misi dan SIMRS tidak berubah. */
    private void attention(String robotId, int sequence, String reason) {
        String message = switch (reason) {
            case "PICKUP_TIMEOUT" -> "Perlu tindak lanjut: obat belum diambil sampai batas waktu; robot tetap menunggu perawat";
            case "IDENTITY_BLOCKED" -> "Perlu tindak lanjut: gelang pasien tidak cocok; robot tetap menunggu perawat";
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

    private void lockRobot(String robotId) {
        db.queryForList("SELECT robot_id FROM m_robot WHERE robot_id=? FOR UPDATE", String.class, robotId);
    }

    @Transactional
    public String cancelMission(UUID missionId, String userName) {
        List<String> robots = db.queryForList(
                "SELECT robot_id FROM t_mission WHERE id=? AND NOT simulated AND (status IN " + ACTIVE + " OR status='UNKNOWN')",
                String.class, missionId);
        if (robots.isEmpty()) return null;
        String robotId = robots.get(0);
        lockRobot(robotId);
        Integer pending = db.queryForObject("SELECT count(*) FROM t_mission WHERE id=? AND NOT simulated " +
                "AND (status IN " + ACTIVE + " OR status='UNKNOWN')", Integer.class, missionId);
        if (pending == null || pending == 0) return null;
        markUnknown("robot_id=?", "PERAWAT",
                "Pembatalan rute diminta oleh " + userName + "; hasil controller belum terverifikasi", robotId);
        return robotId;
    }

    @Transactional
    public void onEmergencyStopRequest(Map<String, Object> data) {
        String robotId = Objects.toString(data.get("robotId"), "");
        String commandId = Objects.toString(data.get("commandId"), "");
        if (robotId.isBlank() || !commandId.matches("[A-Za-z0-9._:-]{1,100}")) return;
        Instant requestedAt;
        try { requestedAt = Instant.parse(Objects.toString(data.get("requestedAt"), "")); }
        catch (java.time.format.DateTimeParseException invalid) { return; }
        Instant now = Instant.now();
        if (requestedAt.isBefore(now.minusSeconds(30)) || requestedAt.isAfter(now.plusSeconds(5))) return;
        lockRobot(robotId);
        markUnknown("robot_id=? AND created_at<=?", "GATEWAY",
                "Stop " + commandId + " diminta; hentian fisik dan outcome misi belum terverifikasi",
                robotId, java.sql.Timestamp.from(requestedAt));
    }

    @Scheduled(fixedDelay = 30000)
    @Transactional
    public void reconcileStaleMissions() {
        markUnknown("updated_at < now() - make_interval(mins => ?)", "RECONCILIATION",
                "Batas waktu bukti controller terlampaui; verifikasi lapangan diperlukan",
                Math.max(1, missionTimeoutMinutes));
    }

    private void markUnknown(String filter, String source, String message, Object... args) {
        for (UUID id : db.queryForList("UPDATE t_mission SET status='UNKNOWN',updated_at=now() " +
                "WHERE NOT simulated AND status IN " + ACTIVE + " AND " + filter + " RETURNING id",
                UUID.class, args)) event(id, "UNKNOWN", source, message);
    }

    private void started(String robotId, UUID commandId, String epoch, long packet, int robotMapId) {
        List<Map<String, Object>> updated = db.queryForList(
                "UPDATE t_mission SET status='EXECUTING',controller_session_epoch=?,controller_sequence=?,updated_at=now() " +
                "WHERE robot_id=? AND NOT simulated AND dispatch_command_id=? AND status='BACKEND_ACCEPTED' " +
                "AND EXISTS (SELECT 1 FROM m_mapping_import map WHERE map.id=dispatch_map_id AND map.active=true " +
                "AND map.kind='ROS' AND map.robot_map_id=?) RETURNING id,request_code,room_code",
                epoch, packet, robotId, commandId, robotMapId);
        for (Map<String, Object> mission : updated) {
            UUID id = (UUID) mission.get("id");
            event(id, "ROBOT_ACKNOWLEDGED", "ROBOT", "Controller menerima rute robot " + label(robotId));
            event(id, "EXECUTING", "ROBOT", "Rute diterima untuk eksekusi");
            outbox.enqueueMission(id, "PENDING_INTEGRATION", "Manifest diterima controller", null);
            outbox.enqueueMission(id, "IN_TRANSIT", "Rute diterima untuk eksekusi", null);
        }
        if (!updated.isEmpty()) afterCommit(() -> {
            updated.forEach(m -> broadcast(m, "EXECUTING", "Rute diterima untuk eksekusi"));
            publishRoute(robotId);
        });
    }

    private static void afterCommit(Runnable work) {
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override public void afterCommit() { work.run(); }
        });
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

    private void arrived(String robotId, UUID commandId, String epoch, long packet, int robotMapId, int sequence) {
        List<Map<String, Object>> rows = db.queryForList(
                "UPDATE t_mission m SET status='SUCCEEDED',controller_sequence=?,updated_at=now() " +
                "WHERE m.robot_id=? AND NOT m.simulated AND m.dispatch_command_id=? AND m.controller_session_epoch=? " +
                "AND m.status='EXECUTING' AND m.manifest_sequence=? AND m.controller_sequence<? " +
                "AND EXISTS (SELECT 1 FROM m_mapping_import map WHERE map.id=m.dispatch_map_id AND map.active=true AND map.kind='ROS' AND map.robot_map_id=?) " +
                "AND NOT EXISTS (SELECT 1 FROM t_mission prior WHERE prior.dispatch_command_id=m.dispatch_command_id " +
                "AND prior.manifest_sequence<m.manifest_sequence AND (prior.status<>'SUCCEEDED' OR prior.controller_sequence>=?)) " +
                "RETURNING m.id,m.request_code,m.room_code,(SELECT dc.compartment_no FROM t_delivery_compartment dc " +
                "WHERE dc.mission_id=m.id ORDER BY dc.compartment_no LIMIT 1) AS compartment_no",
                packet, robotId, commandId, epoch, sequence, packet, robotMapId, packet);
        if (rows.isEmpty()) return;
        Map<String, Object> m = rows.get(0);
        UUID id = (UUID) m.get("id");
        event(id, "SUCCEEDED", "ROBOT", "Controller melaporkan tiba di tujuan; serah-terima belum dikonfirmasi");
        Integer compartment = m.get("compartment_no") instanceof Number n ? n.intValue() : null;
        outbox.enqueueMission(id, "ARRIVED_AT_ROOM", "Controller melaporkan tiba di tujuan", compartment);
        afterCommit(() -> {
            broadcast(m, "SUCCEEDED", "Robot tiba di tujuan");
            publishBrief(robotId, sequence, id, (String) m.get("request_code"), compartment);
            publishRoute(robotId);
        });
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

    /** Nama robot untuk catatan yang dibaca petugas. SIMRS membaca satu kata setelah "Robot", jadi nama berspasi memakai ID. */
    private String label(String robotId) {
        List<String> names = db.queryForList("SELECT name FROM m_robot WHERE robot_id=?", String.class, robotId);
        String name = names.isEmpty() ? null : names.get(0);
        return name != null && name.matches("\\S+") ? name : robotId;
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
                    " OR (status='UNKNOWN' AND NOT simulated) OR created_at > to_timestamp(?/1000.0))", Integer.class, robotId, st[0]);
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

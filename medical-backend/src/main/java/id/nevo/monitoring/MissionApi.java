package id.nevo.monitoring;

import jakarta.servlet.http.HttpServletRequest;
import id.nevo.monitoring.admin.SimrsAdminService;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.util.*;

@RestController
@RequestMapping("/api/v1")
public class MissionApi {

    private final JdbcTemplate db;
    // Legacy mission lifecycle remains simulator-only until a complete navigation adapter exists.
    private final SimulatedRobotService robotService;
    private final RobotAdapter robotAdapter;
    private final SimrsClientService simrsService;
    private final SimrsAdminService adminService;
    private final MissionPlanningService planningService;
    private final ReauthenticationService reauthentication;
    private final AccessAuditService accessAudit;
    @Value("${nevo.hmi.clinical-enabled:false}")
    private boolean hmiClinicalEnabled;

    @Autowired
    public MissionApi(JdbcTemplate db, ObjectProvider<SimulatedRobotService> robotService, RobotAdapter robotAdapter, SimrsClientService simrsService, SimrsAdminService adminService, MissionPlanningService planningService,
                      ReauthenticationService reauthentication, AccessAuditService accessAudit) {
        this.db = db;
        this.robotService = robotService.getIfAvailable();
        this.robotAdapter = robotAdapter;
        this.simrsService = simrsService;
        this.adminService = adminService;
        this.planningService = planningService;
        this.reauthentication = reauthentication;
        this.accessAudit = accessAudit;
    }

    MissionApi(JdbcTemplate db, ObjectProvider<SimulatedRobotService> robotService, RobotAdapter robotAdapter,
               SimrsClientService simrsService, SimrsAdminService adminService) {
        this(db, robotService, robotAdapter, simrsService, adminService, null, null, null);
    }

    private RealMissionService realMissions;

    /** Hanya ada pada ROBOT_MODE=real; setter agar konstruktor (dipakai tes) tidak berubah. */
    @Autowired(required = false)
    void setRealMissionService(RealMissionService realMissions) { this.realMissions = realMissions; }

    @GetMapping("/robots")
    public List<Map<String, Object>> getRobots() {
        return robotAdapter.getRobots();
    }

    private static final Set<String> ROBOT_COMMANDS = Set.of(
            "CMD_CANCEL_MISSION", "CMD_RETURN_TO_DOCK", "CMD_TELEOP_DRIVE", "CMD_SET_SPEED");

    /** Return home is a dedicated simulated workflow. The browser cannot choose a destination or issue MOVE. */
    @PostMapping("/robots/{robotId}/return-home")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public Map<String, Object> returnHome(@PathVariable String robotId, Authentication user) {
        if (user == null || user.getAuthorities().stream().noneMatch(a ->
                "ROLE_OPERATOR".equals(a.getAuthority()) || "ROLE_PERAWAT".equals(a.getAuthority()))) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Role tidak diizinkan");
        }
        if (realMissions != null && robotAdapter instanceof RealRobotAdapter) {
            // Robot fisik: hanya satu pose homebase dari konfigurasi server, robot VERIFIED, tanpa misi aktif.
            // Perintah diterima/ACK bukan bukti robot sudah tiba; Perawat/Operator tetap memantau fisik.
            realMissions.requireDispatchable(robotId);
            Map<String, Object> home = realMissions.homeBasePose();
            if (home == null) throw new ResponseStatusException(HttpStatus.CONFLICT, "NEVO_HOME_BASE belum dikonfigurasi di server");
            UUID realCommandId = UUID.randomUUID();
            if (accessAudit != null) accessAudit.record(user.getName(), "RETURN_HOME_REQUEST", "ROBOT", robotId, "ACCEPTED");
            robotAdapter.executeCommand(realCommandId, robotId, "CMD_RETURN_TO_DOCK", user.getName(), Map.of("dest", home));            return Map.of("commandId", realCommandId, "robotId", robotId, "accepted", true, "simulated", false,
                    "outcome", "COMMAND_SENT_ARRIVAL_UNVERIFIED");
        }
        if (!(robotAdapter instanceof SimulatedRobotService) || robotService == null) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "RETURN_HOME_REAL_UNVERIFIED");
        }
        String registration = db.queryForList("SELECT registration_status FROM m_robot WHERE robot_id=?", String.class, robotId)
                .stream().findFirst().orElse(null);
        if (registration == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Robot tidak ditemukan");
        if ("DISABLED".equals(registration) || "ARCHIVED".equals(registration)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Robot tidak aktif");
        }
        boolean idle = robotAdapter.getRobots().stream().anyMatch(r -> robotId.equals(r.get("robotId"))
                && Boolean.TRUE.equals(r.get("simulated")) && "IDLE".equals(r.get("status")));
        if (!idle) throw new ResponseStatusException(HttpStatus.CONFLICT, "Robot simulator tidak IDLE");
        Integer pending = db.queryForObject("SELECT count(*) FROM t_mission WHERE robot_id=? AND status IN " +
                "('QUEUED','BACKEND_ACCEPTED','ROBOT_ACKNOWLEDGED','EXECUTING')", Integer.class, robotId);
        if (pending == null || pending != 0) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Masih ada misi aktif atau antrean");
        }
        List<UUID> homes = db.queryForList("SELECT w.id FROM m_waypoint w JOIN m_mapping_import m ON m.id=w.map_id " +
                "WHERE m.kind='ROS' AND m.active=true AND w.enabled=true AND w.room_code IS NULL AND w.bed_id IS NULL " +
                "AND upper(trim(w.name))='HOMEBASE' LIMIT 2", UUID.class);
        if (homes.size() != 1) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Perlu tepat satu waypoint HOMEBASE aktif pada peta aktif");
        }
        UUID commandId = UUID.randomUUID();
        if (accessAudit != null) accessAudit.record(user.getName(), "RETURN_HOME_REQUEST", "ROBOT", robotId, "ACCEPTED");
        robotAdapter.executeCommand(commandId, robotId, "CMD_RETURN_TO_DOCK", user.getName(), Map.of("waypointId", homes.get(0).toString()));
        return Map.of("commandId", commandId, "robotId", robotId, "accepted", true, "simulated", true,
                "outcome", "ACCEPTED_SIMULATED");
    }

    /** Perintah downlink (kontrak docs/api-contracts/robot-command.md §6); hasil dikirim via WS ROBOT_COMMAND_RESULT. */
    @PostMapping("/robots/{robotId}/commands")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public Map<String, Object> sendCommand(@PathVariable String robotId, @RequestBody CommandReq req, Authentication user) {
        if (req == null || req.command() == null || !ROBOT_COMMANDS.contains(req.command())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "command tidak dikenal");
        }
        // These codes can change the medication mission lifecycle, so they cannot
        // be granted as a technical-control shortcut to OPERATOR.
        if ("CMD_CANCEL_MISSION".equals(req.command()) || "CMD_RETURN_TO_DOCK".equals(req.command()))
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Gunakan workflow misi Perawat");
        Integer count = db.queryForObject("SELECT count(*) FROM m_robot WHERE robot_id = ?", Integer.class, robotId);
        if (count == null || count == 0) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Robot tidak ditemukan");
        }
        if (robotAdapter instanceof RealRobotAdapter) {
            String registration = db.queryForObject(
                    "SELECT registration_status FROM m_robot WHERE robot_id = ?", String.class, robotId);
            if (!"VERIFIED".equals(registration)) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "Robot belum terverifikasi untuk operasi fisik");
            }
        } else {
            String registration = db.queryForObject(
                    "SELECT registration_status FROM m_robot WHERE robot_id = ?", String.class, robotId);
            if ("DISABLED".equals(registration) || "ARCHIVED".equals(registration)) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "Robot tidak aktif");
            }
        }
        UUID commandId = UUID.randomUUID();
        robotAdapter.executeCommand(commandId, robotId, req.command(), user.getName(), req.params() == null ? Map.of() : req.params());
        if (realMissions != null && "CMD_CANCEL_MISSION".equals(req.command())) realMissions.cancelActive(robotId, user.getName());
        return Map.of("commandId", commandId.toString(), "simulated", robotAdapter == robotService);
    }

    @PostMapping("/missions")
    public Map<String, Object> createMission(@RequestBody MissionReq req, Authentication user) {
        throw new ResponseStatusException(HttpStatus.GONE,
                "Gunakan manifest dengan item obat SIMRS yang disetujui apoteker");
    }

    @PostMapping("/missions/manifest")
    public Map<String, Object> createManifest(@RequestBody MissionPlanningService.ManifestRequest request, Authentication user) {
        return planningService.dispatch(request, user.getName());
    }

    private static final String MISSION_SELECT =
            "SELECT m.id, m.robot_id, m.waypoint_id, m.room_code, m.created_by, m.status, m.request_code, " +
            "m.simulated, m.created_at, m.updated_at, m.manifest_id, m.manifest_sequence, m.patient_mrn, m.bed_id, m.mission_source, w.name as waypoint_name, w.x, w.y, " +
                    "(SELECT dc.compartment_no FROM t_delivery_compartment dc WHERE dc.mission_id = m.id " +
                    " ORDER BY dc.compartment_no LIMIT 1) as compartment_no, " +
                    "(EXISTS (SELECT 1 FROM t_mission_delivery_request mr WHERE mr.mission_id=m.id) AND " +
                    "NOT EXISTS (SELECT 1 FROM t_mission_delivery_request mr WHERE mr.mission_id=m.id AND " +
                    "NOT EXISTS (SELECT 1 FROM h_mission_mock_handoff_evidence he WHERE he.mission_id=m.id " +
                    "AND he.request_code=mr.request_code))) AS mock_handoff_confirmed, " +
                    "EXISTS (SELECT 1 FROM h_mission_event ce WHERE ce.mission_id=m.id " +
                    "AND ce.source='SIMRS_APPROVAL') AS approval_conflict, " +
                    "c.payload->'patient'->>'fullName' as patient_name, " +
                    "COALESCE(c.payload->'patient'->>'roomName', c.payload->>'roomName') as patient_room_name " +
                    "FROM t_mission m LEFT JOIN m_waypoint w ON m.waypoint_id = w.id " +
                    "LEFT JOIN t_simrs_active_delivery_cache c ON c.request_code = m.request_code ";

    private static final RowMapper<Map<String, Object>> MISSION_ROW = (rs, rowNum) -> {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("id", rs.getObject("id"));
        map.put("robotId", rs.getString("robot_id"));
        map.put("waypointId", rs.getObject("waypoint_id"));
        map.put("waypointName", rs.getString("waypoint_name"));
        map.put("roomCode", rs.getString("room_code"));
        map.put("targetCoordinates", Map.of("x", rs.getDouble("x"), "y", rs.getDouble("y")));
        map.put("createdBy", rs.getString("created_by"));
        map.put("status", rs.getString("status"));
        map.put("navigationStatus", rs.getString("status"));
        map.put("handoffStatus", MissionLifecycleProjection.handoff(
                rs.getString("status"), rs.getBoolean("mock_handoff_confirmed")));
        map.put("handoffEvidence", rs.getBoolean("mock_handoff_confirmed") ? "SIMRS_DUMMY_MOCK" : "NONE");
        // No controller/receiver evidence is integrated. Navigation and SIMRS mock handoff
        // must never be presented as a confirmed physical medication receipt.
        map.put("physicalDeliveryConfirmed", false);
        map.put("bedsideStatus", "UNKNOWN");
        map.put("approvalConflict", rs.getBoolean("approval_conflict"));
        map.put("simrsSynchronizationStatus", rs.getString("request_code") == null ? "NOT_APPLICABLE" : "UNKNOWN");
        map.put("requestCode", rs.getString("request_code"));
        map.put("manifestId", rs.getObject("manifest_id"));
        map.put("manifestSequence", rs.getObject("manifest_sequence"));
        map.put("patientMrn", rs.getString("patient_mrn"));
        map.put("bedId", rs.getString("bed_id"));
        map.put("missionSource", rs.getString("mission_source"));
        map.put("compartmentNo", rs.getObject("compartment_no"));
        map.put("patientName", rs.getString("patient_name"));
        map.put("patientRoomName", rs.getString("patient_room_name"));
        map.put("simulated", rs.getBoolean("simulated"));
        map.put("createdAt", rs.getTimestamp("created_at"));
        map.put("updatedAt", rs.getTimestamp("updated_at"));
        return map;
    };

    @GetMapping("/missions")
    public List<Map<String, Object>> getMissions(@RequestParam(value = "limit", defaultValue = "50") int limit,
                                                 @RequestParam(defaultValue = "false") boolean executingOnly,
                                                 @RequestParam(defaultValue = "false") boolean activeOnly) {
        // activeOnly = berjalan + yang masih menunggu robot; keduanya bisa dibatalkan perawat.
        String filter = activeOnly
                ? "WHERE m.status IN ('QUEUED','SUBMITTED','BACKEND_ACCEPTED','ROBOT_ACKNOWLEDGED','EXECUTING') AND m.mission_source IS DISTINCT FROM 'RETURN_HOME' "
                : executingOnly
                ? "WHERE m.status = 'EXECUTING' AND m.mission_source IS DISTINCT FROM 'RETURN_HOME' "
                : "";
        List<Map<String, Object>> missions = db.query(MISSION_SELECT + filter + "ORDER BY m.created_at DESC LIMIT ?", MISSION_ROW, limit);
        missions.forEach(this::enrichBedsideStatus);
        return missions;
    }

    /** Pengiriman ke berapa untuk permintaan obat yang sama; misi yang tidak pernah berangkat tidak dihitung. */
    private static final String TRIP_NO =
            "(SELECT count(*) FROM t_mission p WHERE p.request_code=m.request_code AND p.created_at<=m.created_at AND " +
            "(p.id=m.id OR EXISTS (SELECT 1 FROM h_mission_event pe WHERE pe.mission_id=p.id AND pe.status='EXECUTING')))";

    @GetMapping("/missions/activity")
    public List<Map<String, Object>> getMissionActivity() {
        return db.queryForList("SELECT e.id, e.mission_id AS \"missionId\", e.status::text AS status, " +
                "e.happened_at AS \"happenedAt\", m.robot_id AS \"robotId\", e.message, " +
                "m.room_code AS \"roomCode\", " + TRIP_NO + " AS \"tripNo\" " +
                "FROM h_mission_event e JOIN t_mission m ON m.id=e.mission_id " +
                "WHERE m.mission_source IS DISTINCT FROM 'RETURN_HOME' " +
                // Langkah internal (diserahkan, divalidasi, diterima robot) hanya ada di detail misi.
                "AND (e.status::text IN ('CREATED','QUEUED','EXECUTING','SUCCEEDED','FAILED','CANCELLED','UNKNOWN') " +
                "OR (e.status::text='BACKEND_ACCEPTED' AND e.source='GATEWAY')) " +
                "ORDER BY e.happened_at DESC, e.id DESC LIMIT 100");
    }

    /** Rekap uji: satu baris per tujuan, digabung dengan hasil interaksi di tablet. Tanpa nama, MRN, atau isi resep. */
    @GetMapping("/missions/recap")
    public List<Map<String, Object>> getMissionRecap(@RequestParam(defaultValue = "1000") int limit) {
        return db.queryForList("SELECT m.id AS \"missionId\", " + TRIP_NO + " AS \"tripNo\", m.room_code AS \"roomCode\", " +
                "m.robot_id AS \"robotId\", m.manifest_sequence AS \"sequence\", m.status::text AS status, m.simulated, m.created_at AS \"createdAt\", " +
                "(SELECT min(dc.compartment_no) FROM t_delivery_compartment dc WHERE dc.mission_id=m.id) AS \"compartmentNo\", " +
                "(SELECT min(e.happened_at) FROM h_mission_event e WHERE e.mission_id=m.id AND e.status='EXECUTING') AS \"startedAt\", " +
                "(SELECT min(e.happened_at) FROM h_mission_event e WHERE e.mission_id=m.id AND e.status='SUCCEEDED') AS \"arrivedAt\", " +
                "(SELECT regexp_replace(e.message, ' oleh (?!manusia).*$', '') FROM h_mission_event e WHERE e.mission_id=m.id ORDER BY e.happened_at DESC, e.id DESC LIMIT 1) AS \"note\", " +
                "r.outcome, r.arrived_at AS \"tabletArrivedAt\", r.present_done_at AS \"presentDoneAt\", r.finished_at AS \"finishedAt\" " +
                "FROM t_mission m LEFT JOIN h_hmi_report r ON r.mission_id=m.id " +
                "WHERE m.mission_source IS DISTINCT FROM 'RETURN_HOME' ORDER BY m.created_at DESC, m.manifest_sequence DESC LIMIT ?",
                Math.max(1, Math.min(limit, 1000)));
    }

    @GetMapping("/manifests/{manifestId}")
    public Map<String, Object> getManifest(@PathVariable UUID manifestId) {
        List<Map<String, Object>> stops = db.query(MISSION_SELECT +
                "WHERE m.manifest_id=? ORDER BY m.manifest_sequence ASC NULLS LAST, m.id ASC",
                MISSION_ROW, manifestId);
        if (stops.isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Manifest tidak ditemukan");
        stops.forEach(this::enrichRequestStatuses);
        stops.forEach(this::enrichBedsideStatus);
        List<String> activation = db.queryForList(
                "SELECT activation_status FROM t_manifest_request WHERE manifest_id=?", String.class, manifestId);
        return Map.of("manifestId", manifestId, "status", MissionLifecycleProjection.manifest(stops),
                "stops", stops, "physicalDeliveryConfirmed", false,
                "activationStatus", activation.isEmpty() ? "UNKNOWN" : activation.get(0));
    }

    @GetMapping("/missions/{id}")
    public Map<String, Object> getMissionDetail(@PathVariable UUID id) {
        var rows = db.query(MISSION_SELECT + "WHERE m.id = ?", MISSION_ROW, id);

        if (rows.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Misi tidak ditemukan");
        }

        Map<String, Object> mission = new LinkedHashMap<>(rows.get(0));
        enrichRequestStatuses(mission);
        enrichBedsideStatus(mission);
        if (mission.get("manifestId") != null) {
            var schedules = db.queryForList("SELECT id,scheduled_at,timezone,state,created_by " +
                    "FROM t_scheduled_manifest WHERE manifest_id=?", mission.get("manifestId"));
            if (!schedules.isEmpty()) mission.put("schedule", schedules.get(0));
        }

        // Misi yang menunggu slot robot: tampilkan posisinya di antrian.
        if ("QUEUED".equals(mission.get("status"))) {
            try { mission.put("queuePosition", simulator().queuePosition(id)); }
            catch (IllegalArgumentException ignored) { /* status may have advanced after the detail read */ }
        }

        // Get mission events
        var events = db.query(
                "SELECT id, status, source, message, happened_at FROM h_mission_event WHERE mission_id = ? ORDER BY happened_at ASC",
                (rs, rowNum) -> Map.of(
                        "id", rs.getLong("id"),
                        "status", rs.getString("status"),
                        "source", rs.getString("source"),
                        "message", rs.getString("message"),
                        "happenedAt", rs.getTimestamp("happened_at")
                ),
                id
        );
        mission.put("events", events);
        mission.put("tripNo", db.queryForObject("SELECT " + TRIP_NO + " FROM t_mission m WHERE m.id=?", Integer.class, id));
        return mission;
    }

    private void enrichRequestStatuses(Map<String, Object> mission) {
        Object missionId = mission.get("id");
        List<Map<String, Object>> requests = db.queryForList(
                "SELECT mr.request_code AS \"requestCode\", " +
                "EXISTS (SELECT 1 FROM h_mission_mock_handoff_evidence e WHERE e.mission_id=mr.mission_id " +
                "AND e.request_code=mr.request_code) AS \"mockHandoffConfirmed\", " +
                "COALESCE((SELECT o.state FROM t_simrs_outbound_sync o WHERE o.mission_id=mr.mission_id " +
                "AND o.request_code=mr.request_code ORDER BY o.sequence_no DESC LIMIT 1),'NOT_STARTED') AS \"syncStatus\" " +
                "FROM t_mission_delivery_request mr WHERE mr.mission_id=? ORDER BY mr.request_code", missionId);
        mission.put("requestStatuses", requests);
        if (requests.isEmpty()) return;
        long confirmed = requests.stream().filter(row -> Boolean.TRUE.equals(row.get("mockHandoffConfirmed"))).count();
        if (confirmed > 0 && confirmed < requests.size()) mission.put("handoffStatus", "PARTIAL_MOCK_HANDOFF");
        String sync = requests.stream().anyMatch(row -> "NEEDS_RECONCILIATION".equals(row.get("syncStatus"))) ?
                "NEEDS_RECONCILIATION" : requests.stream().allMatch(row -> "SUCCEEDED".equals(row.get("syncStatus"))) ?
                "SYNCED_MOCK" : "PENDING_OR_UNKNOWN";
        mission.put("simrsSynchronizationStatus", sync);
    }

    /** Observation only. No HMI event can promote physical delivery or SIMRS status. */
    private void enrichBedsideStatus(Map<String, Object> mission) {
        if (!hmiClinicalEnabled) return;
        List<String> observations = db.queryForList(
                "SELECT event_type FROM h_hmi_bedside_event WHERE stop_mission_id=? " +
                        "ORDER BY recorded_at DESC,event_id DESC LIMIT 1", String.class, mission.get("id"));
        if (!observations.isEmpty() && "HMI_PICKUP_TIMEOUT".equals(observations.get(0)))
            mission.put("bedsideStatus", "PICKUP_UNCONFIRMED");
    }

    @PostMapping("/missions/{id}/cancel")
    public Map<String, Object> cancelMission(@PathVariable UUID id, Authentication user) {
        if (realMissions != null) {
            String robotId = realMissions.cancelMission(id, user.getName());
            if (robotId == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Misi tidak ditemukan atau sudah tidak aktif");
            // Robot mengosongkan antrean lalu pulang ke home base; gagal kirim tidak membatalkan pembatalan di backend.
            // robotNotified = perintah diterima gateway, bukan bukti robot sudah berhenti.
            boolean robotNotified = true;
            try { robotAdapter.executeCommand(UUID.randomUUID(), robotId, "CMD_CANCEL_MISSION", user.getName(), Map.of()); }
            catch (RuntimeException e) { robotNotified = false; /* robot offline: status misi tetap CANCELLED */ }
            return Map.of("id", id.toString(), "status", "CANCELLED", "robotNotified", robotNotified);
        }
        try {
            return simulator().cancelMission(id, user.getName());
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, e.getMessage());
        }
    }

    // SIMRS Integration endpoints
    @GetMapping("/integrations/simrs/status")
    public Map<String, Object> getSimrsStatus() {
        return simrsService.getConnectionStatus();
    }

    /** Authenticated read-only view; credentials are never returned. */
    @GetMapping("/integrations/simrs/config")
    public Map<String, Object> getSimrsConfig() {
        return adminService.getConfig();
    }

    @PostMapping("/integrations/simrs/sync")
    public Map<String, Object> syncSimrs(Authentication actor) {
        db.update("INSERT INTO h_simrs_sync_action(actor,action) VALUES (?,'MANUAL_SYNC')", actor.getName());
        simrsService.pollAll();
        return simrsService.getConnectionStatus();
    }

    @GetMapping("/integrations/simrs/deliveries")
    public List<Map<String, Object>> getSimrsDeliveries() {
        return simrsService.getActiveDeliveries();
    }

    @GetMapping(value = "/integrations/simrs/mapping", produces = "application/yaml")
    public String getSimrsMapping() {
        String mapping = simrsService.getMappingYaml();
        if (mapping == null) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "SIMRS mapping tidak aktif atau belum dikonfigurasi");
        return mapping;
    }

    @GetMapping("/integrations/simrs/snapshot")
    public Object getSimrsSnapshot(@RequestParam(required = false) String since,
                                  @RequestParam(defaultValue = "200") int limit) {
        if (limit < 1 || limit > 200) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "limit harus 1..200");
        return simrsService.getSnapshot(since, limit);
    }

    @GetMapping("/integrations/simrs/patient/{mrn}")
    public Object getSimrsPatient(@PathVariable String mrn) {
        return simrsService.getPatient(mrn);
    }

    @GetMapping("/integrations/simrs/patients")
    public Object getSimrsPatients(@RequestParam(required = false, defaultValue = "") String query,
                                   @RequestParam(required = false, defaultValue = "") String cursor,
                                   @RequestParam(defaultValue = "50") int limit) {
        if (limit < 1 || limit > 100) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "limit harus 1..100");
        return simrsService.getPatients(query, cursor, limit);
    }

    @PostMapping("/integrations/simrs/delivery-status")
    public Map<String, Object> updateDeliveryStatus(@RequestBody DeliveryStatusReq req) {
        try {
            return simrsService.postDeliveryStatus(req.requestCode(), req.toStatus(), req.note(), req.compartmentNo(), req.idempotencyKey());
        } catch (SimrsClientService.SimrsWriteRejectedException e) {
            throw new ResponseStatusException(org.springframework.http.HttpStatusCode.valueOf(e.statusCode()), e.getMessage());
        } catch (IllegalArgumentException e) {
            if (e.getMessage() != null && e.getMessage().contains("serah-terima")) {
                throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, e.getMessage());
            }
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage());
        } catch (IllegalStateException e) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, e.getMessage());
        } catch (Exception e) {
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, e.getMessage());
        }
    }

    // Legacy path name; authorization follows the operation, not the word "admin".

    @GetMapping("/simrs/admin/config")
    public Map<String, Object> getSimrsAdminConfig() {
        return adminService.getConfig();
    }

    @PostMapping("/simrs/admin/config")
    public Map<String, Object> updateSimrsAdminConfig(@RequestBody Map<String, Object> patch, Authentication user,
                                                      HttpServletRequest request) {
        reauthentication.consume(request, user, "SIMRS_CONFIG");
        String candidate = patch == null ? null : Objects.toString(patch.get("baseUrl"), null);
        try {
            simrsService.testConnection(candidate);
            Map<String, Object> config = adminService.updateConfig(patch, user.getName());
            simrsService.configurationChanged();
            accessAudit.record(user.getName(), "SIMRS_CONFIG", "CONFIG", "SIMRS", "ACCEPTED");
            return config;
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage());
        } catch (IllegalStateException e) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, e.getMessage());
        }
    }

    @PatchMapping("/simrs/admin/config")
    public Map<String, Object> patchSimrsAdminConfig(@RequestBody Map<String, Object> patch, Authentication user,
                                                     HttpServletRequest request) {
        return updateSimrsAdminConfig(patch, user, request);
    }

    @PostMapping("/simrs/admin/config/test")
    public Map<String, Object> testSimrsAdminConfig(@RequestBody Map<String, Object> patch) {
        String candidate = patch == null ? null : Objects.toString(patch.get("baseUrl"), null);
        try {
            return simrsService.testConnection(candidate);
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage());
        } catch (IllegalStateException e) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, e.getMessage());
        }
    }

    @PostMapping("/simrs/admin/mission/reassign")
    public Map<String, Object> reassignMission(@RequestBody ReassignReq req, Authentication user) {
        if (req == null || req.missionId() == null || req.robotId() == null || req.robotId().isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "missionId dan robotId wajib diisi");
        }
        try {
            return adminService.reassignMission(req.missionId(), req.robotId(), user.getName());
        } catch (NoSuchElementException e) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, e.getMessage());
        } catch (IllegalStateException e) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, e.getMessage());
        }
    }

    @PostMapping("/simrs/admin/mission/reassign-batch")
    public List<Map<String, Object>> reassignBatch(@RequestBody List<Map<String, Object>> items, Authentication user) {
        return adminService.reassignBatch(items, user.getName());
    }

    private SimulatedRobotService simulator() {
        if (robotService == null) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Legacy mission lifecycle hanya tersedia pada ROBOT_MODE=sim");
        }
        return robotService;
    }

    public record MissionReq(UUID waypointId, String roomCode, String requestCode, Integer compartmentNo) {}
    public record CommandReq(String command, Map<String, Object> params) {}
    public record DeliveryStatusReq(String requestCode, String toStatus, String note, Integer compartmentNo, String idempotencyKey) {}
    public record ReassignReq(UUID missionId, String robotId) {}
}

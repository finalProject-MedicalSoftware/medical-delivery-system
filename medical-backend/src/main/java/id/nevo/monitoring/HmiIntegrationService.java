package id.nevo.monitoring;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.nio.charset.StandardCharsets;
import java.security.AlgorithmParameters;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.X509EncodedKeySpec;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/** Dormant, HTTPS-only HMI identity and observation infrastructure. No physical receipt path. */
@Service
public class HmiIntegrationService {
    private final JdbcTemplate db;
    private final SimrsClientService simrs;
    private final SimulatorVoiceIdentityService simulatorIdentity;
    private final SimrsOutboundSyncService outbox;
    @org.springframework.beans.factory.annotation.Value("${nevo.hmi.pickup-timeout-seconds:15}")
    private int pickupTimeoutSeconds = 15;
    private final SecureRandom random = new SecureRandom();

    @Autowired
    public HmiIntegrationService(JdbcTemplate db, SimrsClientService simrs, SimulatorVoiceIdentityService simulatorIdentity, SimrsOutboundSyncService outbox) {
        this.db = db; this.simrs = simrs; this.simulatorIdentity = simulatorIdentity;
        this.outbox = outbox;
    }
    HmiIntegrationService(JdbcTemplate db, SimrsClientService simrs) { this(db, simrs, null, null); }

    static ResponseStatusException reject(HttpStatus status, String message) {
        return new ResponseStatusException(status, message);
    }

    static UUID uuid(String raw) {
        try { return UUID.fromString(raw); }
        catch (Exception e) { throw reject(HttpStatus.BAD_REQUEST, "ID tidak valid"); }
    }

    static String sha256(String value) {
        try {
            byte[] bytes = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
            return java.util.HexFormat.of().formatHex(bytes);
        } catch (Exception e) { throw new IllegalStateException("SHA-256 tidak tersedia", e); }
    }

    private static Instant parsedInstant(String value) {
        try { return Instant.parse(value); }
        catch (Exception e) { return null; }
    }

    private static PublicKey key(String encoded) {
        try {
            byte[] der = Base64.getUrlDecoder().decode(encoded);
            if (der.length > 512) throw new IllegalArgumentException();
            PublicKey key = KeyFactory.getInstance("EC").generatePublic(new X509EncodedKeySpec(der));
            if (!(key instanceof ECPublicKey ec)) throw new IllegalArgumentException();
            AlgorithmParameters params = AlgorithmParameters.getInstance("EC");
            params.init(new ECGenParameterSpec("secp256r1"));
            var expected = params.getParameterSpec(java.security.spec.ECParameterSpec.class);
            if (!ec.getParams().getCurve().equals(expected.getCurve()) ||
                    !ec.getParams().getGenerator().equals(expected.getGenerator()) ||
                    !ec.getParams().getOrder().equals(expected.getOrder()) ||
                    ec.getParams().getCofactor() != expected.getCofactor()) throw new IllegalArgumentException();
            return key;
        } catch (Exception e) { throw reject(HttpStatus.BAD_REQUEST, "Kunci perangkat tidak valid"); }
    }

    private static void verify(String encodedKey, String message, String encodedSignature) {
        try {
            byte[] bytes = Base64.getUrlDecoder().decode(encodedSignature);
            if (bytes.length > 144) throw new IllegalArgumentException();
            Signature signature = Signature.getInstance("SHA256withECDSA");
            signature.initVerify(key(encodedKey));
            signature.update(message.getBytes(StandardCharsets.UTF_8));
            if (signature.verify(bytes)) return;
        } catch (ResponseStatusException e) { throw e; }
        catch (Exception ignored) { }
        throw reject(HttpStatus.UNAUTHORIZED, "Bukti kunci perangkat tidak valid");
    }

    private String nonce() {
        byte[] bytes = new byte[32];
        random.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    /** Operator supplies a public key transferred from a physically inspected HMI. */
    public List<Map<String, Object>> devices() {
        List<Map<String, Object>> result = new ArrayList<>();
        for (Map<String, Object> row : db.queryForList(
                "SELECT device_id,robot_id,public_key,status,pairing_scope,proof_at,approved_at,revoked_at,created_at " +
                        "FROM m_hmi_device ORDER BY created_at DESC LIMIT 100")) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("deviceId", row.get("device_id"));
            item.put("robotId", row.get("robot_id"));
            item.put("status", row.get("status"));
            item.put("pairingScope", row.get("pairing_scope"));
            item.put("fingerprint", sha256((String) row.get("public_key")));
            Timestamp proofAt = (Timestamp) row.get("proof_at");
            item.put("proofReady", proofAt != null && proofAt.toInstant().isAfter(Instant.now().minusSeconds(300)));
            item.put("approvedAt", row.get("approved_at"));
            item.put("revokedAt", row.get("revoked_at"));
            item.put("createdAt", row.get("created_at"));
            result.add(item);
        }
        return result;
    }

    @Transactional
    public Map<String, Object> register(String robotId, String publicKey) {
        if (robotId == null || robotId.isBlank() || publicKey == null || publicKey.isBlank() || publicKey.length() > 1024)
            throw reject(HttpStatus.BAD_REQUEST, "Robot dan kunci publik wajib ada");
        String normalizedKey = Base64.getUrlEncoder().withoutPadding().encodeToString(key(publicKey).getEncoded());
        List<String> statuses = db.queryForList("SELECT registration_status FROM m_robot WHERE robot_id=?", String.class, robotId);
        if (statuses.size() != 1 || !"VERIFIED".equals(statuses.get(0)))
            throw reject(HttpStatus.CONFLICT, "Robot belum eligible untuk pairing HMI");
        UUID id = UUID.randomUUID();
        try {
            db.update("INSERT INTO m_hmi_device(device_id,robot_id,public_key,status) VALUES (?,?,?,'PENDING')",
                    id, robotId, normalizedKey);
        } catch (DataIntegrityViolationException ex) {
            throw reject(HttpStatus.CONFLICT, "Kunci perangkat atau robot tidak tersedia untuk pendaftaran");
        }
        return Map.of("deviceId", id, "robotId", robotId, "status", "PENDING", "fingerprint", sha256(normalizedKey));
    }

    /** Separate test-only pairing. Physical VERIFIED and clinical HMI rights are never inherited. */
    @Transactional
    public Map<String, Object> registerSimulatorVoice(String robotId, String publicKey) {
        if (simulatorIdentity == null) throw reject(HttpStatus.SERVICE_UNAVAILABLE, "SIMULATOR_IDENTITY_DISABLED");
        if (robotId == null || robotId.isBlank() || publicKey == null || publicKey.isBlank() || publicKey.length() > 1024)
            throw reject(HttpStatus.BAD_REQUEST, "Robot dan kunci publik wajib ada");
        UUID attestationId = simulatorIdentity.current(robotId);
        String normalizedKey = Base64.getUrlEncoder().withoutPadding().encodeToString(key(publicKey).getEncoded());
        UUID id = UUID.randomUUID();
        try {
            db.update("INSERT INTO m_hmi_device(device_id,robot_id,public_key,status,pairing_scope,simulator_attestation_id) " +
                    "VALUES (?,?,?,'PENDING','SIMULATOR_VOICE_TEST',?)", id, robotId, normalizedKey, attestationId);
        } catch (DataIntegrityViolationException ex) {
            throw reject(HttpStatus.CONFLICT, "Kunci perangkat atau robot tidak tersedia untuk pendaftaran");
        }
        return Map.of("deviceId", id, "robotId", robotId, "status", "PENDING",
                "pairingScope", "SIMULATOR_VOICE_TEST", "fingerprint", sha256(normalizedKey));
    }

    /** A challenge carries no authorization. It is bound to an operator-registered public key. */
    @Transactional
    public Map<String, Object> challenge(UUID deviceId) {
        List<Map<String, Object>> devices = db.queryForList(
                "SELECT status FROM m_hmi_device WHERE device_id=? FOR UPDATE", deviceId);
        if (devices.size() != 1 || "REVOKED".equals(devices.get(0).get("status")))
            throw reject(HttpStatus.NOT_FOUND, "Perangkat tidak tersedia");
        Integer recent = db.queryForObject("SELECT count(*) FROM h_hmi_challenge WHERE device_id=? AND created_at>now()-interval '10 minutes'", Integer.class, deviceId);
        if (recent != null && recent >= 5) throw reject(HttpStatus.TOO_MANY_REQUESTS, "Challenge terlalu sering");
        UUID id = UUID.randomUUID();
        String value = nonce();
        db.update("INSERT INTO h_hmi_challenge(challenge_id,device_id,nonce,expires_at) VALUES (?,?,?,now()+interval '2 minutes')",
                id, deviceId, value);
        return Map.of("challengeId", id, "nonce", value, "expiresInSeconds", 120);
    }

    /** Pending devices only prove possession; they cannot self-approve. */
    @Transactional
    public Map<String, Object> prove(UUID deviceId, UUID challengeId, String proof) {
        List<Map<String, Object>> rows = db.queryForList(
                "SELECT d.public_key,d.status,c.nonce FROM m_hmi_device d JOIN h_hmi_challenge c ON c.device_id=d.device_id " +
                        "WHERE d.device_id=? AND c.challenge_id=? AND c.expires_at>now() AND c.consumed_at IS NULL FOR UPDATE OF c",
                deviceId, challengeId);
        if (rows.size() != 1) throw reject(HttpStatus.UNAUTHORIZED, "Challenge tidak berlaku");
        Map<String, Object> row = rows.get(0);
        if (proof == null) throw reject(HttpStatus.UNAUTHORIZED, "Bukti kunci wajib ada");
        verify((String) row.get("public_key"), challengeId + ":" + row.get("nonce"), proof);
        db.update("UPDATE h_hmi_challenge SET consumed_at=now() WHERE challenge_id=?", challengeId);
        if ("PENDING".equals(row.get("status"))) {
            db.update("UPDATE m_hmi_device SET proof_at=now() WHERE device_id=?", deviceId);
            return Map.of("status", "AWAITING_OPERATOR_APPROVAL");
        }
        if (!"ACTIVE".equals(row.get("status"))) throw reject(HttpStatus.FORBIDDEN, "Perangkat dicabut");
        List<Map<String, Object>> scope = db.queryForList("SELECT robot_id,pairing_scope,simulator_attestation_id " +
                "FROM m_hmi_device WHERE device_id=?", deviceId);
        if (scope.size() != 1) throw reject(HttpStatus.UNAUTHORIZED, "Perangkat tidak tersedia");
        if ("SIMULATOR_VOICE_TEST".equals(scope.get(0).get("pairing_scope"))) {
            if (simulatorIdentity == null) throw reject(HttpStatus.SERVICE_UNAVAILABLE, "SIMULATOR_IDENTITY_DISABLED");
            simulatorIdentity.require((String) scope.get(0).get("robot_id"),
                    (UUID) scope.get(0).get("simulator_attestation_id"));
            UUID sessionId = UUID.randomUUID();
            db.update("INSERT INTO h_hmi_session(session_id,device_id,expires_at) VALUES (?,?,now()+interval '5 minutes')",
                    sessionId, deviceId);
            return Map.of("status", "SESSION_ISSUED", "sessionId", sessionId, "expiresInSeconds", 300);
        }
        Integer eligible = db.queryForObject(
                "SELECT count(*) FROM m_hmi_device d JOIN m_robot r ON r.robot_id=d.robot_id " +
                        "WHERE d.device_id=? AND r.registration_status='VERIFIED'", Integer.class, deviceId);
        if (eligible == null || eligible != 1) throw reject(HttpStatus.CONFLICT, "Robot tidak eligible untuk sesi HMI");
        UUID sessionId = UUID.randomUUID();
        db.update("INSERT INTO h_hmi_session(session_id,device_id,expires_at) VALUES (?,?,now()+interval '5 minutes')", sessionId, deviceId);
        return Map.of("status", "SESSION_ISSUED", "sessionId", sessionId, "expiresInSeconds", 300);
    }

    @Transactional
    public void approve(UUID deviceId, String operator) {
        List<Map<String, Object>> scope = db.queryForList("SELECT robot_id,pairing_scope,simulator_attestation_id " +
                "FROM m_hmi_device WHERE device_id=?", deviceId);
        if (scope.size() != 1) throw reject(HttpStatus.NOT_FOUND, "Perangkat tidak tersedia");
        if ("SIMULATOR_VOICE_TEST".equals(scope.get(0).get("pairing_scope"))) {
            if (simulatorIdentity == null) throw reject(HttpStatus.SERVICE_UNAVAILABLE, "SIMULATOR_IDENTITY_DISABLED");
            simulatorIdentity.require((String) scope.get(0).get("robot_id"),
                    (UUID) scope.get(0).get("simulator_attestation_id"));
        }
        int updated;
        try {
            updated = db.update("UPDATE m_hmi_device SET status='ACTIVE',approved_by=?,approved_at=now() " +
                            "WHERE device_id=? AND status='PENDING' AND proof_at>now()-interval '5 minutes'",
                    operator, deviceId);
        } catch (DataIntegrityViolationException ex) {
            throw reject(HttpStatus.CONFLICT, "Robot sudah memiliki HMI aktif");
        }
        if (updated != 1) throw reject(HttpStatus.CONFLICT, "Proof pairing tidak tersedia atau kedaluwarsa");
    }

    @Transactional
    public void revoke(UUID deviceId) {
        int updated = db.update("UPDATE m_hmi_device SET status='REVOKED',revoked_at=now() WHERE device_id=? AND status<>'REVOKED'", deviceId);
        if (updated != 1) throw reject(HttpStatus.NOT_FOUND, "Perangkat tidak aktif");
        db.update("UPDATE h_hmi_session SET revoked_at=now() WHERE device_id=? AND revoked_at IS NULL", deviceId);
    }

    public record Principal(UUID deviceId, UUID sessionId, String robotId) { }

    /** A device session is never sufficient without a fresh per-request P-256 signature. */
    @Transactional
    public Principal authenticate(HttpServletRequest req, String body) {
        return authenticate(req, body, false);
    }

    public Principal authenticateVoice(HttpServletRequest req, String body) {
        return authenticate(req, body, true);
    }

    private Principal authenticate(HttpServletRequest req, String body, boolean voice) {
        UUID sessionId;
        try { sessionId = UUID.fromString(req.getHeader("X-HMI-Session")); }
        catch (Exception e) { throw reject(HttpStatus.UNAUTHORIZED, "Sesi HMI tidak sah"); }
        String nonce = req.getHeader("X-HMI-Nonce");
        String timestamp = req.getHeader("X-HMI-Timestamp");
        String proof = req.getHeader("X-HMI-Signature");
        if (nonce == null || !nonce.matches("[A-Za-z0-9_-]{20,80}") || timestamp == null || proof == null)
            throw reject(HttpStatus.UNAUTHORIZED, "Bukti request HMI tidak lengkap");
        long epoch;
        try { epoch = Long.parseLong(timestamp); }
        catch (Exception e) { throw reject(HttpStatus.UNAUTHORIZED, "Waktu request tidak valid"); }
        long now = Instant.now().getEpochSecond();
        if (epoch < now - 30 || epoch > now + 30)
            throw reject(HttpStatus.UNAUTHORIZED, "Request HMI kedaluwarsa");
        List<Map<String, Object>> rows = db.queryForList(
                "SELECT s.device_id,d.robot_id,d.public_key,d.simulator_attestation_id FROM h_hmi_session s JOIN m_hmi_device d ON d.device_id=s.device_id " +
                        "JOIN m_robot r ON r.robot_id=d.robot_id " +
                        "WHERE s.session_id=? AND s.expires_at>now() AND s.revoked_at IS NULL " +
                        (voice ? "AND d.status='ACTIVE' AND d.pairing_scope='SIMULATOR_VOICE_TEST'" :
                                "AND d.status='ACTIVE' AND d.pairing_scope='PHYSICAL' AND r.registration_status='VERIFIED'"), sessionId);
        if (rows.size() != 1) throw reject(HttpStatus.UNAUTHORIZED, "Sesi HMI tidak sah");
        if (voice) {
            if (simulatorIdentity == null) throw reject(HttpStatus.SERVICE_UNAVAILABLE, "SIMULATOR_IDENTITY_DISABLED");
            simulatorIdentity.require((String) rows.get(0).get("robot_id"),
                    (UUID) rows.get(0).get("simulator_attestation_id"));
        }
        String canonical = req.getMethod() + "\n" + req.getRequestURI() + "\n" + sha256(body) + "\n" + sessionId + "\n" + nonce + "\n" + timestamp;
        verify((String) rows.get(0).get("public_key"), canonical, proof);
        int inserted = db.update("INSERT INTO h_hmi_request_nonce(session_id,nonce) VALUES (?,?) ON CONFLICT DO NOTHING", sessionId, nonce);
        if (inserted != 1) throw reject(HttpStatus.CONFLICT, "Request HMI duplikat");
        return new Principal((UUID) rows.get(0).get("device_id"), sessionId, (String) rows.get(0).get("robot_id"));
    }

    /** Context is informational: robot/controller arrival is not authenticated yet. */
    public Map<String, Object> context(Principal principal, int pickupTimeoutSeconds) {
        List<Map<String, Object>> rows = currentStop(principal);
        Map<String, Object> row = rows.get(0);
        UUID stopId = (UUID) row.get("id");
        List<String> requestCodes = db.queryForList("SELECT request_code FROM t_mission_delivery_request WHERE mission_id=? ORDER BY request_code", String.class, stopId);
        if (requestCodes.isEmpty() || row.get("bed_id") == null || row.get("compartment_no") == null)
            throw reject(HttpStatus.CONFLICT, "Context stop tidak lengkap");
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("stopMissionId", stopId);
        result.put("manifestId", row.get("manifest_id"));
        result.put("robotId", principal.robotId());
        result.put("bedId", row.get("bed_id"));
        result.put("compartmentNo", row.get("compartment_no"));
        result.put("requestCodes", requestCodes);
        result.put("contextVersion", ((Timestamp) row.get("updated_at")).toInstant().toString());
        result.put("navigationStatus", row.get("status"));
        result.put("simulated", row.get("simulated"));
        result.put("physicalDeliveryConfirmed", false);
        result.put("controllerReady", false);
        result.put("pickupTimeoutSeconds", pickupTimeoutSeconds);
        return result;
    }

    /** Only the unique running stop, or a recent last navigated stop, is observable. */
    private List<Map<String, Object>> currentStop(Principal principal) {
        List<Map<String, Object>> arrived = db.queryForList(
                "SELECT m.id,m.manifest_id,m.manifest_sequence,m.status::text AS status,m.simulated,m.bed_id,m.updated_at,dc.compartment_no " +
                "FROM t_mission m JOIN t_delivery_compartment dc ON dc.mission_id=m.id " +
                "WHERE m.robot_id=? AND m.manifest_id IS NOT NULL AND NOT m.simulated AND m.status='SUCCEEDED' " +
                "AND m.controller_session_epoch IS NOT NULL AND m.updated_at>now()-interval '10 minutes' " +
                "AND NOT EXISTS (SELECT 1 FROM t_mission newer WHERE newer.robot_id=m.robot_id AND NOT newer.simulated " +
                "AND ((newer.manifest_id IS DISTINCT FROM m.manifest_id AND newer.created_at>m.created_at) OR " +
                "(newer.manifest_id=m.manifest_id AND newer.manifest_sequence>m.manifest_sequence AND newer.status IN ('SUCCEEDED','UNKNOWN')))) " +
                "ORDER BY m.updated_at DESC LIMIT 2", principal.robotId());
        if (arrived.size() == 1) return arrived;
        if (arrived.size() > 1) throw reject(HttpStatus.CONFLICT, "Stop aktif tidak dapat dipastikan");
        List<Map<String, Object>> rows = db.queryForList(
                "SELECT m.id,m.manifest_id,m.manifest_sequence,m.status::text AS status,m.simulated,m.bed_id,m.updated_at,dc.compartment_no " +
                        "FROM t_mission m JOIN t_delivery_compartment dc ON dc.mission_id=m.id " +
                        "WHERE m.robot_id=? AND m.manifest_id IS NOT NULL AND m.status='EXECUTING' ORDER BY m.updated_at DESC LIMIT 2",
                principal.robotId());
        if (rows.isEmpty()) rows = db.queryForList(
                "SELECT m.id,m.manifest_id,m.manifest_sequence,m.status::text AS status,m.simulated,m.bed_id,m.updated_at,dc.compartment_no " +
                        "FROM t_mission m JOIN t_delivery_compartment dc ON dc.mission_id=m.id " +
                        "WHERE m.robot_id=? AND m.manifest_id IS NOT NULL AND m.status='SUCCEEDED' " +
                        "AND m.updated_at>now()-interval '10 minutes' " +
                        "AND NOT EXISTS (SELECT 1 FROM t_mission newer WHERE newer.manifest_id=m.manifest_id " +
                        "AND newer.manifest_sequence>m.manifest_sequence AND newer.status IN ('EXECUTING','SUCCEEDED')) " +
                        "ORDER BY m.updated_at DESC LIMIT 2", principal.robotId());
        if (rows.size() != 1) throw reject(HttpStatus.CONFLICT, "Stop aktif tidak dapat dipastikan");
        return rows;
    }

    /** Identity-only check. A valid scan never unlocks a tray or confirms pickup. */
    public Map<String, Object> verifyQr(Principal principal, UUID stopId, String version, String scanUrl) {
        if (scanUrl == null || scanUrl.isBlank() || scanUrl.length() > 512 || version == null)
            throw reject(HttpStatus.BAD_REQUEST, "Scan/context tidak valid");
        List<Map<String, Object>> rows = db.queryForList(
                "SELECT m.patient_mrn,m.room_code,m.bed_id,m.placement_updated_at,m.updated_at,m.status::text AS status,m.simulated,dc.compartment_no,dc.patient_mrn AS tray_patient_mrn " +
                        "FROM t_mission m JOIN t_delivery_compartment dc ON dc.mission_id=m.id " +
                        "WHERE m.id=? AND m.robot_id=? AND m.manifest_id IS NOT NULL",
                stopId, principal.robotId());
        if (rows.size() != 1) throw reject(HttpStatus.CONFLICT, "Stop/robot tidak cocok");
        Map<String, Object> stop = rows.get(0);
        if (!stopId.equals(currentStop(principal).get(0).get("id")))
            throw reject(HttpStatus.CONFLICT, "Stop bukan context terkini");
        if (!"SUCCEEDED".equals(stop.get("status")) ||
                !version.equals(((Timestamp) stop.get("updated_at")).toInstant().toString()) ||
                stop.get("patient_mrn") == null || stop.get("room_code") == null ||
                stop.get("bed_id") == null || stop.get("compartment_no") == null ||
                !stop.get("patient_mrn").equals(stop.get("tray_patient_mrn")))
            throw reject(HttpStatus.CONFLICT, "Stop tidak siap atau context usang");
        String mrn = (String) stop.get("patient_mrn");
        final JsonNode scan;
        final JsonNode live;
        try { scan = simrs.verifyWristband(mrn, scanUrl); live = simrs.getPatient(mrn); }
        catch (Exception e) { throw reject(HttpStatus.SERVICE_UNAVAILABLE, "SIMRS tidak dapat memverifikasi gelang"); }
        JsonNode patient = live.path("patient");
        Instant placement = stop.get("placement_updated_at") instanceof Timestamp timestamp
                ? timestamp.toInstant() : null;
        Instant currentPlacement = parsedInstant(patient.path("placementUpdatedAt").asText());
        Instant scanPlacement = parsedInstant(scan.path("placementUpdatedAt").asText());
        if (!scan.path("valid").asBoolean(false) || !patient.path("active").asBoolean(false) ||
                !patient.path("isInfectious").asBoolean(false) ||
                !stop.get("room_code").equals(scan.path("roomCode").asText()) ||
                !stop.get("bed_id").equals(scan.path("bedId").asText()) ||
                !stop.get("room_code").equals(patient.path("roomCode").asText()) ||
                !stop.get("bed_id").equals(patient.path("bedId").asText()) ||
                placement == null || !placement.equals(currentPlacement) || !placement.equals(scanPlacement))
            throw reject(HttpStatus.CONFLICT, "Identitas atau placement tidak cocok");
        List<String> codes = db.queryForList(
                "SELECT request_code FROM t_mission_delivery_request WHERE mission_id=? AND patient_mrn=?", String.class, stopId, mrn);
        Integer allCodes = db.queryForObject("SELECT count(*) FROM t_mission_delivery_request WHERE mission_id=?", Integer.class, stopId);
        if (allCodes == null || allCodes != codes.size())
            throw reject(HttpStatus.CONFLICT, "Asosiasi request/pasien tidak konsisten");
        if (codes.isEmpty() || !live.path("activeDeliveries").isArray())
            throw reject(HttpStatus.CONFLICT, "Request obat tidak dapat diverifikasi");
        for (String code : codes) {
            boolean approved = false;
            for (JsonNode delivery : live.path("activeDeliveries")) {
                if (code.equals(delivery.path("requestCode").asText()) &&
                        "APPROVED".equals(delivery.path("verificationStatus").asText()) &&
                        stop.get("room_code").equals(delivery.path("roomCode").asText()) &&
                        !delivery.path("prescriptionItemId").asText("").isBlank()) { approved = true; break; }
            }
            if (!approved) throw reject(HttpStatus.CONFLICT, "Request obat berubah atau tidak disetujui");
        }
        return Map.of("stopMissionId", stopId, "identityMatch", true,
                "decision", "MATCHED_ONLY", "simulated", stop.get("simulated"),
                "bedsideAuthorized", false, "physicalDeliveryConfirmed", false);
    }

    @Transactional
    public Map<String, Object> record(Principal principal, UUID eventId, UUID stopId, String eventType, String version, String body) {
        if (!List.of("PRESENT_DONE", "HMI_REPORT", "HMI_PICKUP_TIMEOUT").contains(eventType) ||
                version == null || version.length() > 80)
            throw reject(HttpStatus.BAD_REQUEST, "Event bedside tidak valid");
        List<Map<String, Object>> active = db.queryForList(
                "SELECT s.session_id FROM h_hmi_session s JOIN m_hmi_device d ON d.device_id=s.device_id " +
                        "JOIN m_robot r ON r.robot_id=d.robot_id " +
                        "WHERE s.session_id=? AND s.device_id=? AND d.robot_id=? AND s.expires_at>now() " +
                        "AND s.revoked_at IS NULL AND d.status='ACTIVE' AND r.registration_status='VERIFIED' FOR UPDATE OF d",
                principal.sessionId(), principal.deviceId(), principal.robotId());
        if (active.size() != 1) throw reject(HttpStatus.UNAUTHORIZED, "Sesi HMI telah dicabut");
        String hash = sha256(body);
        List<Map<String, Object>> prior = db.queryForList(
                "SELECT device_id,payload_sha256,decision,recorded_at FROM h_hmi_bedside_event WHERE event_id=?", eventId);
        if (!prior.isEmpty()) {
            Map<String, Object> saved = prior.get(0);
            if (!principal.deviceId().equals(saved.get("device_id")) || !hash.equals(saved.get("payload_sha256")))
                throw reject(HttpStatus.CONFLICT, "eventId telah digunakan dengan payload berbeda");
            return Map.of("eventId", eventId, "decision", saved.get("decision"), "recordedAt", saved.get("recorded_at"), "physicalDeliveryConfirmed", false);
        }
        if (!stopId.equals(currentStop(principal).get(0).get("id")))
            throw reject(HttpStatus.CONFLICT, "Stop bukan context terkini");
        List<Map<String, Object>> rows = db.queryForList(
                "SELECT m.updated_at,m.status::text AS status,m.simulated,m.controller_session_epoch FROM t_mission m WHERE m.id=? AND m.robot_id=? AND m.status IN ('EXECUTING','SUCCEEDED') FOR UPDATE", stopId, principal.robotId());
        if (rows.size() != 1 || !version.equals(((Timestamp) rows.get(0).get("updated_at")).toInstant().toString()))
            throw reject(HttpStatus.CONFLICT, "Context stop kedaluwarsa atau tidak aktif");
        boolean pickupTimeout = "HMI_PICKUP_TIMEOUT".equals(eventType);
        Map<String, Object> stop = rows.get(0);
        if (pickupTimeout && (!"SUCCEEDED".equals(stop.get("status")) || Boolean.TRUE.equals(stop.get("simulated"))
                || stop.get("controller_session_epoch") == null
                || ((Timestamp) stop.get("updated_at")).toInstant()
                        .plusSeconds(Math.max(1, pickupTimeoutSeconds)).isAfter(Instant.now())))
            throw reject(HttpStatus.CONFLICT, "Batas waktu pengambilan belum terbukti untuk stop ini");
        if (pickupTimeout && db.queryForList(
                "SELECT 1 FROM t_mission_delivery_request WHERE mission_id=? LIMIT 1", Integer.class, stopId).isEmpty())
            throw reject(HttpStatus.CONFLICT, "Permintaan SIMRS untuk stop tidak ditemukan");
        int inserted = db.update("INSERT INTO h_hmi_bedside_event(event_id,device_id,session_id,stop_mission_id,event_type,context_version,payload_sha256,decision) " +
                        "VALUES (?,?,?,?,?,?,?,'RECORDED') ON CONFLICT(event_id) DO NOTHING",
                eventId, principal.deviceId(), principal.sessionId(), stopId, eventType, version, hash);
        if (inserted == 0) {
            Map<String, Object> saved = db.queryForMap(
                    "SELECT device_id,payload_sha256 FROM h_hmi_bedside_event WHERE event_id=?", eventId);
            if (!principal.deviceId().equals(saved.get("device_id")) || !hash.equals(saved.get("payload_sha256")))
                throw reject(HttpStatus.CONFLICT, "eventId telah digunakan dengan payload berbeda");
        }
        if (inserted == 1 && pickupTimeout)
            outbox.enqueueMission(stopId, "NOT_COLLECTED", "HMI melaporkan pengambilan melewati batas waktu", null);
        return event(principal, eventId);
    }

    public Map<String, Object> event(Principal principal, UUID eventId) {
        List<Map<String, Object>> rows = db.queryForList(
                "SELECT decision,recorded_at FROM h_hmi_bedside_event WHERE event_id=? AND device_id=?", eventId, principal.deviceId());
        if (rows.size() != 1) throw reject(HttpStatus.NOT_FOUND, "Event tidak ditemukan");
        return Map.of("eventId", eventId, "decision", rows.get(0).get("decision"),
                "recordedAt", rows.get(0).get("recorded_at"), "physicalDeliveryConfirmed", false);
    }
}

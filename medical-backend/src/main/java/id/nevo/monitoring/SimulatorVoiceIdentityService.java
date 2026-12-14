package id.nevo.monitoring;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Attests the in-process simulator for synthetic HMI/voice only; never marks a physical robot VERIFIED. */
@Service
public class SimulatorVoiceIdentityService {
    private final JdbcTemplate db;
    private final ObjectProvider<SimulatedRobotService> simulator;
    private final boolean testEnabled;
    private final boolean voiceEnabled;
    private final boolean syntheticEnabled;
    private final String mode;
    private final String environmentId;
    private final SecureRandom random = new SecureRandom();

    public SimulatorVoiceIdentityService(JdbcTemplate db, ObjectProvider<SimulatedRobotService> simulator,
            @Value("${nevo.simulator.identity.test-enabled:false}") boolean testEnabled,
            @Value("${nevo.voice.enabled:false}") boolean voiceEnabled,
            @Value("${nevo.voice.synthetic-enabled:false}") boolean syntheticEnabled,
            @Value("${nevo.robot.mode:sim}") String mode,
            @Value("${nevo.simulator.identity.environment-id:}") String environmentId) {
        this.db = db; this.simulator = simulator; this.testEnabled = testEnabled;
        this.voiceEnabled = voiceEnabled; this.syntheticEnabled = syntheticEnabled;
        this.mode = mode; this.environmentId = environmentId;
    }

    private static ResponseStatusException deny(String reason) {
        return new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, reason);
    }

    public void requireTestMode() {
        if (!testEnabled || !voiceEnabled || !syntheticEnabled || !"sim".equalsIgnoreCase(mode) ||
                environmentId == null || !environmentId.matches("test-[A-Za-z0-9_-]{12,80}") ||
                simulator.getIfAvailable() == null)
            throw deny("SIMULATOR_IDENTITY_DISABLED");
    }

    private SimulatedRobotService.SimulatorProof proof(String robotId) {
        requireTestMode();
        if (robotId == null || robotId.isBlank())
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "SIMULATOR_ROBOT_REQUIRED");
        byte[] nonce = new byte[32]; random.nextBytes(nonce);
        String challenge = Base64.getUrlEncoder().withoutPadding().encodeToString(nonce);
        var candidate = simulator.getObject().signIdentityChallenge(environmentId, challenge);
        if (!robotId.equals(candidate.robotId())) throw deny("SIMULATOR_ROBOT_MISMATCH");
        try {
            byte[] publicDer = Base64.getUrlDecoder().decode(candidate.publicKey());
            var publicKey = KeyFactory.getInstance("EC").generatePublic(new X509EncodedKeySpec(publicDer));
            Signature verifier = Signature.getInstance("SHA256withECDSA");
            verifier.initVerify(publicKey);
            verifier.update((robotId + "\n" + candidate.instanceId() + "\n" + environmentId + "\n" + challenge)
                    .getBytes(StandardCharsets.UTF_8));
            if (!verifier.verify(Base64.getUrlDecoder().decode(candidate.signature())))
                throw deny("SIMULATOR_PROOF_INVALID");
        } catch (ResponseStatusException ex) { throw ex; }
        catch (Exception ex) { throw deny("SIMULATOR_PROOF_INVALID"); }
        return candidate;
    }

    private static String fingerprint(String publicKey) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(Base64.getUrlDecoder().decode(publicKey)));
        } catch (Exception ex) { throw deny("SIMULATOR_PROOF_INVALID"); }
    }

    @Transactional
    public Map<String, Object> issue(String robotId, String operator) {
        var candidate = proof(robotId);
        List<String> statuses = db.queryForList("SELECT registration_status FROM m_robot WHERE robot_id=? FOR UPDATE",
                String.class, robotId);
        if (statuses.size() != 1 || !List.of("DRAFT", "PENDING_VERIFICATION").contains(statuses.get(0)))
            throw new ResponseStatusException(HttpStatus.CONFLICT, "SIMULATOR_REGISTRY_INELIGIBLE");
        db.update("UPDATE h_simulator_voice_attestation SET revoked_at=now(),revoked_by='SYSTEM_EXPIRED' " +
                "WHERE robot_id=? AND revoked_at IS NULL AND expires_at<=now()", robotId);
        Integer active = db.queryForObject("SELECT count(*) FROM h_simulator_voice_attestation " +
                "WHERE robot_id=? AND revoked_at IS NULL", Integer.class, robotId);
        if (active != null && active > 0)
            throw new ResponseStatusException(HttpStatus.CONFLICT, "SIMULATOR_ATTESTATION_ACTIVE");
        UUID id = UUID.randomUUID();
        db.update("INSERT INTO h_simulator_voice_attestation" +
                        "(attestation_id,robot_id,instance_id,environment_id,public_key_sha256,expires_at,approved_by) " +
                        "VALUES (?,?,?,?,?,now()+interval '30 minutes',?)",
                id, robotId, candidate.instanceId(), environmentId, fingerprint(candidate.publicKey()), operator);
        return Map.of("attestationId", id, "robotId", robotId, "scope", "SIMULATOR_VOICE_TEST",
                "instanceId", candidate.instanceId(), "environmentId", environmentId, "expiresInSeconds", 1800);
    }

    @Transactional
    public void revoke(UUID id, String operator) {
        requireTestMode();
        int updated = db.update("UPDATE h_simulator_voice_attestation SET revoked_at=now(),revoked_by=? " +
                "WHERE attestation_id=? AND revoked_at IS NULL", operator, id);
        if (updated != 1) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "SIMULATOR_ATTESTATION_NOT_FOUND");
        db.update("UPDATE h_hmi_session SET revoked_at=now() WHERE device_id IN " +
                "(SELECT device_id FROM m_hmi_device WHERE simulator_attestation_id=?) AND revoked_at IS NULL", id);
    }

    public UUID current(String robotId) {
        requireTestMode();
        List<UUID> ids = db.queryForList("SELECT attestation_id FROM h_simulator_voice_attestation " +
                "WHERE robot_id=? AND revoked_at IS NULL AND expires_at>now()", UUID.class, robotId);
        if (ids.size() != 1) throw new ResponseStatusException(HttpStatus.CONFLICT, "SIMULATOR_NOT_ATTESTED");
        require(robotId, ids.get(0));
        return ids.get(0);
    }

    public void require(String robotId, UUID attestationId) {
        var candidate = proof(robotId);
        if (attestationId == null) throw new ResponseStatusException(HttpStatus.CONFLICT, "SIMULATOR_NOT_ATTESTED");
        List<Map<String, Object>> rows = db.queryForList("SELECT a.instance_id,a.environment_id,a.public_key_sha256 " +
                "FROM h_simulator_voice_attestation a JOIN m_robot r ON r.robot_id=a.robot_id " +
                "WHERE a.attestation_id=? AND a.robot_id=? AND a.revoked_at IS NULL AND a.expires_at>now() " +
                "AND r.registration_status IN ('DRAFT','PENDING_VERIFICATION')", attestationId, robotId);
        if (rows.size() != 1 || !candidate.instanceId().equals(rows.get(0).get("instance_id")) ||
                !environmentId.equals(rows.get(0).get("environment_id")) ||
                !fingerprint(candidate.publicKey()).equals(rows.get(0).get("public_key_sha256")))
            throw new ResponseStatusException(HttpStatus.CONFLICT, "SIMULATOR_NOT_ATTESTED");
    }
}

package id.nevo.monitoring;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.server.ResponseStatusException;

import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.Signature;
import java.security.spec.ECGenParameterSpec;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class SimulatorVoiceIdentityTest {
    private static final String ENV = "test-simulator-identity-01";
    private final JdbcTemplate db = mock(JdbcTemplate.class);
    private final SimulatedRobotService simulator = mock(SimulatedRobotService.class);
    @SuppressWarnings("unchecked")
    private final ObjectProvider<SimulatedRobotService> provider = mock(ObjectProvider.class);
    private final UUID instanceId = UUID.randomUUID();
    private final KeyPair key = newKey();

    private static KeyPair newKey() {
        try {
            var generator = KeyPairGenerator.getInstance("EC");
            generator.initialize(new ECGenParameterSpec("secp256r1"));
            return generator.generateKeyPair();
        } catch (Exception ex) { throw new AssertionError(ex); }
    }

    private SimulatorVoiceIdentityService service(boolean flag, String mode, String environment) {
        when(provider.getIfAvailable()).thenReturn(simulator);
        when(provider.getObject()).thenReturn(simulator);
        when(simulator.signIdentityChallenge(anyString(), anyString())).thenAnswer(invocation -> {
            String env = invocation.getArgument(0), nonce = invocation.getArgument(1);
            var signer = Signature.getInstance("SHA256withECDSA");
            signer.initSign(key.getPrivate());
            signer.update(("NEVO-01\n" + instanceId + "\n" + env + "\n" + nonce)
                    .getBytes(StandardCharsets.UTF_8));
            return new SimulatedRobotService.SimulatorProof("NEVO-01", instanceId,
                    Base64.getUrlEncoder().withoutPadding().encodeToString(key.getPublic().getEncoded()),
                    Base64.getUrlEncoder().withoutPadding().encodeToString(signer.sign()));
        });
        return new SimulatorVoiceIdentityService(db, provider, flag, true, true, mode, environment);
    }

    @Test
    void realModeFlagOffAndMissingTestEnvironmentFailClosed() {
        for (var service : List.of(service(false, "sim", ENV), service(true, "real", ENV),
                service(true, "sim", "production"))) {
            var ex = assertThrows(ResponseStatusException.class, () -> service.current("NEVO-01"));
            assertEquals(HttpStatus.SERVICE_UNAVAILABLE, ex.getStatusCode());
        }
        verifyNoInteractions(db);
    }

    @Test
    void onlyTheRunningSimulatorRobotCanBeAttested() {
        var service = service(true, "sim", ENV);
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, assertThrows(ResponseStatusException.class,
                () -> service.issue("OTHER-01", "operator")).getStatusCode());
        verifyNoInteractions(db);
    }

    @Test
    void issueUsesExplicitSeparateAttestationAndNeverUpdatesRobotStatus() {
        var service = service(true, "sim", ENV);
        when(db.queryForList(startsWith("SELECT registration_status"), eq(String.class), eq("NEVO-01")))
                .thenReturn(List.of("DRAFT"));
        var issued = service.issue("NEVO-01", "operator");
        assertEquals("SIMULATOR_VOICE_TEST", issued.get("scope"));
        verify(db).update(startsWith("INSERT INTO h_simulator_voice_attestation"), any(), eq("NEVO-01"),
                eq(instanceId), eq(ENV), anyString(), eq("operator"));
        verify(db, never()).update(contains("UPDATE m_robot"), any(Object[].class));
    }

    @Test
    void expiredRevokedOrWrongBindingCannotAuthorizeVoice() {
        var service = service(true, "sim", ENV);
        UUID id = UUID.randomUUID();
        assertEquals(HttpStatus.CONFLICT, assertThrows(ResponseStatusException.class,
                () -> service.require("NEVO-01", id)).getStatusCode());
        String fingerprint;
        try { fingerprint = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(key.getPublic().getEncoded())); }
        catch (Exception ex) { throw new AssertionError(ex); }
        when(db.queryForList(startsWith("SELECT a.instance_id"), eq(id), eq("NEVO-01")))
                .thenReturn(List.of(Map.of("instance_id", instanceId, "environment_id", "wrong-test-environment",
                        "public_key_sha256", fingerprint)));
        assertEquals(HttpStatus.CONFLICT, assertThrows(ResponseStatusException.class,
                () -> service.require("NEVO-01", id)).getStatusCode());
        when(db.queryForList(startsWith("SELECT a.instance_id"), eq(id), eq("NEVO-01")))
                .thenReturn(List.of(Map.of("instance_id", instanceId, "environment_id", ENV,
                        "public_key_sha256", fingerprint)));
        assertDoesNotThrow(() -> service.require("NEVO-01", id));
    }
}

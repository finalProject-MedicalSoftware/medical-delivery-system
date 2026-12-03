package id.nevo.monitoring;

import java.util.Objects;
import java.util.UUID;

/** Offline comparison only. A metadata match is not proof of robot attestation. */
public final class MapIdentityCompatibility {
    private MapIdentityCompatibility() { }

    public record Identity(UUID mapId, String yamlChecksum, String imageChecksum, String frameId) { }

    public static String assess(Identity web, Identity reported, boolean authenticatedAttestation) {
        if (web == null || reported == null || reported.mapId() == null) return "ROBOT_MAP_UNKNOWN";
        if (!Objects.equals(web.mapId(), reported.mapId())
                || !knownEqual(web.yamlChecksum(), reported.yamlChecksum())
                || !knownEqual(web.imageChecksum(), reported.imageChecksum())
                || !knownEqual(web.frameId(), reported.frameId())) return "ROBOT_MAP_MISMATCH";
        return authenticatedAttestation ? "ROBOT_MAP_CONFIRMED" : "ROBOT_MAP_UNKNOWN";
    }

    private static boolean knownEqual(String left, String right) {
        return left != null && !left.isBlank() && right != null && !right.isBlank() && left.equals(right);
    }
}

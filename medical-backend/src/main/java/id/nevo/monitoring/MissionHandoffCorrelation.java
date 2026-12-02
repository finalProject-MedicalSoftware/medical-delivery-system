package id.nevo.monitoring;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/** Pure validation for SIMRS Dummy mock handoff; never proves physical receipt. */
public final class MissionHandoffCorrelation {
    private MissionHandoffCorrelation() { }

    public record Expected(UUID missionId, String requestCode, String patientMrn, String roomCode,
                           String bedId, int compartmentNo, boolean simulated,
                           String navigationStatus, Instant navigationUpdatedAt) { }
    public record Evidence(UUID eventId, String requestCode, String patientMrn, String roomCode,
                           String bedId, int compartmentNo, String method, Instant occurredAt) { }

    public static boolean matches(Expected expected, Evidence event) {
        return expected != null && event != null && event.eventId() != null &&
                expected.missionId() != null && expected.simulated() &&
                "SUCCEEDED".equals(expected.navigationStatus()) &&
                "QR_SCAN".equals(event.method()) &&
                Objects.equals(expected.requestCode(), event.requestCode()) &&
                Objects.equals(expected.patientMrn(), event.patientMrn()) &&
                Objects.equals(expected.roomCode(), event.roomCode()) &&
                Objects.equals(expected.bedId(), event.bedId()) &&
                expected.compartmentNo() == event.compartmentNo() &&
                expected.navigationUpdatedAt() != null && event.occurredAt() != null &&
                !event.occurredAt().isBefore(expected.navigationUpdatedAt());
    }
}

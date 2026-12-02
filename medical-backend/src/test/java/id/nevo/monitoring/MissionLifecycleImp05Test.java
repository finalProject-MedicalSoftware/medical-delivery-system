package id.nevo.monitoring;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class MissionLifecycleImp05Test {
    @Test
    void navigationSuccessAloneNeverCompletesHandoff() {
        assertEquals("PENDING", MissionLifecycleProjection.handoff("SUCCEEDED", false));
        assertEquals("IN_PROGRESS", MissionLifecycleProjection.manifest(List.of(
                Map.of("status", "SUCCEEDED", "handoffStatus", "PENDING"),
                Map.of("status", "QUEUED", "handoffStatus", "PENDING"))));
    }

    @Test
    void mixedStopsRemainPartialOrRequireReconciliation() {
        var mock = Map.<String, Object>of("status", "SUCCEEDED", "handoffStatus", "MOCK_CONFIRMED");
        var pending = Map.<String, Object>of("status", "QUEUED", "handoffStatus", "PENDING");
        var failed = Map.<String, Object>of("status", "FAILED", "handoffStatus", "RECONCILIATION_REQUIRED");
        assertEquals("PARTIAL_MOCK", MissionLifecycleProjection.manifest(List.of(mock, pending)));
        assertEquals("RECONCILIATION_REQUIRED", MissionLifecycleProjection.manifest(List.of(mock, failed)));
        assertEquals("COMPLETED_MOCK", MissionLifecycleProjection.manifest(List.of(mock, mock)));
        assertEquals("RECONCILIATION_REQUIRED", MissionLifecycleProjection.handoff("CANCELLED", false));
    }

    @Test
    void qrEvidenceMustMatchAllStopFieldsAndBeNewerThanArrival() {
        UUID mission = UUID.randomUUID();
        Instant arrival = Instant.parse("2026-11-23T00:00:00Z");
        var expected = new MissionHandoffCorrelation.Expected(mission, "REQ-1", "SYN-1", "ROOM-1",
                "BED-1", 2, true, "SUCCEEDED", arrival);
        var valid = new MissionHandoffCorrelation.Evidence(UUID.randomUUID(), "REQ-1", "SYN-1",
                "ROOM-1", "BED-1", 2, "QR_SCAN", arrival.plusSeconds(1));
        assertTrue(MissionHandoffCorrelation.matches(expected, valid));
        assertFalse(MissionHandoffCorrelation.matches(expected, new MissionHandoffCorrelation.Evidence(
                valid.eventId(), "REQ-1", "SYN-2", "ROOM-1", "BED-1", 2, "QR_SCAN", valid.occurredAt())));
        assertFalse(MissionHandoffCorrelation.matches(expected, new MissionHandoffCorrelation.Evidence(
                valid.eventId(), "REQ-1", "SYN-1", "ROOM-1", "BED-2", 2, "QR_SCAN", valid.occurredAt())));
        assertFalse(MissionHandoffCorrelation.matches(expected, new MissionHandoffCorrelation.Evidence(
                valid.eventId(), "REQ-1", "SYN-1", "ROOM-1", "BED-1", 2, "QR_SCAN", arrival.minusSeconds(1))));
        assertFalse(MissionHandoffCorrelation.matches(new MissionHandoffCorrelation.Expected(mission,
                "REQ-1", "SYN-1", "ROOM-1", "BED-1", 2, false, "SUCCEEDED", arrival), valid));
    }
}

package id.nevo.monitoring;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionStatus;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class MissionPlanningServiceTest {
    @Test
    void replayWithSameRequestIdReturnsOriginalManifestWithoutReactivation() throws Exception {
        Fixture fixture = fixture();
        UUID requestId = UUID.randomUUID();
        AtomicReference<String> fingerprint = new AtomicReference<>();
        AtomicReference<UUID> storedManifest = new AtomicReference<>();
        when(fixture.db.queryForList(contains("FROM t_manifest_request"), eq(requestId)))
                .thenAnswer(ignored -> storedManifest.get() == null ? List.of() : List.of(Map.of(
                        "manifest_id", storedManifest.get(), "payload_fingerprint", fingerprint.get())));
        when(fixture.db.update(contains("INSERT INTO t_manifest_request"), eq(requestId), anyString(), any(UUID.class), eq("NEVO-01")))
                .thenAnswer(call -> { fingerprint.set(call.getArgument(2)); storedManifest.set(call.getArgument(3)); return 1; });
        when(fixture.db.queryForObject(anyString(), eq(Integer.class), any(), any(), any())).thenReturn(1);
        when(fixture.simulator.enqueueManifestMission(any(), anyString(), anyString(), eq("REQ-A"), eq(0),
                eq("MRN-1"), eq("BED-1"), any(), eq("SIMRS_REQUEST"), any(), eq(1)))
                .thenReturn(Map.of("missionId", UUID.randomUUID(), "status", "QUEUED"));
        var input = new MissionPlanningService.ManifestRequest("NEVO-01",
                List.of(item("MRN-1", 0, "2026-11-06T00:00:00Z", "REQ-A")), requestId);

        var first = fixture.service.dispatch(input, "fixture-perawat");
        when(fixture.simulator.getRobotState()).thenReturn(Map.of("robotId", "NEVO-01", "status", "NAVIGATING"));
        var replay = fixture.service.dispatch(input, "fixture-perawat");

        assertEquals(first.get("manifestId"), replay.get("manifestId"));
        assertEquals("ALREADY_ACCEPTED", replay.get("activationStatus"));
        verify(fixture.simulator, times(1)).activateCommittedManifest();
    }

    @Test
    void reusedRequestIdWithDifferentPayloadIsConflict() throws Exception {
        Fixture fixture = fixture();
        UUID requestId = UUID.randomUUID();
        when(fixture.db.queryForList(contains("FROM t_manifest_request"), eq(requestId)))
                .thenReturn(List.of(Map.of("manifest_id", UUID.randomUUID(),
                        "payload_fingerprint", "different-payload-hash")));
        var input = new MissionPlanningService.ManifestRequest("NEVO-01",
                List.of(item("MRN-1", 0, "2026-11-06T00:00:00Z", "REQ-A")), requestId);
        ResponseStatusException error = assertThrows(ResponseStatusException.class,
                () -> fixture.service.dispatch(input, "fixture-perawat"));
        assertEquals(409, error.getStatusCode().value());
        verify(fixture.simulator, never()).activateCommittedManifest();
    }
    private final UUID waypointId = UUID.randomUUID();

    @Test
    void rejectsDuplicatePatientAndCompartment() {
        var a = item("MRN-1", 0, "2026-11-06T00:00:00Z", "REQ-A");
        var duplicatePatient = item("MRN-1", 1, "2026-11-06T00:00:00Z", null);
        var duplicateCompartment = item("MRN-2", 0, "2026-11-06T00:00:00Z", null);
        assertThrows(ResponseStatusException.class, () -> MissionPlanningService.validateShape(List.of(a, duplicatePatient), 6));
        assertThrows(ResponseStatusException.class, () -> MissionPlanningService.validateShape(List.of(a, duplicateCompartment), 6));
    }

    @Test
    void onePatientMayHaveMultipleDistinctRequestsInOneTray() {
        var first = new MissionPlanningService.ManifestItem("MRN-1", "ROOM-1", "BED-1",
                "2026-11-06T00:00:00Z", waypointId, 0, null, List.of("REQ-A", "REQ-B"));
        assertDoesNotThrow(() -> MissionPlanningService.validateShape(List.of(first), 6));
        var repeated = new MissionPlanningService.ManifestItem("MRN-2", "ROOM-1", "BED-2",
                "2026-11-06T00:00:00Z", waypointId, 1, null, List.of("REQ-B"));
        assertThrows(ResponseStatusException.class,
                () -> MissionPlanningService.validateShape(List.of(first, repeated), 6));
    }

    @Test
    void rejectsChangedPlacementAndMissingBedWaypoint() throws Exception {
        Fixture fixture = fixture();
        var wrongRoom = new MissionPlanningService.ManifestItem("MRN-1", "ROOM-OTHER", "BED-1",
                "2026-11-06T00:00:00Z", waypointId, 0, null);
        ResponseStatusException moved = assertThrows(ResponseStatusException.class,
                () -> fixture.service.dispatch(request(wrongRoom), "fixture-perawat"));
        assertEquals(409, moved.getStatusCode().value());

        var stale = request(item("MRN-1", 0, "2026-11-05T00:00:00Z", "REQ-A"));
        ResponseStatusException changed = assertThrows(ResponseStatusException.class, () -> fixture.service.dispatch(stale, "fixture-perawat"));
        assertEquals(409, changed.getStatusCode().value());

        when(fixture.db.queryForObject(anyString(), eq(Integer.class), any(), any(), any())).thenReturn(0);
        ResponseStatusException missing = assertThrows(ResponseStatusException.class,
                () -> fixture.service.dispatch(request(item("MRN-1", 0, "2026-11-06T00:00:00Z", "REQ-A")), "fixture-perawat"));
        assertEquals(409, missing.getStatusCode().value());
        verify(fixture.db).queryForObject(contains("w.bed_id=?"), eq(Integer.class), eq(waypointId), eq("ROOM-1"), eq("BED-1"));
    }

    @Test
    void acceptsApprovedSimrsRequestAndPreservesRequestCode() throws Exception {
        Fixture fixture = fixture();
        when(fixture.db.queryForObject(anyString(), eq(Integer.class), any(), any(), any())).thenReturn(1);
        when(fixture.simulator.enqueueManifestMission(any(), anyString(), anyString(), eq("REQ-A"), eq(0), eq("MRN-1"), eq("BED-1"), any(), eq("SIMRS_REQUEST"), any(), eq(1)))
                .thenReturn(Map.of("missionId", UUID.randomUUID(), "status", "QUEUED"));

        Map<String, Object> result = fixture.service.dispatch(
                request(item("MRN-1", 0, "2026-11-06T00:00:00Z", "REQ-A")), "fixture-perawat");
        assertEquals("ACCEPTED", result.get("status"));
        verify(fixture.simulator).enqueueManifestMission(any(), eq("ROOM-1"), eq("fixture-perawat"), eq("REQ-A"), eq(0),
                eq("MRN-1"), eq("BED-1"), any(), eq("SIMRS_REQUEST"), any(), eq(1));
        verify(fixture.simulator).activateCommittedManifest();
    }

    @Test
    void activeClinicalRequestCannotBeSilentlyOmittedFromManualManifest() throws Exception {
        Fixture fixture = fixture();
        when(fixture.simrs.getPatient("MRN-1")).thenReturn(new ObjectMapper().readTree("""
                {"patient":{"mrn":"MRN-1","active":true,"isInfectious":true,"roomCode":"ROOM-1","bedId":"BED-1","placementUpdatedAt":"2026-11-06T00:00:00Z"},
                 "activeDeliveries":[{"requestCode":"REQ-A","roomCode":"ROOM-1"}]}
                """));
        ResponseStatusException error = assertThrows(ResponseStatusException.class,
                () -> fixture.service.dispatch(request(item("MRN-1", 0, "2026-11-06T00:00:00Z", null)), "fixture-perawat"));
        assertEquals(409, error.getStatusCode().value());
        verify(fixture.simulator, never()).enqueueManifestMission(any(), anyString(), anyString(), any(), any(),
                any(), any(), any(), anyString(), any(), any());
    }

    @Test
    void failureOnLaterManifestItemDoesNotActivateQueue() throws Exception {
        Fixture fixture = fixture();
        when(fixture.db.queryForObject(anyString(), eq(Integer.class), any(), any(), any())).thenReturn(1);
        when(fixture.simrs.getPatient("MRN-2")).thenReturn(new ObjectMapper().readTree("""
                {"patient":{"mrn":"MRN-2","active":true,"robotEligible":true,"isInfectious":true,"roomCode":"ROOM-1","bedId":"BED-1","placementUpdatedAt":"2026-11-06T00:00:00Z"},"activeDeliveries":[{"requestCode":"REQ-B","roomCode":"ROOM-1","verificationStatus":"APPROVED","prescriptionItemId":"RX-B"}]}
                """));
        when(fixture.simulator.enqueueManifestMission(any(), anyString(), anyString(), eq("REQ-B"), eq(1),
                eq("MRN-2"), anyString(), any(), anyString(), any(), eq(2)))
                .thenThrow(new IllegalStateException("fixture insert failure"));
        var request = new MissionPlanningService.ManifestRequest("NEVO-01", List.of(
                item("MRN-1", 0, "2026-11-06T00:00:00Z", "REQ-A"),
                item("MRN-2", 1, "2026-11-06T00:00:00Z", "REQ-B")));
        assertThrows(IllegalStateException.class, () -> fixture.service.dispatch(request, "fixture-perawat"));
        verify(fixture.transactions).rollback(any());
        verify(fixture.simulator, never()).activateCommittedManifest();
    }

    @Test
    void postCommitActivationFailureIsReportedAsRetryPending() throws Exception {
        Fixture fixture = fixture();
        when(fixture.db.queryForObject(anyString(), eq(Integer.class), any(), any(), any())).thenReturn(1);
        when(fixture.simulator.enqueueManifestMission(any(), anyString(), anyString(), eq("REQ-A"), eq(0),
                eq("MRN-1"), eq("BED-1"), any(), eq("SIMRS_REQUEST"), any(), eq(1)))
                .thenReturn(Map.of("missionId", UUID.randomUUID(), "status", "QUEUED"));
        doThrow(new IllegalStateException("fixture activation failure"))
                .when(fixture.simulator).activateCommittedManifest();
        Map<String, Object> result = fixture.service.dispatch(
                request(item("MRN-1", 0, "2026-11-06T00:00:00Z", "REQ-A")), "fixture-perawat");
        assertEquals("ACCEPTED", result.get("status"));
        assertEquals("RETRY_PENDING", result.get("activationStatus"));
        verify(fixture.transactions).commit(any());
        verify(fixture.transactions, never()).rollback(any());
    }

    @Test
    void multiBedSameRoomKeepsSeparateOrderedStops() throws Exception {
        Fixture fixture = fixture();
        UUID secondWaypoint = UUID.randomUUID();
        when(fixture.db.queryForObject(anyString(), eq(Integer.class), any(), any(), any())).thenReturn(1);
        when(fixture.simrs.getPatient("MRN-2")).thenReturn(new ObjectMapper().readTree("""
                {"patient":{"mrn":"MRN-2","active":true,"robotEligible":true,"isInfectious":true,"roomCode":"ROOM-1","bedId":"BED-2","placementUpdatedAt":"2026-11-06T00:00:00Z"},"activeDeliveries":[{"requestCode":"REQ-B","roomCode":"ROOM-1","verificationStatus":"APPROVED","prescriptionItemId":"RX-B"}]}
                """));
        when(fixture.simulator.enqueueManifestMission(any(), anyString(), anyString(), anyString(), anyInt(), anyString(), anyString(), any(), anyString(), any(), anyInt()))
                .thenAnswer(invocation -> Map.of("missionId", UUID.randomUUID(), "status", "QUEUED",
                        "bedId", invocation.getArgument(6), "manifestSequence", invocation.getArgument(10)));

        var request = new MissionPlanningService.ManifestRequest("NEVO-01", List.of(
                item("MRN-1", 0, "2026-11-06T00:00:00Z", "REQ-A"),
                new MissionPlanningService.ManifestItem("MRN-2", "ROOM-1", "BED-2",
                        "2026-11-06T00:00:00Z", secondWaypoint, 1, "REQ-B")));
        var result = fixture.service.dispatch(request, "fixture-perawat");
        @SuppressWarnings("unchecked") var stops = (List<Map<String, Object>>) result.get("missions");
        assertEquals(List.of("BED-1", "BED-2"), stops.stream().map(stop -> stop.get("bedId")).toList());
        assertEquals(List.of(1, 2), stops.stream().map(stop -> stop.get("manifestSequence")).toList());
        verify(fixture.db).queryForObject(contains("m.active=true"), eq(Integer.class), eq(secondWaypoint), eq("ROOM-1"), eq("BED-2"));
        verify(fixture.simulator).activateCommittedManifest();
    }

    @Test
    void rejectsPatientWithoutDeliverySentToRobot() throws Exception {
        Fixture fixture = fixture();
        when(fixture.simrs.getPatient("MRN-1")).thenReturn(new ObjectMapper().readTree("""
                {"patient":{"mrn":"MRN-1","active":true,"robotEligible":false,"roomCode":"ROOM-1","bedId":"BED-1","placementUpdatedAt":"2026-11-06T00:00:00Z"},"activeDeliveries":[]}
                """));
        ResponseStatusException ex = assertThrows(ResponseStatusException.class,
                () -> fixture.service.dispatch(request(item("MRN-1", 0, "2026-11-06T00:00:00Z", "REQ-A")), "fixture-perawat"));
        assertEquals(409, ex.getStatusCode().value());
    }

    @Test
    void missionWithoutApprovedSimrsItemIsRejected() throws Exception {
        Fixture fixture = fixture();
        when(fixture.db.queryForObject(anyString(), eq(Integer.class), any(), any(), any())).thenReturn(1);
        ResponseStatusException error = assertThrows(ResponseStatusException.class, () -> fixture.service.dispatch(
                request(item("MRN-1", 0, "2026-11-06T00:00:00Z", null)), "operator"));
        assertEquals(409, error.getStatusCode().value());
        verify(fixture.simulator, never()).activateCommittedManifest();
    }

    private Fixture fixture() throws Exception {
        JdbcTemplate db = mock(JdbcTemplate.class);
        SimrsClientService simrs = mock(SimrsClientService.class);
        SimulatedRobotService simulator = mock(SimulatedRobotService.class);
        @SuppressWarnings("unchecked") ObjectProvider<SimulatedRobotService> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(simulator);
        when(simulator.getRobotState()).thenReturn(Map.of("robotId", "NEVO-01", "status", "IDLE"));
        when(simulator.getCompartmentCount()).thenReturn(6);
        when(simrs.getPatient("MRN-1")).thenReturn(new ObjectMapper().readTree("""
                {"patient":{"mrn":"MRN-1","active":true,"robotEligible":true,"isInfectious":true,"roomCode":"ROOM-1","bedId":"BED-1","placementUpdatedAt":"2026-11-06T00:00:00Z"},"activeDeliveries":[{"requestCode":"REQ-A","roomCode":"ROOM-1","verificationStatus":"APPROVED","prescriptionItemId":"RX-A"}]}
                """));
        PlatformTransactionManager tx = mock(PlatformTransactionManager.class);
        when(tx.getTransaction(any())).thenReturn(mock(TransactionStatus.class));
        return new Fixture(db, simrs, simulator, tx, new MissionPlanningService(db, simrs, provider, tx));
    }

    private MissionPlanningService.ManifestRequest request(MissionPlanningService.ManifestItem item) {
        return new MissionPlanningService.ManifestRequest("NEVO-01", List.of(item));
    }

    private MissionPlanningService.ManifestItem item(String mrn, int compartment, String updatedAt, String requestCode) {
        return new MissionPlanningService.ManifestItem(mrn, "ROOM-1", "BED-1", updatedAt, waypointId, compartment, requestCode);
    }

    private record Fixture(JdbcTemplate db, SimrsClientService simrs, SimulatedRobotService simulator,
                          PlatformTransactionManager transactions, MissionPlanningService service) { }
}

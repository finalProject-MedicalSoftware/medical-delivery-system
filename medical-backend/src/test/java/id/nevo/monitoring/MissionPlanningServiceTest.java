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
        when(fixture.simulator.enqueueManifestMission(any(), anyString(), anyString(), eq("REQ-1"), eq(0),
                eq("MRN-1"), eq("BED-1"), any(), eq("SIMRS_REQUEST"), any(), eq(1)))
                .thenReturn(Map.of("missionId", UUID.randomUUID(), "status", "QUEUED"));
        var input = new MissionPlanningService.ManifestRequest("NEVO-01",
                List.of(item("MRN-1", 0, "2026-11-06T00:00:00Z", "REQ-1")), requestId);

        var first = fixture.service.dispatch(input, "operator");
        when(fixture.simulator.getRobotState()).thenReturn(Map.of("robotId", "NEVO-01", "status", "NAVIGATING"));
        var replay = fixture.service.dispatch(input, "operator");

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
                List.of(item("MRN-1", 0, "2026-11-06T00:00:00Z", "REQ-1")), requestId);
        ResponseStatusException error = assertThrows(ResponseStatusException.class,
                () -> fixture.service.dispatch(input, "operator"));
        assertEquals(409, error.getStatusCode().value());
        verify(fixture.simulator, never()).activateCommittedManifest();
    }
    private final UUID waypointId = UUID.randomUUID();

    @Test
    void rejectsDuplicatePatientAndCompartment() {
        var a = item("MRN-1", 0, "2026-11-06T00:00:00Z", null);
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
                "2026-11-06T00:00:00Z", waypointId, 0, "REQ-1");
        ResponseStatusException moved = assertThrows(ResponseStatusException.class,
                () -> fixture.service.dispatch(request(wrongRoom), "operator"));
        assertEquals(409, moved.getStatusCode().value());

        var stale = request(item("MRN-1", 0, "2026-11-05T00:00:00Z", "REQ-1"));
        ResponseStatusException changed = assertThrows(ResponseStatusException.class, () -> fixture.service.dispatch(stale, "operator"));
        assertEquals(409, changed.getStatusCode().value());

        when(fixture.db.queryForObject(anyString(), eq(Integer.class), any(), any(), any())).thenReturn(0);
        ResponseStatusException missing = assertThrows(ResponseStatusException.class,
                () -> fixture.service.dispatch(request(item("MRN-1", 0, "2026-11-06T00:00:00Z", "REQ-1")), "operator"));
        assertEquals(409, missing.getStatusCode().value());
        verify(fixture.db).queryForObject(contains("w.bed_id=?"), eq(Integer.class), eq(waypointId), eq("ROOM-1"), eq("BED-1"));
    }

    /** Misi wajib membawa item obat SIMRS yang disetujui apoteker; tanpa request tidak ada misi manual. */
    @Test
    void missionWithoutApprovedSimrsItemIsRejected() throws Exception {
        Fixture fixture = fixture();
        when(fixture.db.queryForObject(anyString(), eq(Integer.class), any(), any(), any())).thenReturn(1);
        ResponseStatusException error = assertThrows(ResponseStatusException.class, () -> fixture.service.dispatch(
                request(item("MRN-1", 0, "2026-11-06T00:00:00Z", null)), "operator"));
        assertEquals(409, error.getStatusCode().value());
        verify(fixture.simulator, never()).activateCommittedManifest();
    }

    @Test
    void approvedSimrsRequestIsQueuedWithItsRequestCode() throws Exception {
        Fixture fixture = fixture();
        when(fixture.db.queryForObject(anyString(), eq(Integer.class), any(), any(), any())).thenReturn(1);
        when(fixture.simulator.enqueueManifestMission(any(), anyString(), anyString(), eq("REQ-1"), eq(0), eq("MRN-1"), eq("BED-1"), any(), eq("SIMRS_REQUEST"), any(), eq(1)))
                .thenReturn(Map.of("missionId", UUID.randomUUID(), "status", "QUEUED"));

        Map<String, Object> result = fixture.service.dispatch(
                request(item("MRN-1", 0, "2026-11-06T00:00:00Z", "REQ-1")), "operator");
        assertEquals("ACCEPTED", result.get("status"));
        verify(fixture.simulator).enqueueManifestMission(any(), eq("ROOM-1"), eq("operator"), eq("REQ-1"), eq(0),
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
                () -> fixture.service.dispatch(request(item("MRN-1", 0, "2026-11-06T00:00:00Z", null)), "operator"));
        assertEquals(409, error.getStatusCode().value());
        verify(fixture.simulator, never()).enqueueManifestMission(any(), anyString(), anyString(), any(), any(),
                any(), any(), any(), anyString(), any(), any());
    }

    @Test
    void failureOnLaterManifestItemDoesNotActivateQueue() throws Exception {
        Fixture fixture = fixture();
        when(fixture.db.queryForObject(anyString(), eq(Integer.class), any(), any(), any())).thenReturn(1);
        when(fixture.simrs.getPatient("MRN-2")).thenReturn(new ObjectMapper().readTree("""
                {"patient":{"mrn":"MRN-2","active":true,"robotEligible":true,"isInfectious":true,"roomCode":"ROOM-1","bedId":"BED-1","placementUpdatedAt":"2026-11-06T00:00:00Z"},"activeDeliveries":[{"requestCode":"REQ-2","roomCode":"ROOM-1","verificationStatus":"APPROVED","prescriptionItemId":"item-2"}]}
                """));
        when(fixture.simulator.enqueueManifestMission(any(), anyString(), anyString(), eq("REQ-2"), eq(1),
                eq("MRN-2"), anyString(), any(), anyString(), any(), eq(2)))
                .thenThrow(new IllegalStateException("fixture insert failure"));
        var request = new MissionPlanningService.ManifestRequest("NEVO-01", List.of(
                item("MRN-1", 0, "2026-11-06T00:00:00Z", "REQ-1"),
                item("MRN-2", 1, "2026-11-06T00:00:00Z", "REQ-2")));
        assertThrows(IllegalStateException.class, () -> fixture.service.dispatch(request, "operator"));
        verify(fixture.transactions).rollback(any());
        verify(fixture.simulator, never()).activateCommittedManifest();
    }

    @Test
    void postCommitActivationFailureIsReportedAsRetryPending() throws Exception {
        Fixture fixture = fixture();
        when(fixture.db.queryForObject(anyString(), eq(Integer.class), any(), any(), any())).thenReturn(1);
        when(fixture.simulator.enqueueManifestMission(any(), anyString(), anyString(), eq("REQ-1"), eq(0),
                eq("MRN-1"), eq("BED-1"), any(), eq("SIMRS_REQUEST"), any(), eq(1)))
                .thenReturn(Map.of("missionId", UUID.randomUUID(), "status", "QUEUED"));
        doThrow(new IllegalStateException("fixture activation failure"))
                .when(fixture.simulator).activateCommittedManifest();
        Map<String, Object> result = fixture.service.dispatch(
                request(item("MRN-1", 0, "2026-11-06T00:00:00Z", "REQ-1")), "operator");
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
                {"patient":{"mrn":"MRN-2","active":true,"robotEligible":true,"isInfectious":true,"roomCode":"ROOM-1","bedId":"BED-2","placementUpdatedAt":"2026-11-06T00:00:00Z"},"activeDeliveries":[{"requestCode":"REQ-2","roomCode":"ROOM-1","verificationStatus":"APPROVED","prescriptionItemId":"item-2"}]}
                """));
        when(fixture.simulator.enqueueManifestMission(any(), anyString(), anyString(), anyString(), anyInt(), anyString(), anyString(), any(), anyString(), any(), anyInt()))
                .thenAnswer(invocation -> Map.of("missionId", UUID.randomUUID(), "status", "QUEUED",
                        "bedId", invocation.getArgument(6), "manifestSequence", invocation.getArgument(10)));

        var request = new MissionPlanningService.ManifestRequest("NEVO-01", List.of(
                item("MRN-1", 0, "2026-11-06T00:00:00Z", "REQ-1"),
                new MissionPlanningService.ManifestItem("MRN-2", "ROOM-1", "BED-2",
                        "2026-11-06T00:00:00Z", secondWaypoint, 1, "REQ-2")));
        var result = fixture.service.dispatch(request, "operator");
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
                () -> fixture.service.dispatch(request(item("MRN-1", 0, "2026-11-06T00:00:00Z", null)), "operator"));
        assertEquals(409, ex.getStatusCode().value());
    }

    /** Mode real dengan t_manifest_request tiruan: klik ganda, kirim ulang yang disengaja, dan gateway gagal. */
    @Test
    void realModeReplaysSameRequestIdButAllowsDeliberateResendAndRetryAfterGatewayFailure() throws Exception {
        JdbcTemplate db = mock(JdbcTemplate.class);
        SimrsClientService simrs = mock(SimrsClientService.class);
        InternalPublisher publisher = mock(InternalPublisher.class);
        when(simrs.getPatient("MRN-1")).thenReturn(new ObjectMapper().readTree("""
                {"patient":{"mrn":"MRN-1","active":true,"robotEligible":true,"roomCode":"ROOM-1","bedId":"BED-1","placementUpdatedAt":"2026-11-06T00:00:00Z"},
                 "activeDeliveries":[{"requestCode":"DELIV-1","roomCode":"ROOM-1","status":"ARRIVED_AT_ROOM","verificationStatus":"APPROVED","prescriptionItemId":"item-1"}]}
                """));
        Map<UUID, Map<String, Object>> claims = new java.util.HashMap<>();
        when(db.queryForList(contains("FROM t_manifest_request"), any(UUID.class))).thenAnswer(call ->
                claims.containsKey(call.<UUID>getArgument(1)) ? List.of(claims.get(call.<UUID>getArgument(1))) : List.of());
        when(db.update(contains("INSERT INTO t_manifest_request"), any(UUID.class), anyString(), any(UUID.class), eq("TFRB5"))).thenAnswer(call ->
                claims.putIfAbsent(call.getArgument(1), Map.of("payload_fingerprint", call.getArgument(2), "manifest_id", call.getArgument(3))) == null ? 1 : 0);
        when(db.update(contains("DELETE FROM t_manifest_request"), any(UUID.class), any(UUID.class))).thenAnswer(call ->
                claims.remove(call.<UUID>getArgument(1)) == null ? 0 : 1);
        when(db.queryForList(contains("registration_status"), eq(String.class), eq("TFRB5"))).thenReturn(List.of("VERIFIED"));
        when(db.queryForObject(contains("FROM m_waypoint w"), eq(Integer.class), any(), any(), any())).thenReturn(1);
        when(db.queryForList(contains("FROM m_waypoint WHERE"), eq(waypointId))).thenReturn(List.of(Map.of("name", "Bed", "x", 1.0, "y", 1.0, "yaw", 0.0)));
        @SuppressWarnings("unchecked") ObjectProvider<SimulatedRobotService> noSimulator = mock(ObjectProvider.class);
        @SuppressWarnings("unchecked") ObjectProvider<RealMissionService> real = mock(ObjectProvider.class);
        when(real.getIfAvailable()).thenReturn(new RealMissionService(db, publisher, simrs, 12, 60, ""));
        PlatformTransactionManager tx = mock(PlatformTransactionManager.class);
        when(tx.getTransaction(any())).thenReturn(mock(TransactionStatus.class));
        var service = new MissionPlanningService(db, simrs, noSimulator, tx, real);
        var items = List.of(item("MRN-1", 0, "2026-11-06T00:00:00Z", "DELIV-1"));
        var first = new MissionPlanningService.ManifestRequest("TFRB5", items, UUID.randomUUID());

        var sent = service.dispatch(first, "perawat");
        var doubleClick = service.dispatch(first, "perawat");
        assertEquals(sent.get("manifestId"), doubleClick.get("manifestId"));
        assertEquals("ALREADY_ACCEPTED", doubleClick.get("activationStatus"));
        verify(publisher, times(1)).publishCommandChecked(any());

        var resend = service.dispatch(new MissionPlanningService.ManifestRequest("TFRB5", items, UUID.randomUUID()), "perawat");
        assertNotEquals(sent.get("manifestId"), resend.get("manifestId"));
        verify(publisher, times(2)).publishCommandChecked(any());

        var retried = new MissionPlanningService.ManifestRequest("TFRB5", items, UUID.randomUUID());
        doThrow(new ResponseStatusException(org.springframework.http.HttpStatus.CONFLICT, "Robot luring")).doNothing()
                .when(publisher).publishCommandChecked(any());
        assertThrows(ResponseStatusException.class, () -> service.dispatch(retried, "perawat"));
        assertEquals("ACCEPTED", service.dispatch(retried, "perawat").get("status"));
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
                {"patient":{"mrn":"MRN-1","active":true,"robotEligible":true,"isInfectious":true,"roomCode":"ROOM-1","bedId":"BED-1","placementUpdatedAt":"2026-11-06T00:00:00Z"},"activeDeliveries":[{"requestCode":"REQ-1","roomCode":"ROOM-1","verificationStatus":"APPROVED","prescriptionItemId":"item-1"}]}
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

package id.nevo.monitoring;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class CapstoneDisposablePostgresTest {
    private static JdbcTemplate db;
    private static DataSourceTransactionManager manager;
    private static UUID waypoint;
    private static final String ROBOT = "CAPSTONE-ISOLATED";
    private final SimrsClientService simrs = mock(SimrsClientService.class);

    @BeforeAll
    static void migrateDisposableDatabase() {
        String url = System.getenv("CAPSTONE_TEST_DB_URL");
        assumeTrue(url != null && url.matches("jdbc:postgresql://127[.]0[.]0[.]1:[0-9]+/capstone"),
                "Requires an explicitly provisioned disposable Capstone database");
        String schema = "capstone_" + UUID.randomUUID().toString().replace("-", "");
        var datasource = new DriverManagerDataSource(url + "?currentSchema=" + schema,
                "capstone", System.getenv("CAPSTONE_TEST_DB_PASSWORD"));
        manager = new DataSourceTransactionManager(datasource);
        Flyway flyway = Flyway.configure().dataSource(datasource).schemas(schema).load();
        assertEquals(28, Flyway.configure().dataSource(datasource).schemas(schema).target("28").load().migrate().migrationsExecuted);
        assertEquals(1, flyway.migrate().migrationsExecuted);
        assertEquals("29", flyway.info().current().getVersion().getVersion());
        assertTrue(flyway.validateWithResult().validationSuccessful);
        db = new JdbcTemplate(datasource);
        assertEquals(schema, db.queryForObject("SELECT current_schema()", String.class));
        waypoint = UUID.randomUUID();
        UUID map = UUID.randomUUID();
        db.update("INSERT INTO m_robot(robot_id,name) VALUES (?,?)", ROBOT, ROBOT);
        db.update("INSERT INTO m_mapping_import(id,kind,file_name,checksum,summary,created_by) " +
                "VALUES (?,'ROS','fixture.yaml','fixture','{}','fixture')", map);
        db.update("INSERT INTO m_waypoint(id,map_id,name,x,y,yaw,created_by) VALUES (?,?,'fixture',0,0,0,'fixture')",
                waypoint, map);
    }

    @Test
    void orphanAndCancellationStayUnknownAcrossRestartAndIgnoreLegacyAck() {
        UUID orphan = fixtureMission(false, null);
        UUID cancel = fixtureMission(false, null);
        db.update("UPDATE t_mission SET updated_at=now()-interval '2 hours' WHERE id=?", orphan);
        var publisher = mock(InternalPublisher.class);
        var tx = new TransactionTemplate(manager);
        var service = new RealMissionService(db, publisher, outbox("real"), manager, 6, 60, "");
        tx.executeWithoutResult(status -> service.reconcileStaleMissions());
        assertEquals("UNKNOWN", state(orphan));
        assertEquals("EXECUTING", state(cancel));
        assertEquals(ROBOT, tx.execute(status -> service.cancelMission(cancel, "fixture-perawat")));
        var restarted = new RealMissionService(db, publisher, outbox("real"), manager, 6, 60, "");
        tx.executeWithoutResult(status -> {
            restarted.reconcileStaleMissions();
            restarted.onRobotEvent("ACK", Map.of("robot_id", ROBOT, "command_id", "OP", "status", "ENQUEUED"));
            restarted.onRobotEvent("GOAL_COMPLETE", Map.of("robot_id", ROBOT, "sequence", 1));
        });
        assertEquals("UNKNOWN", state(cancel));
        assertEquals(1, db.queryForObject("SELECT count(*) FROM h_mission_event WHERE mission_id=? AND status='UNKNOWN'",
                Integer.class, orphan));
        assertEquals(0, db.queryForObject("SELECT count(*) FROM t_simrs_outbound_sync WHERE mission_id IN (?,?)",
                Integer.class, orphan, cancel));
        verifyNoInteractions(publisher, simrs);
    }

    @Test
    void realManifestReplayReturnsExistingStopsWithoutRepublishingRoute() {
        UUID requestId = UUID.randomUUID();
        UUID manifestId = UUID.randomUUID();
        UUID mission = fixtureMission(false, null);
        db.update("UPDATE t_mission SET manifest_id=?,manifest_sequence=1 WHERE id=?", manifestId, mission);
        db.update("INSERT INTO t_manifest_request(request_id,payload_fingerprint,manifest_id,robot_id) VALUES (?,?,?,?)",
                requestId, "a".repeat(64), manifestId, ROBOT);
        var publisher = mock(InternalPublisher.class);
        var real = new RealMissionService(db, publisher, outbox("real"), manager, 6, 60, "");
        var result = real.dispatchManifest(ROBOT, List.of(), "fixture-perawat", UUID.randomUUID(), requestId, "a".repeat(64));
        assertEquals(manifestId, result.get("manifestId"));
        assertEquals("ALREADY_ACCEPTED", result.get("activationStatus"));
        assertThrows(org.springframework.web.server.ResponseStatusException.class,
                () -> real.dispatchManifest(ROBOT, List.of(), "fixture-perawat", UUID.randomUUID(), requestId, "b".repeat(64)));
        verifyNoInteractions(publisher);
    }

    @Test
    void duplicateStopAttemptDoesNotPromoteMissionOrDuplicateReconciliationEvent() {
        UUID mission = fixtureMission(false, null);
        var service = new RealMissionService(db, mock(InternalPublisher.class), outbox("real"), manager, 6, 60, "");
        var frame = Map.<String, Object>of("robotId", ROBOT, "commandId", UUID.randomUUID().toString(),
                "requestedAt", java.time.Instant.now().toString());
        new TransactionTemplate(manager).executeWithoutResult(status -> {
            service.onEmergencyStopRequest(frame);
            service.onEmergencyStopRequest(frame);
        });
        assertEquals("UNKNOWN", state(mission));
        assertEquals(1, db.queryForObject("SELECT count(*) FROM h_mission_event WHERE mission_id=? AND status='UNKNOWN'",
                Integer.class, mission));
    }

    @Test
    void realOutboxSurvivesRestartAndReconciles422OnlyWithAuthoritativeRead() {
        UUID real = fixtureMission(false, "CAP-REQ-A");
        UUID sim = fixtureMission(true, "CAP-SIM-REQ");
        db.update("UPDATE t_mission SET patient_mrn='CAP-MRN' WHERE id=?", real);
        for (String code : List.of("CAP-REQ-A", "CAP-REQ-B")) {
            db.update("INSERT INTO t_mission_delivery_request(mission_id,request_code,patient_mrn) VALUES (?,?,'CAP-MRN')",
                    real, code);
        }
        var tx = new TransactionTemplate(manager);
        var writer = outbox("real");
        tx.executeWithoutResult(status -> {
            writer.enqueueMission(real, "PENDING_INTEGRATION", null, null);
            writer.enqueueMission(real, "IN_TRANSIT", null, null);
            writer.enqueueMission(real, "ARRIVED_AT_ROOM", null, 3);
            writer.enqueueMission(real, "ARRIVED_AT_ROOM", null, 3);
            writer.enqueueMission(real, "NOT_COLLECTED", null, null);
            writer.enqueueMission(sim, "MOCK_IN_TRANSIT", null, null);
        });
        assertEquals(8, db.queryForObject("SELECT count(*) FROM t_simrs_outbound_sync WHERE mission_id=? AND source='REAL'",
                Integer.class, real));
        outbox("real").drain();
        verifyNoInteractionsPost();
        when(simrs.isWriteLive()).thenReturn(true);
        when(simrs.postDeliveryStatusOnce(anyString(), anyString(), nullable(String.class), nullable(Integer.class), anyString()))
                .thenAnswer(call -> {
                    String request = call.getArgument(0);
                    String transition = call.getArgument(1);
                    if (request.equals("CAP-REQ-B")) throw new SimrsClientService.SimrsWriteRejectedException(401);
                    if (transition.equals("PENDING_INTEGRATION")) throw new SimrsClientService.SimrsWriteRejectedException(422);
                    if (transition.equals("NOT_COLLECTED")) throw new SimrsClientService.SimrsWriteRejectedException(429);
                    return Map.of("success", true, "httpStatus", 200);
                });
        var before = new ObjectMapper().createObjectNode().put("status", "DELIVERY_REQUESTED");
        var arrived = new ObjectMapper().createObjectNode().put("status", "ARRIVED_AT_ROOM").put("compartmentNo", 3);
        when(simrs.readDeliveryStatus("CAP-REQ-A")).thenReturn(before, arrived);
        outbox("real").drain();
        assertOutbox(real, "CAP-REQ-A", "PENDING_INTEGRATION", "SUCCEEDED", 422);
        assertOutbox(real, "CAP-REQ-A", "ARRIVED_AT_ROOM", "SUCCEEDED", 200);
        verify(simrs, never()).postDeliveryStatusOnce(eq("CAP-REQ-A"), eq("IN_TRANSIT"), any(), any(), anyString());
        verify(simrs, never()).postDeliveryStatusOnce(eq("CAP-REQ-A"), eq("ARRIVED_AT_ROOM"), any(), any(), anyString());
        assertOutbox(real, "CAP-REQ-A", "NOT_COLLECTED", "RETRY_PENDING", 429);
        assertOutbox(real, "CAP-REQ-B", "PENDING_INTEGRATION", "NEEDS_RECONCILIATION", 401);
        assertOutbox(real, "CAP-REQ-B", "IN_TRANSIT", "PENDING", null);
        assertOutbox(sim, "CAP-SIM-REQ", "MOCK_IN_TRANSIT", "PENDING", null);
        outbox("sim").drain();
        assertOutbox(sim, "CAP-SIM-REQ", "MOCK_IN_TRANSIT", "SUCCEEDED", 200);
    }

    @Test
    void simulatorDispatchArrivesWithDurableMockEvidenceAndNoClinicalHandoff() throws Exception {
        var mapper = new ObjectMapper();
        when(simrs.getPatient("CAP-SIM-MRN")).thenReturn(mapper.readTree("""
                {"patient":{"mrn":"CAP-SIM-MRN","active":true,"isInfectious":true,"robotEligible":true,
                            "roomCode":"SIM-ROOM","bedId":"SIM-BED","placementUpdatedAt":"2026-12-22T00:00:00Z"},
                 "activeDeliveries":[{"requestCode":"CAP-SIM-ARRIVE","roomCode":"SIM-ROOM",
                                      "verificationStatus":"APPROVED","prescriptionItemId":"CAP-SIM-ITEM"}]}
                """));
        var simulator = new SimulatedRobotService(db, mock(RobotWebSocketHandler.class), simrs, mapper, outbox("sim"), manager);
        @SuppressWarnings("unchecked") org.springframework.beans.factory.ObjectProvider<SimulatedRobotService> provider =
                mock(org.springframework.beans.factory.ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(simulator);
        var planning = new MissionPlanningService(db, simrs, provider, manager);
        UUID requestId = UUID.randomUUID();
        var request = new MissionPlanningService.ManifestRequest((String) simulator.getRobotState().get("robotId"),
                List.of(new MissionPlanningService.ManifestItem("CAP-SIM-MRN", "SIM-ROOM", "SIM-BED",
                        "2026-12-22T00:00:00Z", waypoint, 0, "CAP-SIM-ARRIVE")), requestId);
        new TransactionTemplate(manager).executeWithoutResult(tx -> {
            db.update("UPDATE m_mapping_import SET active=true WHERE id=(SELECT map_id FROM m_waypoint WHERE id=?)", waypoint);
            db.update("UPDATE m_waypoint SET room_code='SIM-ROOM',bed_id='SIM-BED',x=-5,y=-5 WHERE id=?", waypoint);
            var dispatch = planning.dispatch(request, "fixture-perawat");
            assertEquals("ACCEPTED", dispatch.get("status"));
            var missions = (List<?>) dispatch.get("missions");
            UUID id = (UUID) ((Map<?, ?>) missions.get(0)).get("missionId");
            assertEquals("EXECUTING", state(id));
            simulator.simulationTick();
            assertEquals("SUCCEEDED", state(id));
            assertEquals(List.of("PENDING_INTEGRATION", "MOCK_IN_TRANSIT", "MOCK_ARRIVED_AT_ROOM"),
                    db.queryForList("SELECT to_status FROM t_simrs_outbound_sync WHERE mission_id=? ORDER BY sequence_no",
                            String.class, id));
            assertEquals(0, db.queryForObject("SELECT count(*) FROM h_mission_mock_handoff_evidence WHERE mission_id=?",
                    Integer.class, id));
            assertEquals(dispatch.get("manifestId"), planning.dispatch(request, "fixture-perawat").get("manifestId"));
            tx.setRollbackOnly();
        });
        simulator.shutdownSimrsWriter();
    }

    @Test
    void waypointAdmissionRejectsNoActiveMapDisabledWaypointAndWrongBed() {
        var simulator = mock(SimulatedRobotService.class);
        when(simulator.getRobotState()).thenReturn(Map.of("robotId", ROBOT, "status", "IDLE"));
        when(simulator.getCompartmentCount()).thenReturn(6);
        @SuppressWarnings("unchecked") org.springframework.beans.factory.ObjectProvider<SimulatedRobotService> provider =
                mock(org.springframework.beans.factory.ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(simulator);
        when(simrs.getPatient("CAP-MRN")).thenReturn(new ObjectMapper().createObjectNode()
                .setAll(Map.of("patient", new ObjectMapper().createObjectNode()
                                .put("robotEligible", true).put("active", true).put("roomCode", "CAP-ROOM")
                                .put("bedId", "CAP-BED").put("placementUpdatedAt", "2026-12-22T00:00:00Z"),
                        "activeDeliveries", new ObjectMapper().createArrayNode().add(new ObjectMapper().createObjectNode()
                                .put("roomCode", "CAP-ROOM").put("requestCode", "CAP-APPROVED")
                                .put("verificationStatus", "APPROVED").put("prescriptionItemId", "CAP-ITEM")))));
        var service = new MissionPlanningService(db, simrs, provider, manager);
        var item = new MissionPlanningService.ManifestItem("CAP-MRN", "CAP-ROOM", "CAP-BED",
                "2026-12-22T00:00:00Z", waypoint, 0, "CAP-APPROVED");
        var request = new MissionPlanningService.ManifestRequest(ROBOT, List.of(item), null);
        var tx = new TransactionTemplate(manager);
        tx.executeWithoutResult(status -> {
            db.update("UPDATE m_waypoint SET room_code='CAP-ROOM',bed_id='CAP-BED' WHERE id=?", waypoint);
            assertWaypointConflict(service, request);
            db.update("UPDATE m_mapping_import SET active=true WHERE id=(SELECT map_id FROM m_waypoint WHERE id=?)", waypoint);
            db.update("UPDATE m_waypoint SET enabled=false WHERE id=?", waypoint);
            assertWaypointConflict(service, request);
            db.update("UPDATE m_waypoint SET enabled=true,bed_id='OTHER-BED' WHERE id=?", waypoint);
            assertWaypointConflict(service, request);
            status.setRollbackOnly();
        });
        verify(simulator, never()).activateCommittedManifest();
    }

    private static void assertWaypointConflict(MissionPlanningService service, MissionPlanningService.ManifestRequest request) {
        var ex = assertThrows(org.springframework.web.server.ResponseStatusException.class,
                () -> service.dispatch(request, "fixture-perawat"));
        assertEquals(409, ex.getStatusCode().value());
        assertTrue(ex.getReason().contains("Waypoint"));
    }

    @Test
    void rollbackDoesNotLeaveAnOutboundIntent() {
        UUID real = fixtureMission(false, "CAP-ROLLBACK");
        var tx = new TransactionTemplate(manager);
        tx.executeWithoutResult(status -> {
            outbox("real").enqueueMission(real, "IN_TRANSIT", null, null);
            status.setRollbackOnly();
        });
        assertEquals(0, db.queryForObject("SELECT count(*) FROM t_simrs_outbound_sync WHERE mission_id=?", Integer.class, real));
    }

    private void verifyNoInteractionsPost() {
        verify(simrs, never()).postDeliveryStatusOnce(anyString(), anyString(), nullable(String.class), nullable(Integer.class), anyString());
    }

    private static String state(UUID id) {
        return db.queryForObject("SELECT status::text FROM t_mission WHERE id=?", String.class, id);
    }

    private static UUID fixtureMission(boolean simulated, String code) {
        UUID id = UUID.randomUUID();
        db.update("INSERT INTO t_mission(id,robot_id,waypoint_id,created_by,status,simulated,request_code) " +
                "VALUES (?,?,?,'fixture','EXECUTING',?,?)", id, ROBOT, waypoint, simulated, code);
        return id;
    }

    private SimrsOutboundSyncService outbox(String mode) {
        var service = new SimrsOutboundSyncService(db, simrs, manager);
        ReflectionTestUtils.setField(service, "robotMode", mode);
        return service;
    }

    private static void assertOutbox(UUID mission, String request, String status, String state, Integer http) {
        var result = db.queryForMap("SELECT state,last_http_status FROM t_simrs_outbound_sync " +
                "WHERE mission_id=? AND request_code=? AND to_status=?", mission, request, status);
        assertEquals(state, result.get("state"));
        assertEquals(http, result.get("last_http_status"));
    }
}

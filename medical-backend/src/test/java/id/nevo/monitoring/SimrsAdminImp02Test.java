package id.nevo.monitoring;

import id.nevo.monitoring.admin.SimrsAdminService;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionStatus;

import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class SimrsAdminImp02Test {
    private final JdbcTemplate db = mock(JdbcTemplate.class);
    private final SimrsProperties props = new SimrsProperties();
    private final SimrsDestinationPolicy policy = mock(SimrsDestinationPolicy.class);
    private final PlatformTransactionManager tx = mock(PlatformTransactionManager.class);
    private final TransactionStatus status = mock(TransactionStatus.class);

    private SimrsAdminService service() {
        props.setBaseUrl("https://old.invalid");
        when(policy.validate("https://new.invalid")).thenReturn(URI.create("https://new.invalid"));
        when(tx.getTransaction(any())).thenReturn(status);
        return new SimrsAdminService(db, props, policy, tx);
    }

    @Test
    void configChangesMemoryOnlyAfterSuccessfulCommit() {
        var service = service();
        service.updateConfig(Map.of("baseUrl", "https://new.invalid"), "admin");
        assertEquals("https://new.invalid", props.normalizedBaseUrl());
        var order = inOrder(db, tx);
        order.verify(db).update(contains("m_setting"), any(Object[].class));
        order.verify(db).update(contains("h_mapping_audit"), any(Object[].class));
        order.verify(tx).commit(status);
    }

    @Test
    void auditFailureKeepsActiveConfig() {
        var service = service();
        when(db.update(contains("h_mapping_audit"), any(Object[].class)))
                .thenThrow(new IllegalStateException("fixture audit failure"));
        assertThrows(IllegalStateException.class,
                () -> service.updateConfig(Map.of("baseUrl", "https://new.invalid"), "admin"));
        assertEquals("https://old.invalid", props.normalizedBaseUrl());
        verify(tx).rollback(status);
    }

    @Test
    void queuedReassignmentUpdatesSameMissionAndWritesAudit() {
        var service = service();
        UUID mission = UUID.randomUUID();
        when(db.queryForList(contains("FOR UPDATE"), eq(mission)))
                .thenReturn(List.of(Map.of("robot_id", "NEVO-01", "status", "QUEUED")));
        when(db.query(anyString(), any(org.springframework.jdbc.core.RowMapper.class), eq("NEVO-02")))
                .thenReturn(List.of("VERIFIED"));
        when(db.update(contains("UPDATE t_mission SET robot_id"), any(Object[].class))).thenReturn(1);

        Map<String, Object> result = service.reassignMission(mission, "NEVO-02", "admin");
        assertEquals(mission.toString(), result.get("reassigned"));
        verify(db).update(contains("h_mission_event"), any(Object[].class));
        verify(db, never()).update(contains("INSERT INTO t_mission"), any(Object[].class));
    }

    @Test
    void nonQueuedReassignmentDoesNotWrite() {
        var service = service();
        UUID mission = UUID.randomUUID();
        when(db.queryForList(contains("FOR UPDATE"), eq(mission)))
                .thenReturn(List.of(Map.of("robot_id", "NEVO-01", "status", "EXECUTING")));
        assertThrows(IllegalStateException.class,
                () -> service.reassignMission(mission, "NEVO-02", "admin"));
        verify(db, never()).update(anyString(), any(Object[].class));
    }

    @Test
    void multiStopManifestCannotBeSplitBySingleOrPartialBatchReassignment() {
        var service = service();
        UUID mission = UUID.randomUUID();
        UUID manifest = UUID.randomUUID();
        when(db.queryForList(contains("FOR UPDATE"), eq(mission)))
                .thenReturn(List.of(Map.of("robot_id", "NEVO-01", "status", "QUEUED",
                        "manifest_id", manifest)));
        when(db.queryForObject(contains("count(*) FROM t_mission WHERE manifest_id"),
                eq(Integer.class), eq(manifest))).thenReturn(2);

        assertThrows(IllegalStateException.class,
                () -> service.reassignMission(mission, "NEVO-02", "admin"));
        verify(db, never()).update(contains("UPDATE t_mission SET robot_id"), any(Object[].class));
    }

    @Test
    void unverifiedTargetCannotReceiveQueuedMission() {
        var service = service();
        UUID mission = UUID.randomUUID();
        when(db.queryForList(contains("FOR UPDATE"), eq(mission)))
                .thenReturn(List.of(Map.of("robot_id", "NEVO-01", "status", "QUEUED")));
        when(db.query(anyString(), any(org.springframework.jdbc.core.RowMapper.class), eq("NEVO-02")))
                .thenReturn(List.of("DRAFT"));
        assertThrows(IllegalStateException.class,
                () -> service.reassignMission(mission, "NEVO-02", "admin"));
        verify(db, never()).update(contains("UPDATE t_mission"), any(Object[].class));
    }

    @Test
    void auditFailureRollsBackSingleReassignment() {
        var service = service();
        UUID mission = UUID.randomUUID();
        when(db.queryForList(contains("FOR UPDATE"), eq(mission)))
                .thenReturn(List.of(Map.of("robot_id", "NEVO-01", "status", "QUEUED")));
        when(db.query(anyString(), any(org.springframework.jdbc.core.RowMapper.class), eq("NEVO-02")))
                .thenReturn(List.of("VERIFIED"));
        when(db.update(contains("UPDATE t_mission"), any(Object[].class))).thenReturn(1);
        when(db.update(contains("h_mission_event"), any(Object[].class)))
                .thenThrow(new IllegalStateException("fixture audit failure"));
        assertThrows(IllegalStateException.class,
                () -> service.reassignMission(mission, "NEVO-02", "admin"));
        verify(tx).rollback(status);
    }

    @Test
    void batchReportsMalformedItemWithoutAbortingValidNeighbor() {
        var service = service();
        UUID mission = UUID.randomUUID();
        when(db.queryForList(contains("FOR UPDATE"), eq(mission)))
                .thenReturn(List.of(Map.of("robot_id", "NEVO-01", "status", "QUEUED")));
        when(db.query(anyString(), any(org.springframework.jdbc.core.RowMapper.class), eq("NEVO-02")))
                .thenReturn(List.of("VERIFIED"));
        when(db.update(contains("UPDATE t_mission"), any(Object[].class))).thenReturn(1);
        List<Map<String, Object>> result = service.reassignBatch(
                java.util.Arrays.asList(null, Map.of("missionId", mission.toString(), "robotId", "NEVO-02")), "admin");
        assertEquals(2, result.size());
        assertEquals(false, result.get(0).get("ok"));
        assertEquals(true, result.get(1).get("ok"));
        verify(tx).commit(status);
    }
}

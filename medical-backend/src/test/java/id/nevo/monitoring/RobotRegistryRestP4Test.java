package id.nevo.monitoring;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.Authentication;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Lapisan REST RobotRegistryApi.register + registry listing (400/409/201); tanpa DB nyata. */
class RobotRegistryRestP4Test {

    private static final String EXISTS_SQL = "SELECT EXISTS(SELECT 1 FROM m_robot WHERE robot_id=?)";
    private static final String FIELDS = "robot_id,name,model,device_code,host(internal_ip) AS internal_ip,ssid,registration_status,registered_at,updated_at";
    private static final String FIND_SQL = "SELECT " + FIELDS + " FROM m_robot WHERE robot_id=?";
    private static final String INSERT_SQL = "INSERT INTO m_robot(robot_id,name,model,device_code,internal_ip,ssid,registration_status) VALUES (?,?,COALESCE(?,'NEVO-A1'),?,?::inet,?,?)";
    private static final String AUDIT_SQL = "INSERT INTO h_mapping_audit(actor,operation,mapping_id) VALUES (?,?,?)";

    private final JdbcTemplate db = mock(JdbcTemplate.class);
    private final Authentication admin = mock(Authentication.class);
    private final RobotRegistryApi api = new RobotRegistryApi(db);

    RobotRegistryRestP4Test() {
        when(admin.getName()).thenReturn("admin");
        when(admin.getAuthorities()).thenAnswer(ignored -> List.of());
    }

    private HttpStatus post(RobotRegistryApi.RobotReq req) {
        var ex = assertThrows(ResponseStatusException.class, () -> api.register(req, admin));
        return HttpStatus.valueOf(ex.getStatusCode().value());
    }

    @Test
    void nullOrInvalidBodyIs400AndNeverWrites() {
        assertEquals(HttpStatus.BAD_REQUEST, post(null));
        // Supplied robotId too short or containing spaces is rejected.
        assertEquals(HttpStatus.BAD_REQUEST, post(new RobotRegistryApi.RobotReq("AB", "Robot A", null)));
        assertEquals(HttpStatus.BAD_REQUEST, post(new RobotRegistryApi.RobotReq("NEVO 02", "Robot 2", null)));
        // nama kosong / melebihi 150
        assertEquals(HttpStatus.BAD_REQUEST, post(new RobotRegistryApi.RobotReq("NEVO-02", "", null)));
        assertEquals(HttpStatus.BAD_REQUEST, post(new RobotRegistryApi.RobotReq("NEVO-02", "X".repeat(151), null)));
        // model melebihi 100
        assertEquals(HttpStatus.BAD_REQUEST, post(new RobotRegistryApi.RobotReq("NEVO-02", "Robot 2", "M".repeat(101))));
        verify(db, never()).update(anyString(), any(Object[].class));
    }

    @Test
    void duplicateRobotIdIs409AndNoInsert() {
        when(db.queryForObject(EXISTS_SQL, Boolean.class, "NEVO-01")).thenReturn(true);

        assertEquals(HttpStatus.CONFLICT, post(new RobotRegistryApi.RobotReq("NEVO-01", "Robot 1", "NEVO-A1")));

        verify(db, never()).update(anyString(), any(Object[].class));
    }

    @Test
    void validRegistrationInsertsNameAndModelAndAudits() {
        when(db.queryForObject(EXISTS_SQL, Boolean.class, "NEVO-02")).thenReturn(false);
        when(db.queryForList(FIND_SQL, "NEVO-02")).thenReturn(List.of(Map.of(
                "robot_id", "NEVO-02", "name", "Robot Pengantar Obat NEVO #2",
                "model", "NEVO-B2", "registration_status", "DRAFT")));

        Map<String, Object> res = api.register(new RobotRegistryApi.RobotReq("NEVO-02", "Robot Pengantar Obat NEVO #2", "NEVO-B2"), admin);

        assertEquals("NEVO-02", res.get("robotId"));
        assertEquals("NEVO-B2", res.get("model"));
        assertEquals("DRAFT", res.get("registrationStatus"));
        verify(db).update(INSERT_SQL, "NEVO-02", "Robot Pengantar Obat NEVO #2", "NEVO-B2",
                null, null, null, "DRAFT");
        verify(db).update(eq(AUDIT_SQL), eq("admin"), eq("ROBOT_REGISTER"), isNull());
    }

    @Test
    void blankModelFallsBackToDatabaseDefault() {
        when(db.queryForObject(EXISTS_SQL, Boolean.class, "NEVO-03")).thenReturn(false);
        when(db.queryForList(FIND_SQL, "NEVO-03")).thenReturn(List.of(Map.of(
                "robot_id", "NEVO-03", "name", "Robot #3", "model", "NEVO-A1",
                "registration_status", "DRAFT")));

        Map<String, Object> res = api.register(new RobotRegistryApi.RobotReq("NEVO-03", "Robot #3", ""), admin);

        assertEquals("NEVO-A1", res.get("model"));
        // An empty model is normalized to null and COALESCE selects the DB default.
        verify(db).update(INSERT_SQL, "NEVO-03", "Robot #3", null, null, null, null, "DRAFT");
        verify(db).update(eq(AUDIT_SQL), eq("admin"), eq("ROBOT_REGISTER"), isNull());
    }

    @Test
    void registryListingIsMappedToCamelCase() {
        when(db.queryForList("SELECT " + FIELDS + " FROM m_robot ORDER BY robot_id"))
                .thenReturn(List.of(
                        Map.of("robot_id", "NEVO-01", "name", "Robot 1", "model", "NEVO-A1", "registered_at", "2026-10-29T17:03:32Z"),
                        // baris NEVO-02 tanpa model/registered_at (Map.of tidak menerima null)
                        Map.of("robot_id", "NEVO-02", "name", "Robot 2")));

        List<Map<String, Object>> list = api.registry();

        assertEquals(2, list.size());
        assertEquals("NEVO-01", list.get(0).get("robotId"));
        assertEquals("2026-10-29T17:03:32Z", list.get(0).get("registeredAt"));
        assertNull(list.get(1).get("registeredAt")); // registered_at null → null tanpa exception
        assertEquals("NEVO-02", list.get(1).get("robotId"));
    }

    @Test
    void deviceCodeCreatesPendingVerificationNotVerified() {
        when(db.queryForList(FIND_SQL, "NEVO-04")).thenReturn(List.of(Map.of(
                "robot_id", "NEVO-04", "name", "Robot 4", "model", "NEVO-A1",
                "device_code", "SIM-04", "registration_status", "PENDING_VERIFICATION")));
        var result = api.register(new RobotRegistryApi.RobotReq("NEVO-04", "Robot 4", null,
                "SIM-04", null, null), admin);
        assertEquals("PENDING_VERIFICATION", result.get("registrationStatus"));
        verify(db).update(INSERT_SQL, "NEVO-04", "Robot 4", null, "SIM-04", null, null,
                "PENDING_VERIFICATION");
    }
}

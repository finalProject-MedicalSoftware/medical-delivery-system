package id.nevo.monitoring;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.Authentication;
import org.springframework.web.server.ResponseStatusException;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class RealCommandImp02Test {
    private final JdbcTemplate db = mock(JdbcTemplate.class);
    private final InternalPublisher publisher = mock(InternalPublisher.class);
    private final Authentication user = mock(Authentication.class);
    @SuppressWarnings("unchecked")
    private final ObjectProvider<SimulatedRobotService> provider = mock(ObjectProvider.class);
    private final RealRobotAdapter adapter = new RealRobotAdapter(db, publisher, "http://127.0.0.1:1", "test-only");
    private final MissionApi api = new MissionApi(db, provider, adapter, null, null);

    private void registeredRobot() {
        when(publisher.isConfigured()).thenReturn(true);
        when(user.getName()).thenReturn("operator");
        when(db.queryForObject("SELECT count(*) FROM m_robot WHERE robot_id = ?", Integer.class, "NEVO-01"))
                .thenReturn(1);
        when(db.queryForObject("SELECT registration_status FROM m_robot WHERE robot_id = ?", String.class, "NEVO-01"))
                .thenReturn("VERIFIED");
    }

    @Test
    void localInvalidCommandPersistsRejectionAndReturns400WithoutDownlink() {
        registeredRobot();

        ResponseStatusException error = assertThrows(ResponseStatusException.class,
                () -> api.sendCommand("NEVO-01",
                        new MissionApi.CommandReq("CMD_SET_SPEED", Map.of("speed", 3.0)), user));

        assertEquals(HttpStatus.BAD_REQUEST, error.getStatusCode());
        assertEquals("INVALID_PARAMS", error.getReason());
        verify(db).update(contains("status='REJECTED'"), eq("INVALID_PARAMS"), any());
        verify(publisher, never()).publishCommandChecked(any());
    }

    @Test
    void validTargetedZeroStopKeepsTransportOnlyAcceptance() {
        registeredRobot();

        Map<String, Object> result = api.sendCommand("NEVO-01",
                new MissionApi.CommandReq("CMD_TELEOP_DRIVE", Map.of("linear", 0, "angular", 0)), user);

        assertNotNull(result.get("commandId"));
        assertEquals(false, result.get("simulated"));
        verify(publisher).publishCommandChecked(any());
        verify(db, never()).update(contains("status='REJECTED'"), any(), any());
    }

    @Test
    void gatewayConflictIsNotConvertedToLocalBadRequest() {
        registeredRobot();
        doThrow(new ResponseStatusException(HttpStatus.CONFLICT, "gateway rejected"))
                .when(publisher).publishCommandChecked(any());

        ResponseStatusException error = assertThrows(ResponseStatusException.class,
                () -> api.sendCommand("NEVO-01",
                        new MissionApi.CommandReq("CMD_TELEOP_DRIVE", Map.of("linear", 0, "angular", 0)), user));

        assertEquals(HttpStatus.CONFLICT, error.getStatusCode());
        verify(db).update(contains("status='UNKNOWN'"), (Object) any());
    }
}

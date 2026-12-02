package id.nevo.monitoring;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.core.userdetails.User;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.sql.Timestamp;
import java.time.Instant;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.beans.factory.ObjectProvider;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class Imp07AccessTest {
    private final JdbcTemplate db = mock(JdbcTemplate.class);
    private final PasswordEncoder encoder = mock(PasswordEncoder.class);
    private final Authentication farmasi = new UsernamePasswordAuthenticationToken(
            User.withUsername("farmasi").password("hash").roles("FARMASI").build(), "",
            List.of(new SimpleGrantedAuthority("ROLE_FARMASI")));

    @AfterEach void clear() { SecurityContextHolder.clearContext(); }

    @Test void stepUpRequiresMatchingOneUseActionAndActivePassword() {
        var service = new ReauthenticationService(db, encoder);
        var request = new MockHttpServletRequest();
        when(db.queryForList(contains("password_hash"), eq(String.class), eq("farmasi"))).thenReturn(List.of("hash"));
        when(encoder.matches("valid", "hash")).thenReturn(true);
        service.prove(request, farmasi, "USER_CREATE", "valid");
        service.consume(request, farmasi, "USER_CREATE");
        ResponseStatusException reused = assertThrows(ResponseStatusException.class,
                () -> service.consume(request, farmasi, "USER_CREATE"));
        assertEquals(HttpStatus.FORBIDDEN, reused.getStatusCode());
        service.prove(request, farmasi, "USER_CREATE", "valid");
        assertThrows(ResponseStatusException.class, () -> service.consume(request, farmasi, "USER_DELETE"));
        assertThrows(ResponseStatusException.class, () -> service.consume(request, farmasi, "USER_CREATE"));
    }

    @Test void loginStoresCurrentRevocationVersionInSession() {
        var manager = mock(AuthenticationManager.class);
        when(manager.authenticate(any())).thenReturn(farmasi);
        when(db.queryForObject(contains("session_version"), eq(Long.class), eq("farmasi"))).thenReturn(4L);
        var api = new AuthApi(manager, db, encoder, mock(ReauthenticationService.class));
        var request = new MockHttpServletRequest("POST", "/api/v1/auth/login");
        var response = new MockHttpServletResponse();
        assertEquals(HttpStatus.OK, api.login(new AuthApi.LoginRequest("farmasi", "password"),
                request, response).getStatusCode());
        assertEquals(4L, request.getSession().getAttribute(SessionAuthorityFilter.SESSION_VERSION_KEY));
    }

    @Test void changedRoleRevokesHttpSessionBeforeRequestContinues() throws Exception {
        var request = new MockHttpServletRequest("GET", "/api/v1/users");
        request.getSession(true);
        request.getSession().setAttribute(SessionAuthorityFilter.SESSION_VERSION_KEY, 0L);
        var response = new MockHttpServletResponse();
        SecurityContextHolder.getContext().setAuthentication(farmasi);
        when(db.queryForList(contains("role::text"), eq("farmasi")))
                .thenReturn(List.of(Map.of("role", "OPERATOR", "session_version", 0L)));
        new SessionAuthorityFilter(db).doFilter(request, response, new MockFilterChain());
        assertEquals(401, response.getStatus());
        assertNull(SecurityContextHolder.getContext().getAuthentication());
        assertTrue(request.getSession(false) == null || request.getSession(false).isNew());
    }

    @Test void changedSessionVersionRevokesOtherSessions() throws Exception {
        var request = new MockHttpServletRequest("GET", "/api/v1/users");
        request.getSession(true);
        request.getSession().setAttribute(SessionAuthorityFilter.SESSION_VERSION_KEY, 0L);
        var response = new MockHttpServletResponse();
        SecurityContextHolder.getContext().setAuthentication(farmasi);
        when(db.queryForList(contains("role::text"), eq("farmasi")))
                .thenReturn(List.of(Map.of("role", "FARMASI", "session_version", 1L)));
        new SessionAuthorityFilter(db).doFilter(request, response, new MockFilterChain());
        assertEquals(401, response.getStatus());
    }

    @Test void selfRoleChangeAndSelfDeactivationHaveNoWrite() {
        var reauth = mock(ReauthenticationService.class);
        var audit = mock(AccessAuditService.class);
        var api = new UserApi(db, encoder, reauth, audit);
        UUID id = UUID.randomUUID();
        when(db.queryForList(contains("FOR UPDATE"), eq(id)))
                .thenReturn(List.of(Map.of("username", "farmasi", "role", "FARMASI", "active", true)));
        when(db.queryForObject(contains("SELECT username"), eq(String.class), eq(id))).thenReturn("farmasi");
        assertThrows(ResponseStatusException.class, () -> api.update(id,
                new UserApi.UserUpdateReq("Farmasi", "OPERATOR", true), farmasi, new MockHttpServletRequest()));
        assertThrows(ResponseStatusException.class, () -> api.toggle(id, farmasi, new MockHttpServletRequest()));
        verify(db, never()).update(startsWith("UPDATE m_user"), any(Object[].class));
    }

    @Test void lastActiveFarmasiCannotBeDisabledOrDemoted() {
        var api = new UserApi(db, encoder, mock(ReauthenticationService.class), mock(AccessAuditService.class));
        UUID id = UUID.randomUUID();
        when(db.queryForList(contains("FOR UPDATE"), eq(id)))
                .thenReturn(List.of(Map.of("username", "other", "role", "FARMASI", "active", true)));
        when(db.queryForObject(contains("SELECT username"), eq(String.class), eq(id))).thenReturn("other");
        when(db.queryForObject(contains("role=?::user_role"), eq(Integer.class), eq("FARMASI")))
                .thenReturn(1);
        assertEquals(HttpStatus.CONFLICT, assertThrows(ResponseStatusException.class,
                () -> api.update(id, new UserApi.UserUpdateReq("Other", "OPERATOR", true),
                        farmasi, new MockHttpServletRequest())).getStatusCode());
        assertEquals(HttpStatus.CONFLICT, assertThrows(ResponseStatusException.class,
                () -> api.toggle(id, farmasi, new MockHttpServletRequest())).getStatusCode());
        verify(db, never()).update(startsWith("UPDATE m_user"), any(Object[].class));
    }

    @Test void scheduleRejectsInvalidTimeAndInactiveFarmasi() {
        var service = new ScheduledManifestService(db, mock(MissionPlanningService.class),
                mock(AccessAuditService.class), new com.fasterxml.jackson.databind.ObjectMapper(),
                mock(org.springframework.transaction.PlatformTransactionManager.class));
        when(db.queryForObject(contains("m_user"), eq(Integer.class), eq("farmasi"))).thenReturn(1);
        UUID requestId = UUID.randomUUID();
        var manifest = new MissionPlanningService.ManifestRequest("NEVO-01", List.of(), requestId);
        var past = new ScheduledManifestService.ScheduleRequest(manifest, "2020-01-01T00:00:00Z", "Asia/Jakarta");
        assertEquals(HttpStatus.BAD_REQUEST, assertThrows(ResponseStatusException.class,
                () -> service.create(past, "farmasi")).getStatusCode());
        var invalidZone = new ScheduledManifestService.ScheduleRequest(manifest, "2099-01-01T00:00:00Z", "Invalid/Zone");
        assertEquals(HttpStatus.BAD_REQUEST, assertThrows(ResponseStatusException.class,
                () -> service.create(invalidZone, "farmasi")).getStatusCode());
        when(db.queryForObject(contains("m_user"), eq(Integer.class), eq("disabled"))).thenReturn(0);
        assertEquals(HttpStatus.FORBIDDEN, assertThrows(ResponseStatusException.class,
                () -> service.create(invalidZone, "disabled")).getStatusCode());
        verify(db, never()).update(contains("t_scheduled_manifest"), any(Object[].class));
    }

    @Test void matchingScheduleRequestIdIsIdempotentAndDifferentIntentConflicts() {
        var planner = mock(MissionPlanningService.class);
        var audit = mock(AccessAuditService.class);
        var manager = mock(PlatformTransactionManager.class);
        when(manager.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
        var service = new ScheduledManifestService(db, planner, audit,
                new com.fasterxml.jackson.databind.ObjectMapper(), manager);
        when(db.queryForObject(contains("m_user"), eq(Integer.class), eq("farmasi"))).thenReturn(1);
        when(db.queryForObject(contains("t_manifest_request"), eq(Integer.class), any(UUID.class))).thenReturn(0);
        UUID requestId = UUID.randomUUID();
        var manifest = new MissionPlanningService.ManifestRequest("NEVO-01", List.of(), requestId);
        var schedule = new ScheduledManifestService.ScheduleRequest(manifest, "2099-01-01T00:00:00Z", "Asia/Jakarta");
        UUID id = UUID.randomUUID();
        var row = Map.<String, Object>of("id", id, "request_id", requestId,
                "payload_fingerprint", MissionPlanningService.fingerprint(manifest),
                "scheduled_at", Timestamp.from(Instant.parse(schedule.scheduledAt())),
                "timezone", "Asia/Jakarta", "state", "SCHEDULED");
        when(db.update(contains("INSERT INTO t_scheduled_manifest"), any(Object[].class))).thenReturn(0);
        when(db.queryForList(contains("WHERE request_id=?"), eq(requestId))).thenReturn(List.of(row));
        assertEquals(id, service.create(schedule, "farmasi").get("id"));
        var changed = new MissionPlanningService.ManifestRequest("NEVO-02", List.of(), requestId);
        assertEquals(HttpStatus.CONFLICT, assertThrows(ResponseStatusException.class,
                () -> service.create(new ScheduledManifestService.ScheduleRequest(changed,
                        schedule.scheduledAt(), schedule.timezone()), "farmasi")).getStatusCode());
    }

    @Test void immediateDispatchCannotReusePendingScheduledRequestId() {
        var simulator = mock(SimulatedRobotService.class);
        @SuppressWarnings("unchecked")
        ObjectProvider<SimulatedRobotService> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(simulator);
        when(simulator.getRobotState()).thenReturn(Map.of("robotId", "NEVO-01", "status", "IDLE"));
        UUID requestId = UUID.randomUUID();
        when(db.queryForList(contains("FROM t_scheduled_manifest WHERE request_id=?"), eq(requestId)))
                .thenReturn(List.of(Map.of("id", UUID.randomUUID())));
        var service = new MissionPlanningService(db, mock(SimrsClientService.class), provider,
                mock(PlatformTransactionManager.class));
        var item = new MissionPlanningService.ManifestItem("MRN-A", "ROOM-A", "BED-A",
                "2099-01-01T00:00:00Z", UUID.randomUUID(), 0, "REQ-A");
        var manifest = new MissionPlanningService.ManifestRequest("NEVO-01", List.of(item), requestId);
        assertEquals(HttpStatus.CONFLICT, assertThrows(ResponseStatusException.class,
                () -> service.dispatch(manifest, "farmasi")).getStatusCode());
        verify(simulator, never()).activateCommittedManifest();
    }

    @Test void newBusinessErrorsRemainReadableWithoutLeakingUnexpectedText() {
        assertEquals("Role harus FARMASI atau OPERATOR",
                ApiErrorSanitizer.sanitize("Role harus FARMASI atau OPERATOR", 400));
        assertEquals("Tanggal, waktu, atau timezone jadwal tidak valid",
                ApiErrorSanitizer.sanitize("Tanggal, waktu, atau timezone jadwal tidak valid", 400));
        assertEquals("Permintaan gagal (HTTP 500)",
                ApiErrorSanitizer.sanitize("database password=my-secret", 500));
    }
}

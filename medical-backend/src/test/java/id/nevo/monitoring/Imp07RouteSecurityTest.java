package id.nevo.monitoring;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(controllers = Imp07RouteSecurityTest.Routes.class)
@Import({SecurityConfiguration.class, Imp07RouteSecurityTest.Routes.class})
class Imp07RouteSecurityTest {
    @Autowired MockMvc mvc;
    @MockBean JdbcTemplate db;

    @BeforeEach void activeUsers() {
        when(db.queryForList(contains("role::text"), eq("operator")))
                .thenReturn(List.of(java.util.Map.of("role", "OPERATOR", "session_version", 0L)));
        when(db.queryForList(contains("role::text"), eq("farmasi")))
                .thenReturn(List.of(java.util.Map.of("role", "PERAWAT", "session_version", 0L)));
    }

    @Test void missionAndScheduleMutationsArePerawatOnly() throws Exception {
        mvc.perform(post("/api/v1/missions/manifest").with(user("operator").roles("OPERATOR")).sessionAttr(SessionAuthorityFilter.SESSION_VERSION_KEY, 0L).with(csrf()))
                .andExpect(status().isForbidden());
        mvc.perform(post("/api/v1/missions/schedules").with(user("operator").roles("OPERATOR")).sessionAttr(SessionAuthorityFilter.SESSION_VERSION_KEY, 0L).with(csrf()))
                .andExpect(status().isForbidden());
        mvc.perform(post("/api/v1/missions/1/cancel").with(user("operator").roles("OPERATOR")).sessionAttr(SessionAuthorityFilter.SESSION_VERSION_KEY, 0L).with(csrf()))
                .andExpect(status().isForbidden());
        mvc.perform(post("/api/v1/simrs/admin/mission/reassign").with(user("operator").roles("OPERATOR")).sessionAttr(SessionAuthorityFilter.SESSION_VERSION_KEY, 0L).with(csrf()))
                .andExpect(status().isForbidden());
        mvc.perform(post("/api/v1/missions/manifest").with(user("farmasi").roles("PERAWAT")).sessionAttr(SessionAuthorityFilter.SESSION_VERSION_KEY, 0L).with(csrf()))
                .andExpect(status().isOk());
        mvc.perform(post("/api/v1/missions/schedules").with(user("farmasi").roles("PERAWAT")).sessionAttr(SessionAuthorityFilter.SESSION_VERSION_KEY, 0L).with(csrf()))
                .andExpect(status().isOk());
        mvc.perform(post("/api/v1/missions/1/cancel").with(user("farmasi").roles("PERAWAT")).sessionAttr(SessionAuthorityFilter.SESSION_VERSION_KEY, 0L).with(csrf()))
                .andExpect(status().isOk());
        mvc.perform(post("/api/v1/simrs/admin/mission/reassign").with(user("farmasi").roles("PERAWAT")).sessionAttr(SessionAuthorityFilter.SESSION_VERSION_KEY, 0L).with(csrf()))
                .andExpect(status().isOk());
    }

    @Test void onlyPerawatMayControlVoiceWhileOperatorCanReadLogs() throws Exception {
        mvc.perform(post("/api/v1/voice/web/calls").with(user("operator").roles("OPERATOR"))
                        .sessionAttr(SessionAuthorityFilter.SESSION_VERSION_KEY, 0L).with(csrf()))
                .andExpect(status().isForbidden());
        mvc.perform(post("/api/v1/voice/web/calls").with(user("farmasi").roles("PERAWAT"))
                        .sessionAttr(SessionAuthorityFilter.SESSION_VERSION_KEY, 0L).with(csrf()))
                .andExpect(status().isOk());
        mvc.perform(get("/api/v1/voice/logs").with(user("operator").roles("OPERATOR"))
                        .sessionAttr(SessionAuthorityFilter.SESSION_VERSION_KEY, 0L))
                .andExpect(status().isOk());
        mvc.perform(get("/api/v1/voice/logs").with(user("farmasi").roles("PERAWAT"))
                        .sessionAttr(SessionAuthorityFilter.SESSION_VERSION_KEY, 0L))
                .andExpect(status().isOk());
    }

    @Test void technicalAndSharedRoutesRespectRole() throws Exception {
        mvc.perform(post("/api/v1/robots/NEVO-01/commands").with(user("farmasi").roles("PERAWAT")).sessionAttr(SessionAuthorityFilter.SESSION_VERSION_KEY, 0L).with(csrf()))
                .andExpect(status().isForbidden());
        mvc.perform(post("/api/v1/maps/1/activate").with(user("farmasi").roles("PERAWAT")).sessionAttr(SessionAuthorityFilter.SESSION_VERSION_KEY, 0L).with(csrf()))
                .andExpect(status().isForbidden());
        mvc.perform(get("/api/v1/robots/registry").with(user("farmasi").roles("PERAWAT")).sessionAttr(SessionAuthorityFilter.SESSION_VERSION_KEY, 0L))
                .andExpect(status().isForbidden());
        mvc.perform(post("/api/v1/robots/NEVO-01/commands").with(user("operator").roles("OPERATOR")).sessionAttr(SessionAuthorityFilter.SESSION_VERSION_KEY, 0L).with(csrf()))
                .andExpect(status().isOk());
        mvc.perform(get("/api/v1/users").with(user("operator").roles("OPERATOR")).sessionAttr(SessionAuthorityFilter.SESSION_VERSION_KEY, 0L))
                .andExpect(status().isOk());
        mvc.perform(get("/api/v1/users").with(user("farmasi").roles("PERAWAT")).sessionAttr(SessionAuthorityFilter.SESSION_VERSION_KEY, 0L))
                .andExpect(status().isOk());
        mvc.perform(get("/api/v1/activity-log").with(user("farmasi").roles("PERAWAT")).sessionAttr(SessionAuthorityFilter.SESSION_VERSION_KEY, 0L))
                .andExpect(status().isOk());
        mvc.perform(post("/api/v1/integrations/simrs/outbox/1/retry")
                .with(user("farmasi").roles("PERAWAT")).sessionAttr(SessionAuthorityFilter.SESSION_VERSION_KEY, 0L).with(csrf()))
                .andExpect(status().isOk());
        mvc.perform(post("/api/v1/integrations/simrs/delivery-status")
                .with(user("farmasi").roles("PERAWAT")).sessionAttr(SessionAuthorityFilter.SESSION_VERSION_KEY, 0L).with(csrf()))
                .andExpect(status().isForbidden());
    }

    @RestController
    static class Routes {
        @PostMapping({"/api/v1/missions/manifest", "/api/v1/missions/schedules",
                "/api/v1/missions/{id}/cancel", "/api/v1/simrs/admin/mission/reassign",
                "/api/v1/robots/{id}/commands", "/api/v1/maps/{id}/activate",
                "/api/v1/integrations/simrs/outbox/{id}/retry",
                "/api/v1/integrations/simrs/delivery-status", "/api/v1/voice/web/calls"})
        String post() { return "ok"; }
        @GetMapping({"/api/v1/robots/registry", "/api/v1/users", "/api/v1/activity-log", "/api/v1/voice/logs"})
        String get() { return "ok"; }
    }
}

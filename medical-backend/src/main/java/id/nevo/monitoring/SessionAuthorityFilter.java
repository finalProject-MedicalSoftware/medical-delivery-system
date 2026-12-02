package id.nevo.monitoring;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;

/** Rechecks role, active state and revocation version before session authority is used. */
public class SessionAuthorityFilter extends OncePerRequestFilter {
    static final String SESSION_VERSION_KEY = "nevo.sessionVersion";
    private final JdbcTemplate db;

    public SessionAuthorityFilter(JdbcTemplate db) { this.db = db; }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth != null && auth.isAuthenticated() && auth.getAuthorities().stream()
                .anyMatch(a -> a.getAuthority().startsWith("ROLE_"))) {
            try {
                var accounts = db.queryForList("SELECT role::text AS role,session_version FROM m_user " +
                        "WHERE username=? AND active", auth.getName());
                Object savedVersion = request.getSession(false) == null ? null :
                        request.getSession(false).getAttribute(SESSION_VERSION_KEY);
                if (accounts.size() != 1 || !(savedVersion instanceof Number version) ||
                        version.longValue() != ((Number) accounts.get(0).get("session_version")).longValue() ||
                        auth.getAuthorities().stream().noneMatch(a ->
                                a.getAuthority().equals("ROLE_" + accounts.get(0).get("role")))) {
                    SecurityContextHolder.clearContext();
                    if (request.getSession(false) != null) request.getSession(false).invalidate();
                    response.sendError(HttpServletResponse.SC_UNAUTHORIZED);
                    return;
                }
            } catch (RuntimeException unavailable) {
                response.sendError(HttpServletResponse.SC_SERVICE_UNAVAILABLE);
                return;
            }
        }
        chain.doFilter(request, response);
    }
}

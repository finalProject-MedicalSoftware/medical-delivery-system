package id.nevo.monitoring;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpSession;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.Authentication;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;
import java.util.Set;

/** One use, action-bound password proof in the existing HTTP session. */
@Service
public class ReauthenticationService {
    private static final String KEY = "nevo.stepup";
    private static final long TTL_SECONDS = 120;
    private static final Set<String> ACTIONS = Set.of(
            "USER_CREATE", "USER_UPDATE", "USER_TOGGLE", "USER_DELETE",
            "SIMRS_CONFIG", "WS_SESSION", "HMI_PAIR");
    private final JdbcTemplate db;
    private final PasswordEncoder encoder;

    public ReauthenticationService(JdbcTemplate db, PasswordEncoder encoder) {
        this.db = db;
        this.encoder = encoder;
    }

    public void prove(HttpServletRequest request, Authentication actor, String action, String password) {
        if (actor == null || !actor.isAuthenticated() || !ACTIONS.contains(action) || password == null)
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Aksi atau kredensial tidak valid");
        var hashes = db.queryForList("SELECT password_hash FROM m_user WHERE username=? AND active", String.class, actor.getName());
        if (hashes.size() != 1 || !encoder.matches(password, hashes.get(0)))
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Autentikasi ulang gagal");
        request.getSession(true).setAttribute(KEY, new Proof(actor.getName(), action, Instant.now().plusSeconds(TTL_SECONDS)));
    }

    public void consume(HttpServletRequest request, Authentication actor, String action) {
        HttpSession session = request.getSession(false);
        Object value = session == null ? null : session.getAttribute(KEY);
        if (session != null) session.removeAttribute(KEY);
        if (!(value instanceof Proof proof) || actor == null ||
                !proof.username().equals(actor.getName()) || !proof.action().equals(action) ||
                !Instant.now().isBefore(proof.expiresAt()))
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Autentikasi ulang diperlukan");
    }

    private record Proof(String username, String action, Instant expiresAt) { }
}

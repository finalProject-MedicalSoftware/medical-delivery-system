package id.nevo.monitoring;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.Authentication;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.util.*;

@RestController
@RequestMapping("/api/v1/users")
public class UserApi {
    private static final Set<String> ROLES = Set.of("FARMASI", "OPERATOR");

    private final JdbcTemplate jdbc;
    private final PasswordEncoder encoder;
    private final ReauthenticationService reauthentication;
    private final AccessAuditService accessAudit;

    public UserApi(JdbcTemplate jdbc, PasswordEncoder encoder, ReauthenticationService reauthentication,
                   AccessAuditService accessAudit) {
        this.jdbc = jdbc;
        this.encoder = encoder;
        this.reauthentication = reauthentication;
        this.accessAudit = accessAudit;
    }

    @GetMapping
    public List<Map<String, Object>> list() {
        return jdbc.queryForList(
                "SELECT id, username, full_name, role, active, created_at, updated_at FROM m_user ORDER BY created_at");
    }

    @PostMapping
    @Transactional
    public Map<String, Object> create(@RequestBody UserReq req, Authentication auth, HttpServletRequest request) {
        reauthentication.consume(request, auth, "USER_CREATE");
        if (req == null) throw bad("Body tidak boleh kosong");
        String role = normalize(req.role());
        validate(req.username(), req.fullName(), role);
        if (req.password() == null || req.password().length() < 8) throw bad("Password minimal 8 karakter");
        Boolean used = jdbc.queryForObject("SELECT EXISTS(SELECT 1 FROM m_user WHERE username=?)", Boolean.class, req.username().trim());
        if (Boolean.TRUE.equals(used)) throw bad("Username sudah dipakai");
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO m_user(id,username,full_name,password_hash,role) VALUES (?,?,?,?,?::user_role)",
                id, req.username().trim(), req.fullName().trim(), encoder.encode(req.password()), role);
        audit(auth, "USER_CREATE");
        accessAudit.record(auth.getName(), "USER_CREATE", "USER", id.toString(), "ACCEPTED");
        return Map.of("id", id, "username", req.username().trim(), "role", role);
    }

    @PutMapping("/{id}")
    @Transactional
    public Map<String, Object> update(@PathVariable UUID id, @RequestBody UserUpdateReq req, Authentication auth,
                                      HttpServletRequest request) {
        reauthentication.consume(request, auth, "USER_UPDATE");
        if (req == null) throw bad("Body tidak boleh kosong");
        String role = normalize(req.role());
        validateProfile(req.fullName(), role);
        if (req.active() == null) throw bad("Status aktif wajib diisi");
        lockUsers();
        Map<String, Object> old = findLocked(id);
        if (isSelf(id, auth)) {
            if (!Boolean.TRUE.equals(req.active())) throw bad("Tidak bisa menonaktifkan akun sendiri");
            if (!role.equals(old.get("role"))) throw bad("Tidak bisa mengubah role akun sendiri");
        }
        if (Boolean.TRUE.equals(old.get("active")) &&
                (!Boolean.TRUE.equals(req.active()) || !role.equals(old.get("role"))))
            protectLastRole((String) old.get("role"));
        jdbc.update("UPDATE m_user SET full_name=?, role=?::user_role, active=?, " +
                        "session_version=session_version+1, updated_at=now() WHERE id=?",
                req.fullName().trim(), role, Boolean.TRUE.equals(req.active()), id);
        audit(auth, "USER_UPDATE");
        accessAudit.record(auth.getName(), "USER_UPDATE", "USER", id.toString(), "ACCEPTED");
        return Map.of("id", id, "role", role, "active", Boolean.TRUE.equals(req.active()));
    }

    @PatchMapping("/{id}/toggle")
    @Transactional
    public Map<String, Object> toggle(@PathVariable UUID id, Authentication auth, HttpServletRequest request) {
        reauthentication.consume(request, auth, "USER_TOGGLE");
        lockUsers();
        Map<String, Object> old = findLocked(id);
        Boolean active = (Boolean) old.get("active");
        if (Boolean.TRUE.equals(active) && isSelf(id, auth)) throw bad("Tidak bisa menonaktifkan akun sendiri");
        if (Boolean.TRUE.equals(active)) protectLastRole((String) old.get("role"));
        jdbc.update("UPDATE m_user SET active=NOT active, session_version=session_version+1, " +
                "updated_at=now() WHERE id=?", id);
        audit(auth, "USER_TOGGLE");
        accessAudit.record(auth.getName(), "USER_TOGGLE", "USER", id.toString(), "ACCEPTED");
        return Map.of("id", id, "active", !Boolean.TRUE.equals(active));
    }

    @DeleteMapping("/{id}")
    @Transactional
    public Map<String, Boolean> delete(@PathVariable UUID id, Authentication auth, HttpServletRequest request) {
        reauthentication.consume(request, auth, "USER_DELETE");
        lockUsers();
        Map<String, Object> old = findLocked(id);
        if (isSelf(id, auth)) throw bad("Tidak bisa menghapus akun sendiri");
        if (Boolean.TRUE.equals(old.get("active"))) protectLastRole((String) old.get("role"));
        jdbc.update("DELETE FROM m_user WHERE id=?", id);
        audit(auth, "USER_DELETE");
        accessAudit.record(auth.getName(), "USER_DELETE", "USER", id.toString(), "ACCEPTED");
        return Map.of("success", true);
    }

    private ResponseStatusException bad(String message) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, message);
    }

    private String normalize(String role) {
        return role == null ? "" : role.trim().toUpperCase(Locale.ROOT);
    }

    private void validate(String username, String fullName, String role) {
        if (username == null || !username.trim().matches("[A-Za-z0-9_.-]{3,64}"))
            throw bad("Username 3-64 karakter alfanumerik (boleh _ . -)");
        validateProfile(fullName, role);
    }

    private void validateProfile(String fullName, String role) {
        if (fullName == null || fullName.trim().isEmpty() || fullName.trim().length() > 150)
            throw bad("Nama lengkap 1-150 karakter");
        if (!ROLES.contains(role)) throw bad("Role harus FARMASI atau OPERATOR");
    }

    private void lockUsers() {
        jdbc.execute("LOCK TABLE m_user IN SHARE ROW EXCLUSIVE MODE");
    }

    private Map<String, Object> findLocked(UUID id) {
        var rows = jdbc.queryForList("SELECT username,role::text AS role,active FROM m_user WHERE id=? FOR UPDATE", id);
        if (rows.isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "User tidak ditemukan");
        return rows.get(0);
    }

    private void protectLastRole(String role) {
        Integer count = jdbc.queryForObject("SELECT count(*) FROM m_user WHERE active AND role=?::user_role",
                Integer.class, role);
        if (count == null || count <= 1) throw new ResponseStatusException(HttpStatus.CONFLICT,
                "Akun " + role + " aktif terakhir harus dipertahankan");
    }

    private void exists(UUID id) {
        Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM m_user WHERE id=?", Integer.class, id);
        if (n == null || n == 0) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "User tidak ditemukan");
    }

    private boolean isSelf(UUID id, Authentication auth) {
        String username = jdbc.queryForObject("SELECT username FROM m_user WHERE id=?", String.class, id);
        return username != null && username.equals(auth.getName());
    }

    private void audit(Authentication auth, String operation) {
        jdbc.update("INSERT INTO h_mapping_audit(actor,operation,mapping_id) VALUES (?,?,?)", auth.getName(), operation, null);
    }

    public record UserReq(String username, String fullName, String password, String role) {}

    public record UserUpdateReq(String fullName, String role, Boolean active) {}
}

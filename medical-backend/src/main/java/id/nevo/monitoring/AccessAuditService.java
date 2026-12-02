package id.nevo.monitoring;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/** Only identifiers and outcomes are persisted; never request bodies or credentials. */
@Service
public class AccessAuditService {
    private final JdbcTemplate db;

    public AccessAuditService(JdbcTemplate db) { this.db = db; }

    public void record(String actor, String action, String targetType, String targetId, String outcome) {
        db.update("INSERT INTO h_access_audit(actor,action,target_type,target_id,outcome) VALUES (?,?,?,?,?)",
                actor, action, targetType, targetId, outcome);
    }
}

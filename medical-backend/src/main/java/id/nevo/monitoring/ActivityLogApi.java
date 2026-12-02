package id.nevo.monitoring;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/** Read-only security/operation audit; patient data and credentials are never stored here. */
@RestController
@RequestMapping("/api/v1/activity-log")
public class ActivityLogApi {
    private final JdbcTemplate db;
    public ActivityLogApi(JdbcTemplate db) { this.db = db; }

    @GetMapping
    public List<Map<String, Object>> list(@RequestParam(defaultValue = "100") int limit) {
        return db.queryForList("SELECT id,actor,action,target_type,target_id,outcome,occurred_at FROM (" +
                "SELECT 'ACCESS:'||id AS id,actor,action,target_type,target_id,outcome,occurred_at FROM h_access_audit " +
                "UNION ALL SELECT 'SIMRS:'||id,actor,action,'SIMRS',sync_id::text,'ACCEPTED',occurred_at " +
                "FROM h_simrs_sync_action " +
                "UNION ALL SELECT 'MAPPING:'||id,actor,operation,'MAPPING',mapping_id::text,'ACCEPTED',happened_at " +
                "FROM h_mapping_audit) events ORDER BY occurred_at DESC,id DESC LIMIT ?",
                Math.max(1, Math.min(limit, 200)));
    }
}

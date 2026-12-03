package id.nevo.monitoring.admin;

import id.nevo.monitoring.SimrsProperties;
import id.nevo.monitoring.SimrsDestinationPolicy;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.*;

/** Admin-side SIMRS configuration: read/write config + mission reassign. */
@Service
public class SimrsAdminService {

    private static final Logger log = LoggerFactory.getLogger(SimrsAdminService.class);
    private final JdbcTemplate db;
    private final SimrsProperties props;
    private final SimrsDestinationPolicy destinationPolicy;
    private final ObjectMapper json = new ObjectMapper();
    private final TransactionTemplate transactions;

    public SimrsAdminService(JdbcTemplate db, SimrsProperties props, SimrsDestinationPolicy destinationPolicy,
                             PlatformTransactionManager transactionManager) {
        this.db = db;
        this.props = props;
        this.destinationPolicy = destinationPolicy;
        this.transactions = new TransactionTemplate(transactionManager);
        this.props.captureBootstrapBaseUrl();
    }

    @PostConstruct
    public void loadPersistedConfig() {
        List<String> rows = db.query("SELECT value_::text FROM m_setting WHERE key_ = ?", (rs, n) -> rs.getString(1), "simrs.config");
        if (rows.isEmpty()) return;
        try {
            JsonNode saved = json.readTree(rows.get(0));
            String baseUrl = saved.path("baseUrl").asText("");
            if (!baseUrl.isBlank()) props.setBaseUrl(destinationPolicy.validate(baseUrl).toString());
            log.info("Persisted SIMRS runtime configuration loaded");
        } catch (Exception ex) {
            log.error("Persisted SIMRS Base URL rejected; bootstrap configuration remains active");
        }
    }

    // ── config ────────────────────────────────────────────────────────────────

    public Map<String, Object> getConfig() {
        Map<String, Object> cfg = new LinkedHashMap<>();
        cfg.put("enabled", props.isEnabled());
        cfg.put("baseUrl", props.normalizedBaseUrl());
        cfg.put("writeEnabled", props.isWriteEnabled());
        cfg.put("pollIntervalSeconds", props.getPollIntervalSeconds());
        cfg.put("connectTimeoutMs", props.getConnectTimeoutMs());
        cfg.put("readTimeoutMs", props.getReadTimeoutMs());
        cfg.put("writeMaxAttempts", props.getWriteMaxAttempts());
        cfg.put("configured", props.isConfigured());
        return cfg;
    }

    public synchronized Map<String, Object> updateConfig(Map<String, Object> patch, String actor) {
        if (patch == null) throw new IllegalArgumentException("patch wajib ada");

        String baseUrl = stringFrom(patch, "baseUrl");
        if (baseUrl == null) throw new IllegalArgumentException("baseUrl wajib ada");
        String candidate = destinationPolicy.validate(baseUrl).toString();
        transactions.executeWithoutResult(ignored -> {
            savePropsToDb(candidate);
            db.update("INSERT INTO h_mapping_audit(actor,operation,mapping_id) VALUES (?,?,?)",
                    safeAgent(actor), "SIMRS_BASE_URL_UPDATE", null);
        });
        props.setBaseUrl(candidate);
        return getConfig();
    }

    public Map<String, Object> patchConfig(Map<String, Object> patch, String actor) {
        // alias — same as update; preserves endpoint contract flexibility
        return updateConfig(patch, actor);
    }

    // ── mission reassign ──────────────────────────────────────────────────────

    /**
     * Reassign a single mission to a different robot.
     * Only allowed for QUEUED missions (cannot reassign an in-progress mission).
     */
    public Map<String, Object> reassignMission(UUID missionId, String newRobotId, String operator) {
        if (missionId == null || newRobotId == null || newRobotId.isBlank())
            throw new IllegalArgumentException("missionId dan robotId wajib diisi");
        return transactions.execute(ignored -> reassignMissionInTransaction(missionId, newRobotId, operator));
    }

    private Map<String, Object> reassignMissionInTransaction(UUID missionId, String newRobotId, String operator) {
        List<Map<String, Object>> missions = db.queryForList(
                "SELECT robot_id, status::text AS status, manifest_id FROM t_mission WHERE id=? FOR UPDATE", missionId);
        if (missions.isEmpty()) throw new NoSuchElementException("Misi tidak ditemukan: " + missionId);
        String status = Objects.toString(missions.get(0).get("status"), "");
        if (!"QUEUED".equals(status)) throw new IllegalStateException("Hanya misi QUEUED yang bisa direassign; status saat ini: " + status);
        String oldRobotId = Objects.toString(missions.get(0).get("robot_id"), "");
        Object manifestId = missions.get(0).get("manifest_id");
        if (manifestId != null) {
            Integer groupSize = db.queryForObject(
                    "SELECT count(*) FROM t_mission WHERE manifest_id=?", Integer.class, manifestId);
            if (groupSize == null || groupSize != 1) {
                throw new IllegalStateException("Reassign manifest multi-stop memerlukan operasi grup yang disetujui");
            }
        }
        List<String> robots = db.query("SELECT registration_status FROM m_robot WHERE robot_id=?",
                (rs, n) -> rs.getString(1), newRobotId);
        if (robots.isEmpty()) throw new NoSuchElementException("Robot tidak ditemukan: " + newRobotId);
        if (!"VERIFIED".equals(robots.get(0)))
            throw new IllegalStateException("Robot tujuan belum eligible secara registri");
        int changed = db.update("UPDATE t_mission SET robot_id=?, updated_at=now() WHERE id=? AND status='QUEUED'",
                newRobotId, missionId);
        if (changed != 1) throw new IllegalStateException("Status misi berubah sebelum reassign");
        String agentName = safeAgent(operator);
        db.update("INSERT INTO h_mission_event(mission_id,status,source,message) VALUES (?, 'QUEUED', 'FARMASI', ?)",
                missionId, "Reassign " + oldRobotId + " ke " + newRobotId + " oleh " + agentName);
        db.update("INSERT INTO h_access_audit(actor,action,target_type,target_id,outcome) " +
                "VALUES (?,'MISSION_REASSIGN','MISSION',?,'ACCEPTED')", agentName, missionId.toString());
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        log.info("Reassign mission {} to robot {} by {}", missionId, newRobotId, agentName);
        return Map.of("reassigned", missionId.toString(), "toRobot", newRobotId,
                "reassignedBy", agentName, "at", now.toString());
    }

    /**
     * Batch reassign: list of {missionId, robotId} entries.
     * Returns per-item results (succeeded / error).
     */
    public List<Map<String, Object>> reassignBatch(List<Map<String, Object>> items, String operator) {
        if (items == null) throw new IllegalArgumentException("items wajib ada");
        String agent = safeAgent(operator);
        List<Map<String, Object>> results = new ArrayList<>();
        for (Map<String, Object> item : items) {
            Object idObj = item == null ? null : item.get("missionId");
            Object robot = item == null ? null : item.get("robotId");
            Map<String, Object> r = new LinkedHashMap<>();
            try {
                UUID missionId = idObj instanceof UUID u ? u : UUID.fromString(idObj.toString());
                if (!(robot instanceof String target) || target.isBlank()) {
                    r.put("missionId", missionId);
                    r.put("ok", false);
                    r.put("error", "robotId wajib diisi");
                } else {
                    Map<String, Object> result = reassignMission(missionId, target, agent);
                    r.put("missionId", missionId);
                    r.put("ok", true);
                    r.putAll(result);
                }
            } catch (Exception e) {
                r.put("missionId", idObj);
                r.put("ok", false);
                r.put("error", e.getMessage());
            }
            results.add(r);
        }
        return results;
    }

    // ── internal ──────────────────────────────────────────────────────────────

    private void savePropsToDb(String candidate) {
        // Persist to m_setting for config-sync across frontend sessions.
        // ponytail: saat ini hanya properti polling; tambahkan mapping fields lain ke kolom settings jika perlu.
        Map<String, Object> snapshot = Map.of("baseUrl", candidate, "version", 1);
        db.update("INSERT INTO m_setting (key_, value_, updated_at) VALUES (?, ?::jsonb, ?) " +
                        "ON CONFLICT (key_) DO UPDATE SET value_ = excluded.value_, updated_at = excluded.updated_at",
                "simrs.config", toJson(snapshot), OffsetDateTime.now(ZoneOffset.UTC));
        log.info("Simrs config persisted");
    }

    private static String toJson(Map<String, Object> map) {
        // Inline minimal JSON (no dep added)
        StringBuilder sb = new StringBuilder();
        sb.append('{');
        boolean first = true;
        for (Map.Entry<String, Object> e : map.entrySet()) {
            if (!first) sb.append(',');
            first = false;
            sb.append('"').append(escape(e.getKey())).append('"');
            sb.append(':');
            if (e.getValue() == null) sb.append("null");
            else if (e.getValue() instanceof String s) sb.append('"').append(escape(s)).append('"');
            else sb.append(e.getValue());
        }
        sb.append('}');
        return sb.toString();
    }

    private static String escape(String s) {
        if (s == null) return "";
        return s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n");
    }

    private static String stringFrom(Map<String, Object> map, String key) {
        Object v = map.get(key);
        return v instanceof String s ? s : null;
    }

    private static String safeAgent(String agent) {
        return agent != null ? agent : "admin";
    }
}

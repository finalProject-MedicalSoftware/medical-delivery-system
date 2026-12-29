package id.nevo.monitoring;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** A persisted synchronization intent. A successful POST is not proof of physical delivery. */
@Service
public class SimrsOutboundSyncService {
    private final JdbcTemplate db;
    private final SimrsClientService client;
    private final TransactionTemplate transaction;
    @Value("${nevo.robot.mode:sim}")
    private String robotMode = "sim";

    public SimrsOutboundSyncService(JdbcTemplate db, SimrsClientService client,
                                    PlatformTransactionManager manager) {
        this.db = db;
        this.client = client;
        this.transaction = new TransactionTemplate(manager);
    }

    /** Must be called in the transaction that records the mission transition. */
    public void enqueueMission(UUID missionId, String toStatus, String note, Integer compartmentNo) {
        List<String> codes = db.queryForList(
                "SELECT request_code FROM t_mission_delivery_request WHERE mission_id=? " +
                        "UNION SELECT request_code FROM t_mission WHERE id=? AND request_code IS NOT NULL " +
                        "AND NOT EXISTS (SELECT 1 FROM t_mission_delivery_request WHERE mission_id=?) ORDER BY request_code",
                String.class, missionId, missionId, missionId);
        for (String code : codes) {
            String key = key(missionId, code, toStatus);
            db.update("INSERT INTO t_simrs_outbound_sync(id,mission_id,request_code,to_status,idempotency_key,note,compartment_no,source) " +
                    "SELECT ?,id,?,?,?,?,?,CASE WHEN simulated THEN 'SIMULATED' ELSE 'REAL' END FROM t_mission WHERE id=? " +
                    "ON CONFLICT (mission_id,request_code,to_status) DO NOTHING",
                    UUID.randomUUID(), code, toStatus, key, note, compartmentNo, missionId);
        }
    }

    public static String key(UUID missionId, String requestCode, String toStatus) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(
                    (missionId + ":" + requestCode + ":" + toStatus).getBytes(StandardCharsets.UTF_8));
            return "m:" + HexFormat.of().formatHex(digest).substring(0, 48);
        } catch (Exception ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    @Scheduled(fixedDelay = 5000)
    public void drain() {
        if (!List.of("sim", "real").contains(robotMode) || !client.isWriteLive()) return;
        for (int n = 0; n < 20; n++) {
            Map<String, Object> row = claim();
            if (row == null) return;
            send(row);
        }
    }

    private Map<String, Object> claim() {
        return transaction.execute(status -> {
            List<Map<String, Object>> rows = db.queryForList(
                    "SELECT o.id,o.request_code,o.to_status,o.note,o.compartment_no,o.idempotency_key,o.attempts " +
                    "FROM t_simrs_outbound_sync o JOIN t_mission m ON m.id=o.mission_id WHERE m.simulated=? AND " +
                    "((o.state IN ('PENDING','RETRY_PENDING') AND o.next_attempt_at<=now()) OR " +
                    "(o.state='IN_FLIGHT' AND o.lease_until<now())) " +
                    "AND NOT EXISTS (SELECT 1 FROM t_simrs_outbound_sync prior WHERE " +
                    "prior.request_code=o.request_code AND EXISTS (SELECT 1 FROM t_mission pm WHERE pm.id=prior.mission_id AND pm.simulated=m.simulated) AND prior.sequence_no<o.sequence_no AND prior.state<>'SUCCEEDED') " +
                    "ORDER BY o.sequence_no LIMIT 1 FOR UPDATE OF o SKIP LOCKED", "sim".equals(robotMode));
            if (rows.isEmpty()) return null;
            Map<String, Object> row = new LinkedHashMap<>(rows.get(0));
            UUID owner = UUID.randomUUID();
            db.update("UPDATE t_simrs_outbound_sync SET state='IN_FLIGHT',lease_owner=?," +
                    "lease_until=now()+interval '5 minutes',attempts=attempts+1,updated_at=now() WHERE id=?",
                    owner, row.get("id"));
            row.put("lease_owner", owner);
            return row;
        });
    }

    private void send(Map<String, Object> row) {
        if (remoteAlreadyApplied(row)) {
            finish(row, "SUCCEEDED", 200, "CONFIRMED_BY_SIMRS_READ");
            return;
        }
        try {
            Map<String, Object> result = client.postDeliveryStatusOnce((String) row.get("request_code"),
                    (String) row.get("to_status"), (String) row.get("note"),
                    (Integer) row.get("compartment_no"), (String) row.get("idempotency_key"));
            if (!Boolean.TRUE.equals(result.get("success")) || Boolean.TRUE.equals(result.get("simulated")))
                throw new IllegalStateException("SIMRS_WRITE_NOT_CONFIRMED");
            finish(row, "SUCCEEDED", (Integer) result.get("httpStatus"), null);
        } catch (SimrsClientService.SimrsWriteRejectedException ex) {
            int http = ex.statusCode();
            if (http == 429 || (http >= 500 && http <= 599)) {
                retryLater(row, http);
            } else if ((http == 422 || http == 409) && remoteAlreadyApplied(row)) {
                finish(row, "SUCCEEDED", http, "CONFIRMED_BY_SIMRS_READ");
            } else {
                finish(row, "NEEDS_RECONCILIATION", http, "SIMRS_HTTP_REJECTED");
            }
        } catch (RuntimeException ex) {
            retryLater(row, null);
        }
    }

    private boolean remoteAlreadyApplied(Map<String, Object> row) {
        try {
            var remote = client.readDeliveryStatus((String) row.get("request_code"));
            String requested = ((String) row.get("to_status")).replaceFirst("^MOCK_", "");
            if ("ARRIVED_AT_ROOM".equals(requested) && row.get("compartment_no") instanceof Integer compartment
                    && (!remote.path("compartmentNo").isIntegralNumber()
                    || remote.path("compartmentNo").intValue() != compartment)) return false;
            return provesStatus(requested, remote.path("status").asText());
        } catch (RuntimeException ex) {
            return false;
        }
    }

    static boolean provesStatus(String requested, String observed) {
        if (requested.equals(observed)) return true;
        return switch (requested) {
            case "PENDING_INTEGRATION" -> List.of("IN_TRANSIT", "ARRIVED_AT_ROOM", "NOT_COLLECTED").contains(observed);
            case "IN_TRANSIT" -> List.of("ARRIVED_AT_ROOM", "NOT_COLLECTED").contains(observed);
            case "ARRIVED_AT_ROOM" -> "NOT_COLLECTED".equals(observed);
            default -> false;
        };
    }

    private void finish(Map<String, Object> row, String state, Integer http, String reason) {
        transaction.executeWithoutResult(tx -> db.update(
                "UPDATE t_simrs_outbound_sync SET state=?,last_http_status=?,last_error_code=?," +
                "lease_owner=NULL,lease_until=NULL,updated_at=now() WHERE id=? AND lease_owner=?",
                state, http, reason, row.get("id"), row.get("lease_owner")));
    }

    private void retryLater(Map<String, Object> row, Integer http) {
        int attempts = ((Number) row.get("attempts")).intValue() + 1;
        if (attempts >= 8) {
            finish(row, "NEEDS_RECONCILIATION", http, "RETRY_EXHAUSTED");
            return;
        }
        int delaySeconds = Math.min(3600, 30 * (1 << Math.min(attempts - 1, 6)));
        transaction.executeWithoutResult(tx -> db.update(
                "UPDATE t_simrs_outbound_sync SET state='RETRY_PENDING',next_attempt_at=now()+(? * interval '1 second')," +
                "last_http_status=?,last_error_code='TRANSIENT_FAILURE',lease_owner=NULL,lease_until=NULL,updated_at=now() " +
                "WHERE id=? AND lease_owner=?", delaySeconds, http, row.get("id"), row.get("lease_owner")));
    }

    public List<Map<String, Object>> list(int limit) {
        return db.queryForList("SELECT id,mission_id,request_code,to_status,source,state,attempts,next_attempt_at," +
                "last_http_status,last_error_code,created_at,updated_at FROM t_simrs_outbound_sync " +
                "ORDER BY created_at DESC,id DESC LIMIT ?", Math.max(1, Math.min(limit, 200)));
    }

    public boolean retry(UUID id, String actor) {
        return Boolean.TRUE.equals(transaction.execute(tx -> {
            int changed = db.update("UPDATE t_simrs_outbound_sync SET state='RETRY_PENDING',attempts=0," +
                    "next_attempt_at=now(),lease_owner=NULL,lease_until=NULL,updated_at=now() " +
                    "WHERE id=? AND state='NEEDS_RECONCILIATION'", id);
            if (changed == 1) db.update("INSERT INTO h_simrs_sync_action(sync_id,actor,action) VALUES (?,?,'MANUAL_RETRY')",
                    id, actor);
            return changed == 1;
        }));
    }
}

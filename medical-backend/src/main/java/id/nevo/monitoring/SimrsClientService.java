package id.nevo.monitoring;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import jakarta.annotation.PostConstruct;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.context.annotation.DependsOn;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.io.InputStream;
import java.time.Duration;
import java.time.Clock;
import java.time.Instant;
import java.util.*;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/** Single server-to-server adapter for the FINAL HTTP SIMRS contract. */
@Service
@DependsOn("simrsAdminService")
public class SimrsClientService {
    private static final Logger log = LoggerFactory.getLogger(SimrsClientService.class);
    private static final String TOKEN_HEADER = "x-monitoring-token";
    private static final String MAPPING = "/api/v1/monitoring/mapping";
    private static final String SNAPSHOT = "/api/v1/monitoring/snapshot";
    private static final String ACTIVE = "/api/v1/monitoring/active-deliveries";
    private static final String PATIENT = "/api/v1/monitoring/patient/";
    private static final String PATIENTS = "/api/v1/monitoring/patients";
    private static final String DELIVERY_STATUS = "/api/v1/monitoring/delivery-status";
    private static final Set<String> MONITORING_STATUSES = Set.of(
            "DELIVERY_REQUESTED", "PENDING_INTEGRATION", "IN_TRANSIT", "ARRIVED_AT_ROOM", "TABLET_CONFIRMED", "NOT_COLLECTED", "CANCELLED");

    private final SimrsProperties properties;
    private final JdbcTemplate db;
    private final TransactionTemplate transactions;
    private final HttpClient httpClient;
    private final SimrsDestinationPolicy destinationPolicy;
    private final ObjectMapper json = new ObjectMapper();
    private final ObjectMapper yaml = new ObjectMapper(new YAMLFactory());
    private Clock clock = Clock.systemUTC();
    private volatile Instant lastSyncTime;
    private volatile String lastSyncStatus = "NOT_SYNCED";
    private volatile String cachedMappingYaml;
    private volatile Instant lastSnapshotCursor;
    private volatile List<Map<String, Object>> cachedActiveDeliveries = List.of();
    private volatile Instant mappingSuccessAt;
    private volatile Instant snapshotSuccessAt;
    private volatile Instant deliveriesSuccessAt;
    private volatile String mappingSourceId;
    private volatile String snapshotSourceId;
    private volatile String deliveriesSourceId;
    private volatile boolean deliveriesComplete;
    private volatile long configurationGeneration;

    @Autowired
    public SimrsClientService(SimrsProperties properties, JdbcTemplate db, SimrsDestinationPolicy destinationPolicy,
                              PlatformTransactionManager transactionManager) {
        this.properties = properties;
        this.db = db;
        this.transactions = new TransactionTemplate(transactionManager);
        this.destinationPolicy = destinationPolicy;
        properties.captureBootstrapBaseUrl();
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofMillis(Math.max(1, properties.getConnectTimeoutMs())))
                // HTTP/1.1 eksplisit: server SIMRS (Node/Next.js dev) menutup koneksi
                // bila HttpClient mencoba upgrade h2c ("header parser received no bytes").
                .version(HttpClient.Version.HTTP_1_1)
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
    }

    // Used only by focused unit tests; production wiring uses SimrsProperties.
    SimrsClientService(String baseUrl, String token, boolean enabled, boolean writeEnabled, int pollInterval) {
        this.properties = new SimrsProperties();
        this.properties.setBaseUrl(baseUrl);
        this.properties.setMonitoringToken(token);
        this.properties.setEnabled(enabled);
        this.properties.setWriteEnabled(writeEnabled);
        this.properties.setPollIntervalSeconds(pollInterval);
        this.properties.setAllowedHosts("localhost,mock.invalid");
        this.properties.setAllowPrivateNetworks(true);
        this.properties.captureBootstrapBaseUrl();
        this.db = null;
        this.transactions = null;
        this.destinationPolicy = new SimrsDestinationPolicy(this.properties);
        this.httpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).version(HttpClient.Version.HTTP_1_1).followRedirects(HttpClient.Redirect.NEVER).build();
    }

    @PostConstruct
    public void syncAtStartup() { pollAll(); }

    @Scheduled(fixedDelayString = "${nevo.simrs.poll-interval-millis:30000}", initialDelayString = "${nevo.simrs.poll-interval-millis:30000}")
    public void pollMapping() { pollAll(); }

    /** One non-overlapping poll cycle for all FINAL HTTP read endpoints. */
    public synchronized void pollAll() {
        if (!properties.isConfigured()) {
            lastSyncStatus = properties.isEnabled() ? "MISCONFIGURED" : "DISABLED";
            saveState(lastSyncStatus, null, "SIMRS belum dikonfigurasi");
            return;
        }
        String failure = null;
        Integer httpStatus = null;
        boolean mappingOk = false;
        boolean snapshotOk = false;
        boolean deliveriesOk = false;
        try {
            String body = getText(MAPPING, "application/yaml");
            JsonNode root = yaml.readTree(body);
            validateLiveMapping(root);
            if (db != null) upsertLiveDirectory(root);
            cachedMappingYaml = body;
            mappingSuccessAt = Instant.now();
            mappingSourceId = sourceId();
            mappingOk = true;
        } catch (HttpStatusException ex) {
            failure = classify(ex.statusCode); httpStatus = ex.statusCode;
            log.warn("SIMRS mapping poll failed with HTTP {}", ex.statusCode);
        } catch (Exception ex) {
            failure = "DISCONNECTED";
            log.warn("SIMRS mapping poll failed: {}", safeMessage(ex));
        }
        try {
            String since = lastSnapshotCursor == null ? null : lastSnapshotCursor.toString();
            JsonNode snapshot = readCompleteSnapshot(since);
            validateSnapshot(snapshot);
            saveSnapshot(snapshot);
            lastSnapshotCursor = Instant.parse(snapshot.path("generatedAt").asText());
            snapshotSuccessAt = Instant.now();
            snapshotSourceId = sourceId();
            snapshotOk = true;
        } catch (HttpStatusException ex) {
            if (failure == null || "DISCONNECTED".equals(failure)) failure = classify(ex.statusCode);
            httpStatus = ex.statusCode;
            log.warn("SIMRS snapshot poll failed with HTTP {}", ex.statusCode);
        } catch (Exception ex) {
            if (failure == null) failure = "DISCONNECTED";
            log.warn("SIMRS snapshot poll failed: {}", safeMessage(ex));
        }
        try {
            List<Map<String, Object>> deliveries = readAllActiveDeliveries();
            saveActiveDeliveries(deliveries);
            deliveriesSuccessAt = Instant.now();
            deliveriesSourceId = sourceId();
            deliveriesComplete = true;
            deliveriesOk = true;
        } catch (HttpStatusException ex) {
            if (failure == null || "DISCONNECTED".equals(failure)) failure = classify(ex.statusCode);
            httpStatus = ex.statusCode;
            log.warn("SIMRS active deliveries poll failed with HTTP {}", ex.statusCode);
        } catch (Exception ex) {
            if (failure == null) failure = "DISCONNECTED";
            log.warn("SIMRS active deliveries poll failed: {}", safeMessage(ex));
        }
        if (mappingOk || snapshotOk || deliveriesOk) {
            if (failure == null) lastSyncTime = Instant.now();
            lastSyncStatus = "AUTH_ERROR".equals(failure) ? "AUTH_ERROR" : (failure == null ? "CONNECTED" : "STALE");
            saveState(lastSyncStatus, httpStatus, failure == null ? null : "Sebagian data SIMRS gagal diambil");
        } else {
            lastSyncStatus = "AUTH_ERROR".equals(failure) ? "AUTH_ERROR"
                    : ((cachedMappingYaml != null || !cachedActiveDeliveries.isEmpty()) ? "STALE" : (failure == null ? "DISCONNECTED" : failure));
            saveState(lastSyncStatus, httpStatus, "Tidak ada endpoint SIMRS yang berhasil diambil");
        }
    }

    public synchronized Map<String, Object> syncMapping() {
        if (!properties.isConfigured()) {
            lastSyncStatus = properties.isEnabled() ? "MISCONFIGURED" : "DISABLED";
            saveState(lastSyncStatus, null, "SIMRS belum dikonfigurasi");
            return Map.of("status", lastSyncStatus, "source", "NONE");
        }
        try {
            String body = getText(MAPPING, "application/yaml");
            JsonNode root = yaml.readTree(body);
            validateLiveMapping(root);
            if (db != null) upsertLiveDirectory(root);
            cachedMappingYaml = body;
            mappingSuccessAt = Instant.now();
            lastSyncTime = Instant.now();
            mappingSourceId = sourceId();
            lastSyncStatus = "CONNECTED";
            saveState(lastSyncStatus, 200, null);
            return Map.of("status", "CONNECTED", "source", "SIMRS_LIVE", "lastSyncTime", lastSyncTime.toString(), "wards", root.path("wards").size(), "rooms", countRooms(root));
        } catch (HttpStatusException ex) {
            lastSyncStatus = ex.statusCode == 401 || ex.statusCode == 403 ? "AUTH_ERROR" : "DISCONNECTED";
            saveState(lastSyncStatus, ex.statusCode, "SIMRS mengembalikan HTTP " + ex.statusCode);
            log.warn("SIMRS mapping sync failed with HTTP {}", ex.statusCode);
            return Map.of("status", lastSyncStatus, "source", cachedMappingYaml == null ? "NONE" : "CACHED");
        } catch (Exception ex) {
            lastSyncStatus = "DISCONNECTED";
            saveState(lastSyncStatus, null, "SIMRS mapping tidak dapat diambil");
            log.warn("SIMRS mapping sync failed: {}", safeMessage(ex));
            return Map.of("status", "DISCONNECTED", "source", cachedMappingYaml == null ? "NONE" : "CACHED");
        }
    }

    private String classify(int status) { return status == 401 || status == 403 ? "AUTH_ERROR" : "DISCONNECTED"; }

    /** Read-only contract check for a candidate URL. Does not mutate active configuration. */
    public Map<String, Object> testConnection(String candidateBaseUrl) {
        URI candidate = destinationPolicy.validate(candidateBaseUrl);
        try {
            SimrsResponse response = sendTo(candidate, "GET", MAPPING, null, "application/yaml");
            if (response.statusCode() == 401 || response.statusCode() == 403) throw new IllegalStateException("Token SIMRS ditolak");
            if (response.statusCode() >= 300) throw new IllegalStateException("SIMRS mengembalikan HTTP " + response.statusCode());
            JsonNode root = yaml.readTree(response.body());
            validateLiveMapping(root);
            return Map.of("status", "CONNECTED", "checkedAt", Instant.now().toString());
        } catch (IllegalArgumentException ex) {
            throw new IllegalStateException("Respons SIMRS tidak sesuai kontrak");
        } catch (IllegalStateException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new IllegalStateException("SIMRS tidak dapat dihubungi");
        }
    }

    public synchronized void configurationChanged() {
        configurationGeneration++;
        lastSnapshotCursor = null;
        deliveriesComplete = false;
        lastSyncStatus = "NOT_SYNCED";
        lastSyncTime = null;
        pollAll();
    }

    private void validateSnapshot(JsonNode root) {
        if (!root.isObject() || !root.path("patients").isArray() || !root.path("deliveries").isArray() || !root.path("rooms").isArray()) {
            throw new IllegalArgumentException("Snapshot SIMRS tidak sesuai kontrak");
        }
        try { Instant.parse(root.path("generatedAt").asText()); }
        catch (Exception ex) { throw new IllegalArgumentException("Timestamp snapshot SIMRS tidak valid"); }
    }

    private JsonNode readCompleteSnapshot(String since) {
        com.fasterxml.jackson.databind.node.ObjectNode combined = json.createObjectNode();
        com.fasterxml.jackson.databind.node.ArrayNode patients = combined.putArray("patients");
        com.fasterxml.jackson.databind.node.ArrayNode deliveries = combined.putArray("deliveries");
        Set<String> cursors = new HashSet<>();
        Set<String> patientIds = new HashSet<>();
        Set<String> deliveryIds = new HashSet<>();
        String cursor = null;
        String generatedAt = null;
        for (int page = 0; page < 1000; page++) {
            String path = SNAPSHOT + "?limit=200" + (cursor == null ?
                    "&since=" + URLEncoder.encode(since == null ? Instant.EPOCH.toString() : since, StandardCharsets.UTF_8) :
                    "&cursor=" + URLEncoder.encode(cursor, StandardCharsets.UTF_8));
            JsonNode body = getJson(path);
            validateSnapshot(body);
            String watermark = body.path("generatedAt").asText();
            if (generatedAt != null && !generatedAt.equals(watermark))
                throw new IllegalStateException("Watermark snapshot berubah antarhalaman");
            generatedAt = watermark;
            for (JsonNode item : body.path("patients")) {
                String id = item.path("id").asText("");
                if (id.isBlank() || !patientIds.add(id)) throw new IllegalStateException("Pasien snapshot duplikat/tanpa ID");
                patients.add(item);
            }
            for (JsonNode item : body.path("deliveries")) {
                String id = item.path("id").asText("");
                if (id.isBlank() || !deliveryIds.add(id)) throw new IllegalStateException("Delivery snapshot duplikat/tanpa ID");
                deliveries.add(item);
            }
            combined.set("rooms", body.path("rooms"));
            JsonNode next = body.path("nextCursor");
            if (next.isMissingNode()) {
                if (body.path("patients").size() == 200 || body.path("deliveries").size() == 200)
                    throw new IllegalStateException("Snapshot legacy belum lengkap");
                combined.put("generatedAt", generatedAt);
                return combined;
            }
            if (next.isNull()) {
                if (body.has("complete") && !body.path("complete").asBoolean(false))
                    throw new IllegalStateException("Snapshot belum lengkap");
                combined.put("generatedAt", generatedAt);
                return combined;
            }
            if (!next.isTextual() || next.asText().isBlank() || !cursors.add(next.asText()))
                throw new IllegalStateException("Cursor snapshot tidak valid");
            cursor = next.asText();
        }
        throw new IllegalStateException("Snapshot melebihi batas halaman aman");
    }

    private List<Map<String, Object>> parseDeliveries(JsonNode root) {
        JsonNode items = root.isArray() ? root : root.path("deliveries");
        if (!items.isArray()) throw new IllegalArgumentException("Active deliveries SIMRS tidak sesuai kontrak");
        List<Map<String, Object>> result = new ArrayList<>();
        for (JsonNode item : items) {
            Map<String, Object> delivery = new LinkedHashMap<>(json.convertValue(item, Map.class));
            JsonNode patient = item.path("patient");
            if (patient.isObject()) {
                copyIfPresent(delivery, "patientName", patient, "fullName");
                copyIfPresent(delivery, "patientMrn", patient, "mrn");
                copyIfPresent(delivery, "roomName", patient, "roomName");
            }
            if (!delivery.containsKey("roomName")) copyIfPresent(delivery, "roomName", item, "roomName");
            String medicineName = firstText(item, "medicineName", "medicine.name");
            if (medicineName == null) medicineName = firstText(item.path("prescription"), "medicineName", "medicine.name");
            if (medicineName == null) medicineName = firstArrayItemText(item.path("prescription").path("items"), "medicine.name", "name");
            if (medicineName == null) medicineName = firstArrayItemText(item.path("items"), "medicine.name", "name");
            if (medicineName != null) delivery.put("medicineName", medicineName);
            result.add(delivery);
        }
        return result;
    }

    /** Fetch every keyset page before replacing the atomic delivery cache. */
    private List<Map<String, Object>> readAllActiveDeliveries() {
        List<Map<String, Object>> all = new ArrayList<>();
        Set<String> cursors = new HashSet<>();
        String cursor = null;
        for (int page = 0; page < 1000; page++) {
            String path = ACTIVE + "?limit=200" + (cursor == null ? "" :
                    "&cursor=" + URLEncoder.encode(cursor, StandardCharsets.UTF_8));
            JsonNode body = getJson(path);
            List<Map<String, Object>> items = parseDeliveries(body);
            all.addAll(items);
            JsonNode next = body.path("nextCursor");
            if (next.isMissingNode()) {
                // A legacy endpoint cannot prove completeness when a page fills the limit.
                if (items.size() == 200) throw new IllegalStateException("Active deliveries belum lengkap");
                return all;
            }
            if (next.isNull()) {
                if (body.has("complete") && !body.path("complete").asBoolean(false))
                    throw new IllegalStateException("Active deliveries belum lengkap");
                return all;
            }
            if (!next.isTextual() || next.asText().isBlank() || !cursors.add(next.asText()) || items.isEmpty())
                throw new IllegalStateException("Cursor active deliveries tidak valid");
            cursor = next.asText();
        }
        throw new IllegalStateException("Active deliveries melebihi batas halaman aman");
    }

    private static void copyIfPresent(Map<String, Object> target, String key, JsonNode source, String field) {
        if (!target.containsKey(key) && source.path(field).isValueNode() && !source.path(field).asText().isBlank()) {
            target.put(key, source.path(field).asText());
        }
    }

    private static String firstText(JsonNode source, String... paths) {
        for (String path : paths) {
            JsonNode value = source;
            for (String part : path.split("\\.")) value = value.path(part);
            if (value.isValueNode() && !value.asText().isBlank()) return value.asText();
        }
        return null;
    }

    private static String firstArrayItemText(JsonNode items, String... paths) {
        if (!items.isArray()) return null;
        for (JsonNode item : items) {
            String value = firstText(item, paths);
            if (value != null) return value;
        }
        return null;
    }

    private void saveSnapshot(JsonNode snapshot) {
        if (db != null) transactions.executeWithoutResult(ignored -> db.update("INSERT INTO t_simrs_snapshot_cache(id,payload,last_seen_at) VALUES(true,CAST(? AS jsonb),now()) ON CONFLICT(id) DO UPDATE SET payload=excluded.payload,last_seen_at=excluded.last_seen_at", snapshot.toString()));
    }

    private void saveActiveDeliveries(List<Map<String, Object>> deliveries) throws Exception {
        Set<String> seen = new HashSet<>();
        for (Map<String, Object> delivery : deliveries) {
            String code = Objects.toString(delivery.get("requestCode"), "");
            if (code.isBlank() || !seen.add(code)) throw new IllegalArgumentException("requestCode active delivery kosong/duplikat");
        }
        if (db == null) { cachedActiveDeliveries = List.copyOf(deliveries); return; }
        Map<String, String> serialized = new LinkedHashMap<>();
        for (Map<String, Object> delivery : deliveries) {
            String code = Objects.toString(delivery.get("requestCode"), "");
            serialized.put(code, json.writeValueAsString(delivery));
        }
        transactions.executeWithoutResult(ignored -> {
            for (Map.Entry<String, String> entry : serialized.entrySet())
                db.update("INSERT INTO t_simrs_active_delivery_cache(request_code,payload,last_seen_at) VALUES(?,CAST(? AS jsonb),now()) ON CONFLICT(request_code) DO UPDATE SET payload=excluded.payload,last_seen_at=excluded.last_seen_at", entry.getKey(), entry.getValue());
            if (seen.isEmpty()) db.update("DELETE FROM t_simrs_active_delivery_cache");
            else db.update("DELETE FROM t_simrs_active_delivery_cache WHERE request_code NOT IN (" + String.join(",", Collections.nCopies(seen.size(), "?")) + ")", seen.toArray());
        });
        cachedActiveDeliveries = List.copyOf(deliveries);
    }

    private void validateLiveMapping(JsonNode root) {
        if (root.path("version").asInt() != 1 || !root.path("wards").isArray()) throw new IllegalArgumentException("Mapping SIMRS tidak sesuai kontrak YAML");
        Set<String> codes = new HashSet<>();
        for (JsonNode ward : root.path("wards")) {
            if (ward.path("code").asText().isBlank() || !ward.path("rooms").isArray() || !ward.path("floor").canConvertToInt()) throw new IllegalArgumentException("Ward SIMRS tidak valid");
            for (JsonNode room : ward.path("rooms")) if (room.path("roomCode").asText().isBlank() || !codes.add(room.path("roomCode").asText())) throw new IllegalArgumentException("roomCode SIMRS kosong atau duplikat");
        }
        if (codes.isEmpty()) throw new IllegalArgumentException("Mapping SIMRS tidak memiliki ruangan");
    }

    private int countRooms(JsonNode root) { int count = 0; for (JsonNode ward : root.path("wards")) count += ward.path("rooms").size(); return count; }

    void setClockForTest(Clock clock) { this.clock = Objects.requireNonNull(clock); }

    boolean isFresh(Instant successAt) {
        if (successAt == null) return false;
        long ttl = properties.getStaleTtlSeconds() > 0 ? properties.getStaleTtlSeconds()
                : Math.max(1L, properties.getPollIntervalMillis() / 1000L) * 2;
        return !clock.instant().isAfter(successAt.plusSeconds(ttl));
    }

    private void upsertLiveDirectory(JsonNode root) {
        transactions.executeWithoutResult(ignored -> persistLiveDirectory(root));
    }

    private void persistLiveDirectory(JsonNode root) {
        Set<String> seen = new HashSet<>();
        for (JsonNode ward : root.path("wards")) for (JsonNode room : ward.path("rooms")) {
            String code = room.path("roomCode").asText(); seen.add(code);
            db.update("INSERT INTO m_simrs_room_directory(room_code,room_name,ward_code,ward_name,floor,beds,last_seen_at,available) VALUES (?,?,?,?,?,CAST(? AS jsonb),now(),true) ON CONFLICT(room_code) DO UPDATE SET room_name=excluded.room_name,ward_code=excluded.ward_code,ward_name=excluded.ward_name,floor=excluded.floor,beds=excluded.beds,last_seen_at=now(),available=true", code, room.path("name").asText(), ward.path("code").asText(), ward.path("name").asText(), ward.path("floor").asInt(), room.path("beds").toString());
        }
        String placeholders = String.join(",", Collections.nCopies(seen.size(), "?"));
        db.update("UPDATE m_simrs_room_directory SET available=false WHERE room_code NOT IN (" + placeholders + ")", seen.toArray());
    }

    private void saveState(String status, Integer httpStatus, String error) {
        if (db == null) return;
        db.update("INSERT INTO m_simrs_integration_state(id,status,source,last_success_at,last_attempt_at,last_http_status,last_error,mapping_hash) VALUES(true,?,?,CASE WHEN ?='CONNECTED' THEN now() ELSE NULL END,now(),?,?,?) ON CONFLICT(id) DO UPDATE SET status=excluded.status,source=excluded.source,last_success_at=COALESCE(excluded.last_success_at,m_simrs_integration_state.last_success_at),last_attempt_at=excluded.last_attempt_at,last_http_status=excluded.last_http_status,last_error=excluded.last_error,mapping_hash=COALESCE(excluded.mapping_hash,m_simrs_integration_state.mapping_hash)", status, "SIMRS", status, httpStatus, error, cachedMappingYaml == null ? null : sha256(cachedMappingYaml));
    }

    private String sha256(String value) { try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8))); } catch (Exception e) { return null; } }

    public List<Map<String, Object>> getLiveRooms() {
        if (db == null) return List.of();
        String source = isFresh(mappingSuccessAt) ? "SIMRS Live" : "Cached / Stale";
        List<Map<String, Object>> rooms = db.query("SELECT r.room_code,r.room_name,r.ward_code,r.ward_name,r.floor,r.beds,r.last_seen_at," +
                "(SELECT count(*) FROM m_waypoint w JOIN m_mapping_import m ON m.id=w.map_id AND m.kind='ROS' AND m.active=true WHERE w.room_code=r.room_code AND w.enabled=true) AS waypoint_count " +
                "FROM m_simrs_room_directory r WHERE r.available=true ORDER BY r.ward_code,r.room_code", (rs, n) -> {
            Map<String, Object> row = new LinkedHashMap<>(); row.put("roomCode", rs.getString("room_code")); row.put("name", rs.getString("room_name")); row.put("wardCode", rs.getString("ward_code")); row.put("wardName", rs.getString("ward_name")); row.put("floor", rs.getInt("floor")); row.put("beds", parseJsonArray(rs.getString("beds"))); row.put("lastSeenAt", rs.getTimestamp("last_seen_at")); row.put("waypointCount", rs.getInt("waypoint_count")); row.put("availableInSimrs", true); row.put("source", source); return row;
        });
        for (Map<String, Object> row : rooms) {
            int waypointCount = ((Number) row.get("waypointCount")).intValue();
            row.put("waypointStatus", waypointCount == 0 ? "Belum dipetakan" : "Terpetakan");
        }
        rooms.addAll(db.query("SELECT DISTINCT w.room_code,w.name FROM m_waypoint w JOIN m_mapping_import m ON m.id=w.map_id AND m.kind='ROS' AND m.active=true WHERE NOT EXISTS (SELECT 1 FROM m_simrs_room_directory r WHERE r.room_code=w.room_code AND r.available=true)", (rs, n) -> {
            Map<String, Object> row = new LinkedHashMap<>(); row.put("roomCode", rs.getString("room_code")); row.put("name", rs.getString("name")); row.put("wardCode", null); row.put("wardName", null); row.put("floor", null); row.put("availableInSimrs", false); row.put("source", "Local waypoint"); row.put("waypointStatus", "Perlu rekonsiliasi"); row.put("navigable", false); return row;
        }));
        return rooms;
    }

    private List<?> parseJsonArray(String raw) {
        try {
            JsonNode node = json.readTree(raw);
            return node != null && node.isArray() ? json.convertValue(node, List.class) : List.of();
        } catch (Exception ex) {
            log.warn("Beds SIMRS tidak dapat dibaca dari cache: {}", safeMessage(ex));
            return List.of();
        }
    }

    /** write live = tulis diaktifkan DAN SIMRS terkonfigurasi (URL + token valid). Dipakai robot sebelum push. */
    public boolean isWriteLive() { return properties.isWriteLive(); }

    public Map<String, Object> getConnectionStatus() {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("enabled", properties.isEnabled());
        result.put("writeEnabled", properties.isWriteEnabled());
        result.put("tokenConfigured", !blank(properties.getMonitoringToken()));
        result.put("host", safeHost(properties.getBaseUrl()));
        result.put("lastSyncTime", lastSyncTime == null ? null : lastSyncTime.toString());
        result.put("lastSyncStatus", lastSyncStatus);
        result.put("mappingFreshness", isFresh(mappingSuccessAt) ? "FRESH" : mappingSuccessAt == null ? "UNKNOWN" : "STALE");
        result.put("snapshotFreshness", isFresh(snapshotSuccessAt) ? "FRESH" : snapshotSuccessAt == null ? "UNKNOWN" : "STALE");
        result.put("deliveriesFreshness", isFresh(deliveriesSuccessAt) ? "FRESH" : deliveriesSuccessAt == null ? "UNKNOWN" : "STALE");
        result.put("deliveriesComplete", deliveriesComplete && Objects.equals(deliveriesSourceId, sourceId()));
        result.put("sourceId", sourceId());

        if (!properties.isEnabled()) {
            result.put("mode", "OFFLINE");
            result.put("code", "DISABLED");
            result.put("message", "Integrasi SIMRS dinonaktifkan melalui konfigurasi backend.");
            return result;
        }
        if (!properties.isConfigured()) {
            result.put("mode", "MISCONFIGURED");
            result.put("code", "INVALID_CONFIGURATION");
            result.put("message", "SIMRS_ENABLED=true memerlukan URL HTTPS dan token backend yang valid.");
            return result;
        }
        String status = lastSyncStatus;
        result.put("lastSyncTime", lastSyncTime == null ? null : lastSyncTime.toString());
        result.put("lastSyncStatus", lastSyncStatus);
        boolean allFresh = isFresh(mappingSuccessAt) && isFresh(snapshotSuccessAt) && isFresh(deliveriesSuccessAt) &&
                Objects.equals(mappingSourceId, sourceId()) && Objects.equals(snapshotSourceId, sourceId()) &&
                Objects.equals(deliveriesSourceId, sourceId()) && deliveriesComplete;
        result.put("source", allFresh && "CONNECTED".equals(status) ? "SIMRS_LIVE" : (cachedMappingYaml == null ? "NONE" : "CACHED"));
        result.put("mode", allFresh && "CONNECTED".equals(status) ? "LIVE_READ_ONLY" : "CONNECTED".equals(status) ? "STALE" : status);
        result.put("code", "CONNECTED".equals(status) && !allFresh ? "STALE" : status);
        if (!"CONNECTED".equals(status) || !allFresh) result.put("message", status.equals("AUTH_ERROR") ? "Token SIMRS ditolak oleh endpoint." : "SIMRS belum sepenuhnya tersinkron; cache dipertahankan.");
        return result;
    }

    public String getMappingYaml() {
        if (!properties.isConfigured()) return null;
        if (cachedMappingYaml == null) throw new IllegalStateException("SIMRS mapping belum tersedia di cache");
        return cachedMappingYaml;
    }

    public JsonNode getSnapshot(String since, int limit) {
        String query = "?limit=" + Math.min(limit, 200);
        if (since != null && !since.isBlank()) query = "?since=" + URLEncoder.encode(since, StandardCharsets.UTF_8) + "&limit=" + Math.min(limit, 200);
        return getJson(SNAPSHOT + query);
    }
    public JsonNode getPatient(String mrn) { return getJson(PATIENT + URLEncoder.encode(mrn, StandardCharsets.UTF_8)); }
    /** Signed SIMRS wristband integrity/placement only; not physical delivery evidence. */
    public JsonNode verifyWristband(String mrn, String scanUrl) {
        try {
            String body = json.writeValueAsString(Map.of("mrn", mrn, "scanUrl", scanUrl));
            return json.readTree(request("POST", "/api/v1/monitoring/verify-wristband", body, "application/json").body());
        } catch (HttpStatusException ex) {
            if (ex.statusCode == 403 || ex.statusCode == 409) return json.createObjectNode().put("valid", false);
            throw new IllegalStateException("Verifikasi gelang SIMRS tidak tersedia", ex);
        } catch (Exception ex) { throw new IllegalStateException("Verifikasi gelang SIMRS tidak tersedia", ex); }
    }
    public JsonNode getPatients(String query, String cursor, int limit) {
        StringBuilder path = new StringBuilder(PATIENTS).append("?deliveryReady=true&limit=").append(Math.max(1, Math.min(limit, 100)));
        if (query != null && !query.isBlank()) path.append("&query=").append(URLEncoder.encode(query.trim(), StandardCharsets.UTF_8));
        if (cursor != null && !cursor.isBlank()) path.append("&cursor=").append(URLEncoder.encode(cursor.trim(), StandardCharsets.UTF_8));
        JsonNode response = getJson(path.toString());
        JsonNode patients = response.path("patients");
        if (!patients.isArray()) throw new IllegalStateException("Daftar pasien SIMRS tidak sesuai kontrak");
        for (JsonNode patient : patients) {
            // Hanya pasien dengan pengantaran yang sudah dikirim ke robot (menular, atau tidak menular
            // dengan alasan dari petugas). SIMRS yang menentukan; backend memverifikasi bentuknya.
            JsonNode flag = patient.get("robotEligible");
            if (flag == null || !flag.isBoolean() || !flag.asBoolean()) {
                throw new IllegalStateException("Kelayakan pengantaran robot SIMRS tidak dapat diverifikasi");
            }
        }
        return response;
    }

    public List<Map<String, Object>> getActiveDeliveries() {
        if (!deliveriesComplete || !Objects.equals(deliveriesSourceId, sourceId())) return List.of();
        if (db == null) return cachedActiveDeliveries;
        return db.query("SELECT payload::text FROM t_simrs_active_delivery_cache ORDER BY last_seen_at DESC", (rs, n) -> {
            try { return json.convertValue(json.readTree(rs.getString(1)), Map.class); }
            catch (Exception ex) { return Map.<String,Object>of(); }
        });
    }

    public Map<String, Object> postDeliveryStatus(String requestCode, String toStatus, String note, Integer compartmentNo, String idempotencyKey) {
        validateStatusRequest(requestCode, toStatus, compartmentNo, idempotencyKey);
        if (!properties.isWriteEnabled()) return Map.of("success", true, "simulated", true, "duplicate", false, "requestCode", requestCode, "toStatus", toStatus, "message", "SIMRS_WRITE_ENABLED=false; tidak ada POST ke SIMRS.");
        if (!properties.isConfigured()) throw new IllegalStateException("SIMRS belum dikonfigurasi; POST ditolak.");
        return sendDeliveryStatusWithRetry(requestCode, toStatus, note, compartmentNo, idempotencyKey);
    }

    public JsonNode readDeliveryStatus(String requestCode) {
        JsonNode result = getJson(DELIVERY_STATUS + "?requestCode=" + URLEncoder.encode(requestCode, StandardCharsets.UTF_8));
        if (!requestCode.equals(result.path("requestCode").asText()) || !result.path("status").isTextual())
            throw new IllegalStateException("Status SIMRS tidak dapat dikorelasikan");
        return result;
    }

    public Map<String, Object> postDeliveryStatusOnce(String requestCode, String toStatus, String note,
                                                       Integer compartmentNo, String key) {
        validateStatusRequest(requestCode, toStatus, compartmentNo, key);
        if (!isWriteLive()) throw new IllegalStateException("SIMRS write tidak tersedia");
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("requestCode", requestCode);
        body.put("toStatus", toStatus);
        if (note != null && !note.isBlank()) body.put("note", note);
        if (compartmentNo != null) body.put("compartmentNo", compartmentNo);
        body.put("idempotencyKey", key);
        try {
            SimrsResponse response = send("POST", DELIVERY_STATUS, json.writeValueAsString(body), "application/json");
            int http = response.statusCode();
            if (http < 200 || http >= 300) throw new SimrsWriteRejectedException(http);
            JsonNode result = json.readTree(response.body());
            if (!result.path("success").asBoolean(false) || !requestCode.equals(result.path("requestCode").asText())
                    || !toStatus.replaceFirst("^MOCK_", "").equals(result.path("to").asText()))
                throw new IllegalStateException("Respons SIMRS tidak dapat dikorelasikan");
            return Map.of("success", true, "httpStatus", http);
        } catch (SimrsWriteRejectedException ex) {
            throw ex;
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Pengiriman SIMRS terinterupsi", ex);
        } catch (Exception ex) {
            throw new IllegalStateException("Pengiriman SIMRS gagal", ex);
        }
    }

    private static final long[] RETRY_BACKOFF_MS = {1_000, 5_000, 30_000, 120_000}; // kontrak §1.1

    /**
     * Retry policy kontrak §1.1: maksimal {@code writeMaxAttempts} percobaan (default 5);
     * retryable = 5xx / 429 / timeout / IOException dengan backoff diskrit 1s, 5s, 30s, 2m
     * dan idempotencyKey SAMA; non-retryable (422/404/409/401/4xx lain) dilempar langsung tanpa retry.
     * Hasil selalu memuat field {@code attempts}; bila percobaan retryable habis,
     * melempar IllegalStateException.
     */
    private Map<String, Object> sendDeliveryStatusWithRetry(String requestCode, String toStatus, String note, Integer compartmentNo, String idempotencyKey) {
        int max = Math.max(1, properties.getWriteMaxAttempts());
        IllegalStateException last = null;
        for (int attempt = 1; attempt <= max; attempt++) {
            if (attempt > 1) sleepDeliveryBackoff(RETRY_BACKOFF_MS[Math.min(attempt - 2, RETRY_BACKOFF_MS.length - 1)]);
            try {
                Map<String, Object> body = new LinkedHashMap<>();
                body.put("requestCode", requestCode); body.put("toStatus", toStatus);
                if (note != null && !note.isBlank()) body.put("note", note);
                if (compartmentNo != null) body.put("compartmentNo", compartmentNo);
                if (idempotencyKey != null) body.put("idempotencyKey", idempotencyKey);
                SimrsResponse response = send("POST", DELIVERY_STATUS, json.writeValueAsString(body), "application/json");
                int code = response.statusCode();
                if (code >= 400 && code < 500 && code != 429) {
                    log.warn("POST delivery-status ditolak: HTTP {} (tidak diretry, requestCode={})", code, requestCode);
                    throw new SimrsWriteRejectedException(code);
                }
                Map<String, Object> result = new LinkedHashMap<>();
                result.put("httpStatus", code);
                result.put("attempts", attempt);
                if (code >= 200 && code < 300 && !response.body().isBlank())
                    result.putAll(json.convertValue(json.readTree(response.body()), Map.class));
                if (code >= 200 && code < 300) {
                    if (!Boolean.TRUE.equals(result.get("success")))
                        throw new IllegalStateException("Respons sukses SIMRS tidak sesuai kontrak");
                    return result;
                }
                if (code == 429 || code >= 500) {
                    log.warn("POST delivery-status gagal (attempt {}/{}): HTTP {} (retryable, requestCode={})", attempt, max, code, requestCode);
                    last = new IllegalStateException("SIMRS mengembalikan HTTP " + code + " setelah " + attempt + " percobaan");
                    continue;
                }
                throw new SimrsWriteRejectedException(code);
            } catch (SimrsWriteRejectedException ex) { throw ex; }
            catch (IllegalStateException ex) { throw ex; }
            catch (Exception ex) {
                log.warn("POST delivery-status gagal (attempt {}/{}): {}", attempt, max, safeMessage(ex));
                last = new IllegalStateException("Gagal mengirim status SIMRS: " + safeMessage(ex), ex);
            }
        }
        throw last != null ? last : new IllegalStateException("Gagal mengirim status SIMRS");
    }

    private void sleepDeliveryBackoff(long delayMs) {
        if (delayMs <= 0) return;
        try { Thread.sleep(delayMs); }
        catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
    }

    public Map<String, Object> postDeliveryStatus(String requestCode, String toStatus, Integer compartmentNo, String idempotencyKey) {
        return postDeliveryStatus(requestCode, toStatus, null, compartmentNo, idempotencyKey);
    }

    private void validateStatusRequest(String requestCode, String toStatus, Integer compartmentNo, String key) {
        if ("HANDOVER_CONFIRMED".equals(toStatus)) throw new IllegalArgumentException("Konfirmasi serah-terima hanya boleh melalui scan manusia di SIMRS");
        if (blank(requestCode) || blank(toStatus) || !MONITORING_STATUSES.contains(toStatus)) throw new IllegalArgumentException("requestCode dan toStatus kontrak wajib valid");
        if (key != null && !key.matches("^[A-Za-z0-9._:-]{1,64}$")) throw new IllegalArgumentException("idempotencyKey tidak sesuai kontrak");
        if (compartmentNo != null && compartmentNo < 0) throw new IllegalArgumentException("compartmentNo harus integer >= 0");
        if (compartmentNo != null && !"ARRIVED_AT_ROOM".equals(toStatus)) throw new IllegalArgumentException("compartmentNo hanya boleh saat ARRIVED_AT_ROOM");
    }

    private JsonNode getJson(String path) {
        try { return json.readTree(getText(path, "application/json")); }
        catch (HttpStatusException ex) { throw ex; }
        catch (Exception ex) { throw new IllegalStateException("SIMRS read API tidak tersedia", ex); }
    }
    private String getText(String path, String accept) throws Exception {
        SimrsResponse response = request("GET", path, null, accept);
        if (response.statusCode() >= 300) throw new HttpStatusException(response.statusCode());
        return response.body();
    }
    private SimrsResponse request(String method, String path, String body, String accept) throws Exception {
        SimrsResponse response = send(method, path, body, accept);
        if (response.statusCode() >= 300) throw new HttpStatusException(response.statusCode());
        return response;
    }

    /** Varian tanpa lempar untuk POST delivery-status: pemanggil inspeksi kode status sendiri (kebutuhan retry kontrak §1.1). */
    private SimrsResponse send(String method, String path, String body, String accept) throws Exception {
        URI base = destinationPolicy.validate(properties.normalizedBaseUrl());
        return sendTo(base, method, path, body, accept);
    }

    private SimrsResponse sendTo(URI base, String method, String path, String body, String accept) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder().uri(URI.create(base.toString().replaceAll("/+$", "") + path)).timeout(Duration.ofMillis(Math.max(1, properties.getReadTimeoutMs())))
                .header(TOKEN_HEADER, properties.getMonitoringToken()).header("Accept", accept);
        if ("POST".equals(method)) builder.header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body)); else builder.GET();
        HttpResponse<InputStream> response = httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofInputStream());
        int max = Math.max(1024, properties.getMaxResponseBytes());
        byte[] bytes;
        try (InputStream input = response.body()) {
            bytes = input.readNBytes(max + 1);
        }
        if (bytes.length > max) throw new IllegalStateException("Respons SIMRS melebihi batas ukuran");
        return new SimrsResponse(response.statusCode(), new String(bytes, StandardCharsets.UTF_8));
    }
    private static boolean blank(String value) { return value == null || value.isBlank(); }
    private static String safeHost(String raw) { try { return raw == null || raw.isBlank() ? null : URI.create(raw).getHost(); } catch (Exception e) { return null; } }
    private String sourceId() { return sha256(properties.normalizedBaseUrl() + ":" + configurationGeneration); }
    private static String safeMessage(Exception ex) { return ex.getClass().getSimpleName(); }

    private static final class HttpStatusException extends RuntimeException {
        private final int statusCode;
        private HttpStatusException(int statusCode) { this.statusCode = statusCode; }
    }

    private record SimrsResponse(int statusCode, String body) { }

    /** Safe status-only error: never returns the remote body or credentials to API clients. */
    public static final class SimrsWriteRejectedException extends RuntimeException {
        private final int statusCode;
        SimrsWriteRejectedException(int statusCode) { super("SIMRS menolak pembaruan status (HTTP " + statusCode + ")"); this.statusCode = statusCode; }
        public int statusCode() { return statusCode; }
    }

}

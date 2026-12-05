package id.nevo.monitoring;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;

/**
 * Unggahan peta langsung dari robot setelah MAPPING_SAVE (robot_api_node uploadMapToServer).
 * Format multipart sama dengan yang dikirim robot ke server TIFA:
 *   mapName, uploadedBy, pgmFile, yamlFile, categories (diabaikan), destinations (JSON array titik flag + Home).
 *
 * Keamanan (robot belum punya identitas perangkat): endpoint mati kecuali ROBOT_MAP_UPLOAD_ENABLED=true;
 * bila ROBOT_MAP_UPLOAD_TOKEN diisi, header X-Robot-Upload-Token wajib cocok. Peta hasil unggahan
 * TIDAK pernah aktif otomatis: masuk sebagai peta ROS biasa (reviewStatus PENDING_REVIEW) dan titik flag
 * menjadi waypoint draf tanpa ruang/bed, sehingga belum bisa dipakai misi sampai OPERATOR mengaitkannya.
 */
@RestController
@RequestMapping("/api/v1/robot-maps")
public class RobotMapUploadApi {
    private static final Logger log = LoggerFactory.getLogger(RobotMapUploadApi.class);
    private static final String ACTOR = "ROBOT_UPLOAD";
    private final JdbcTemplate db;
    private final MapApi maps;
    private final ObjectMapper json = new ObjectMapper();
    private final boolean enabled;
    private final String token;

    public RobotMapUploadApi(JdbcTemplate db, MapApi maps,
                             @Value("${nevo.robot-map-upload.enabled:false}") boolean enabled,
                             @Value("${nevo.robot-map-upload.token:}") String token) {
        this.db = db;
        this.maps = maps;
        this.enabled = enabled;
        this.token = token == null ? "" : token.trim();
        if (enabled && this.token.isEmpty()) {
            log.warn("Unggahan peta robot aktif TANPA token: hanya untuk jaringan uji tepercaya");
        }
    }

    @PostMapping(value = "/upload", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @ResponseStatus(HttpStatus.CREATED)
    public Map<String, Object> upload(@RequestParam("mapName") String mapName,
                                      @RequestParam(value = "uploadedBy", required = false) String uploadedBy,
                                      @RequestPart("pgmFile") MultipartFile pgm,
                                      @RequestPart("yamlFile") MultipartFile yamlFile,
                                      @RequestParam(value = "destinations", required = false) String destinations,
                                      @RequestHeader(value = "X-Robot-Upload-Token", required = false) String presented) throws IOException {
        if (!enabled) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        if (!token.isEmpty() && (presented == null || !MessageDigest.isEqual(
                token.getBytes(StandardCharsets.UTF_8), presented.getBytes(StandardCharsets.UTF_8)))) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Token unggah robot tidak valid");
        }
        String name = mapName == null ? "" : mapName.trim();
        if (!name.matches("[A-Za-z0-9_.-]{1,100}")) throw bad("mapName tidak valid");
        byte[] img = bytes(pgm, ".pgm");
        byte[] y = bytes(yamlFile, ".yaml");

        List<double[]> flags = new ArrayList<>();
        List<String> flagNames = new ArrayList<>();
        Map<String, Object> extra = new LinkedHashMap<>();
        extra.put("source", ACTOR);
        extra.put("reviewStatus", "PENDING_REVIEW");
        extra.put("mapName", name);
        extra.put("note", "Diunggah robot setelah MAPPING_SAVE; tinjau, kaitkan waypoint ke ruang/bed, lalu kirim ke robot");
        for (JsonNode d : parseDestinations(destinations)) {
            double x = d.path("x").asDouble(Double.NaN), yy = d.path("y").asDouble(Double.NaN), yaw = d.path("yaw").asDouble(Double.NaN);
            if (!Double.isFinite(x) || !Double.isFinite(yy) || !Double.isFinite(yaw)) continue;
            if (d.path("is_home").asInt(0) == 1) {
                extra.put("homeBase", Map.of("x", x, "y", yy, "yaw", yaw));
                continue;
            }
            String label = d.path("destination_name").asText("").trim();
            if (label.isEmpty()) label = "FLAG_" + (flags.size() + 1);
            flagNames.add(label.length() > 150 ? label.substring(0, 150) : label);
            flags.add(new double[]{x, yy, yaw});
        }

        Map<String, Object> imported = maps.importRos(y, img, pgm.getOriginalFilename(), ACTOR, name, extra);
        UUID mapId = (UUID) imported.get("id");
        @SuppressWarnings("unchecked")
        Map<String, Object> summary = (Map<String, Object>) imported.get("summary");
        double res = ((Number) summary.get("resolution")).doubleValue();
        List<?> origin = (List<?>) summary.get("origin");
        int width = ((Number) summary.get("width")).intValue(), height = ((Number) summary.get("height")).intValue();

        int created = 0, skipped = 0, linked = 0;
        Set<String> usedKeys = new HashSet<>();
        for (int i = 0; i < flags.size(); i++) {
            double[] f = flags.get(i);
            boolean inside = RosCoordinateTransform.isWithinBounds(f[0], f[1], res,
                    ((Number) origin.get(0)).doubleValue(), ((Number) origin.get(1)).doubleValue(),
                    ((Number) origin.get(2)).doubleValue(), width, height);
            if (!inside) { skipped++; continue; }
            // Label "RUANG:NOMOR_BED" / "RUANG" dari panel mapping web → kaitkan bila valid di direktori SIMRS & belum dipakai.
            // Nomor bed (mis. "A") diubah ke id bed SIMRS agar cocok dengan validasi waypoint dan dispatch misi.
            String[] rb = resolveRoomBed(roomBed(flagNames.get(i)));
            String key = rb == null ? null : rb[0] + "|" + Objects.toString(rb[1], "");
            if (rb != null && usedKeys.contains(key)) rb = null;
            if (rb != null) { usedKeys.add(key); linked++; }
            db.update("INSERT INTO m_waypoint(id,map_id,room_code,bed_id,name,x,y,yaw,enabled,created_by,updated_at) VALUES (?,?,?,?,?,?,?,?,true,?,now())",
                    UUID.randomUUID(), mapId, rb == null ? null : rb[0], rb == null ? null : rb[1], flagNames.get(i), f[0], f[1], f[2], ACTOR);
            created++;
        }
        db.update("INSERT INTO h_mapping_audit(actor,operation,mapping_id) VALUES (?,?,?)", ACTOR, "ROBOT_MAP_UPLOAD", mapId);
        Integer robotMapId = db.queryForObject("SELECT robot_map_id FROM m_mapping_import WHERE id=?", Integer.class, mapId);
        log.info("Peta robot '{}' diterima: id={} robotMapId={} waypoint={} terkait-SIMRS={} dilewati={}", name, mapId, robotMapId, created, linked, skipped);
        return Map.of("id", mapId, "robotMapId", robotMapId, "waypoints", created, "linkedToSimrs", linked,
                "skippedOutOfBounds", skipped, "reviewStatus", "PENDING_REVIEW");
    }

    private static String[] roomBed(String label) {
        var m = java.util.regex.Pattern.compile("^([A-Za-z0-9_-]{1,40})(?::([A-Za-z0-9_-]{1,40}))?$").matcher(label);
        return m.matches() ? new String[]{m.group(1), m.group(2)} : null;
    }

    /** {room, bedId|null} bila ruang (dan bed: id atau nomor) ada di direktori SIMRS aktif; selain itu null. */
    private String[] resolveRoomBed(String[] rb) {
        if (rb == null) return null;
        if (rb[1] == null) {
            Integer n = db.queryForObject("SELECT count(*) FROM m_simrs_room_directory WHERE room_code=? AND available=true", Integer.class, rb[0]);
            return n != null && n > 0 ? rb : null;
        }
        List<String> ids = db.queryForList("SELECT b->>'id' FROM m_simrs_room_directory r, jsonb_array_elements(r.beds) b " +
                "WHERE r.room_code=? AND r.available=true AND b->>'id' IS NOT NULL AND (b->>'id'=? OR b->>'number'=? OR b->>'bedNumber'=?)",
                String.class, rb[0], rb[1], rb[1], rb[1]);
        return ids.size() == 1 ? new String[]{rb[0], ids.get(0)} : null;
    }

    private List<JsonNode> parseDestinations(String raw) {
        if (raw == null || raw.isBlank()) return List.of();
        try {
            JsonNode arr = json.readTree(raw);
            if (!arr.isArray() || arr.size() > 200) throw bad("destinations harus array (maks 200)");
            List<JsonNode> out = new ArrayList<>();
            arr.forEach(out::add);
            return out;
        } catch (IOException e) {
            throw bad("destinations bukan JSON valid");
        }
    }

    private byte[] bytes(MultipartFile f, String suffix) throws IOException {
        if (f == null || f.isEmpty()) throw bad("File " + suffix + " wajib ada");
        String n = Objects.toString(f.getOriginalFilename(), "").toLowerCase(Locale.ROOT);
        if (!n.endsWith(suffix)) throw bad("Ekstensi file harus " + suffix);
        return f.getBytes();
    }

    private static ResponseStatusException bad(String m) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, m);
    }
}

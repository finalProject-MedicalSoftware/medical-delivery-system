package id.nevo.monitoring;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.security.core.Authentication;
import org.springframework.web.server.ResponseStatusException;

import java.nio.file.Path;
import java.util.UUID;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import javax.imageio.ImageIO;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class MapContractImp04Test {
    @TempDir Path storage;

    @Test void activationIsWebOnly() {
        JdbcTemplate db = mock(JdbcTemplate.class);
        when(db.queryForObject(anyString(), eq(Integer.class), any())).thenReturn(1);
        MapApi api = new MapApi(db, storage.toString(), mock(SimrsClientService.class));
        Authentication user = mock(Authentication.class);
        when(user.getName()).thenReturn("operator");
        var response = api.activate(UUID.randomUUID(), user);
        assertEquals(false, response.get("robotMapChanged"));
        assertEquals("ROBOT_MAP_UNKNOWN", response.get("robotMapStatus"));
        verify(db).update(contains("active=false"));
        verify(db).update(contains("active=true"), eq(response.get("id")));
        verify(db).update(contains("h_mapping_audit"), eq("operator"), eq("ACTIVATE_ROS_WEB_ONLY"), eq(response.get("id")));
    }

    @Test void identityMismatchAndUnauthenticatedMatch() {
        UUID id = UUID.randomUUID();
        var web = new MapIdentityCompatibility.Identity(id, "yaml", "image", "map");
        assertEquals("ROBOT_MAP_UNKNOWN", MapIdentityCompatibility.assess(web, null, false));
        assertEquals("ROBOT_MAP_MISMATCH", MapIdentityCompatibility.assess(web,
                new MapIdentityCompatibility.Identity(UUID.randomUUID(), "yaml", "image", "map"), false));
        assertEquals("ROBOT_MAP_MISMATCH", MapIdentityCompatibility.assess(web,
                new MapIdentityCompatibility.Identity(id, "other", "image", "map"), false));
        assertEquals("ROBOT_MAP_MISMATCH", MapIdentityCompatibility.assess(web,
                new MapIdentityCompatibility.Identity(id, "yaml", "image", "odom"), false));
        assertEquals("ROBOT_MAP_UNKNOWN", MapIdentityCompatibility.assess(web, web, false));
    }

    @Test void rejectsUnsafeMapYamlBeforeStorage() throws Exception {
        JdbcTemplate db = mock(JdbcTemplate.class);
        MapApi api = new MapApi(db, storage.toString(), mock(SimrsClientService.class));
        Authentication user = mock(Authentication.class);
        var image = new MockMultipartFile("image", "map.pgm", "image/x-portable-graymap", "P2\n1 1\n255\n0\n".getBytes());
        for (String yaml : new String[]{
                "image: ../map.pgm\nresolution: 0.05\norigin: [0, 0, 0]\n",
                "image: map.pgm\norigin: [0, 0, 0]\n",
                "image: map.pgm\nresolution: 0.05\norigin: [0, 0, 0]\nfree_thresh: 0.8\noccupied_thresh: 0.2\n",
                "image: map.pgm\nresolution: 0.05\norigin: [0, 0, 0]\nwidth: 2\n",
                "not: [a valid map]"
        }) {
            var config = new MockMultipartFile("yaml", "map.yaml", "application/x-yaml", yaml.getBytes());
            assertThrows(ResponseStatusException.class, () -> api.ros(config, image, user));
        }
        verifyNoInteractions(db);
    }

    @Test void acceptsSyntheticPgmAndPngAsWebMapsOnly() throws Exception {
        JdbcTemplate db = mock(JdbcTemplate.class);
        MapApi api = new MapApi(db, storage.toString(), mock(SimrsClientService.class));
        Authentication user = mock(Authentication.class);
        when(user.getName()).thenReturn("operator");
        BufferedImage bitmap = new BufferedImage(2, 1, BufferedImage.TYPE_BYTE_GRAY);
        ByteArrayOutputStream png = new ByteArrayOutputStream();
        ImageIO.write(bitmap, "png", png);
        for (var sample : new Object[][] {
                {"map.pgm", "P2\n2 1\n255\n0 255\n".getBytes(), "FORMAT_VALIDATED_ONLY"},
                {"map.png", png.toByteArray(), "NOT_VALIDATED"}
        }) {
            String filename = (String) sample[0];
            byte[] bytes = (byte[]) sample[1];
            var yaml = new MockMultipartFile("yaml", "map.yaml", "application/x-yaml",
                    ("image: " + filename + "\nresolution: 0.05\norigin: [1, 2, 0.2]\nwidth: 2\nheight: 1\nnegate: 0\nfree_thresh: 0.25\noccupied_thresh: 0.65\n").getBytes());
            var image = new MockMultipartFile("image", filename, "application/octet-stream", bytes);
            var response = api.ros(yaml, image, user);
            @SuppressWarnings("unchecked") var summary = (java.util.Map<String, Object>) response.get("summary");
            assertEquals("WEB_VALID", summary.get("webValidity"));
            assertEquals(sample[2], summary.get("robotArtifactStatus"));
            assertEquals(2, summary.get("width"));
            assertEquals(1, summary.get("height"));
        }
        verify(db, times(2)).update(contains("m_mapping_import"), any(), any(), any(), any(), any(), any(), any());
    }

    @Test void corruptedPngAndNonfiniteOriginCannotBeImported() throws Exception {
        JdbcTemplate db = mock(JdbcTemplate.class);
        MapApi api = new MapApi(db, storage.toString(), mock(SimrsClientService.class));
        Authentication user = mock(Authentication.class);
        var corrupt = new MockMultipartFile("image", "map.png", "image/png",
                new byte[] {(byte) 137, 80, 78, 71, 13, 10, 26, 10});
        var config = new MockMultipartFile("yaml", "map.yaml", "application/x-yaml",
                "image: map.png\nresolution: 0.05\norigin: [0, 0, 0]\n".getBytes());
        assertThrows(ResponseStatusException.class, () -> api.ros(config, corrupt, user));
        var pgm = new MockMultipartFile("image", "map.pgm", "image/x-portable-graymap", "P2\n1 1\n255\n0\n".getBytes());
        var nonfinite = new MockMultipartFile("yaml", "map.yaml", "application/x-yaml",
                "image: map.pgm\nresolution: 0.05\norigin: [.nan, 0, 0]\n".getBytes());
        assertThrows(ResponseStatusException.class, () -> api.ros(nonfinite, pgm, user));
        verifyNoInteractions(db);
    }
}

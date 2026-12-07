package com.autocut.controller;

import com.autocut.auth.AuthException;
import com.autocut.auth.AuthPrincipal;
import com.autocut.repository.VideoRepository;
import com.autocut.service.CacheService;
import com.autocut.service.CloudflareR2Service;
import com.autocut.service.ConfigService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Comparator;
import java.util.List;
import java.util.Map;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

class SaveProjectTest {

    /** Hai userId khác nhau dùng xuyên suốt bộ test. */
    private static final long USER_A = 9001L;
    private static final long USER_B = 9002L;

    private ConfigService configService;
    private CacheService cacheService;
    private CloudflareR2Service r2Service;
    private VideoRepository videoRepository;
    private VideoController controller;
    private final ObjectMapper objectMapper = new ObjectMapper();

    @BeforeEach
    void setUp() {
        configService = new ConfigService();
        cacheService = new CacheService();
        r2Service = Mockito.mock(CloudflareR2Service.class);
        videoRepository = Mockito.mock(VideoRepository.class);
        controller = new VideoController(cacheService, configService, r2Service, videoRepository);

        when(r2Service.uploadFile(any(Path.class), anyString()))
                .thenReturn("https://pub-603b1f9629e046de80cf86f3f046ca84.r2.dev/autocut/users/9001/project.json");
    }

    /**
     * F02 FR-7: khoá thư mục output lấy từ JWT. Test cũ truyền payload["user"] —
     * hành vi đó đã bị bỏ vì nó cho phép ghi vào thư mục của người khác.
     */
    private static AuthPrincipal principal(long userId) {
        return new AuthPrincipal(userId, "user" + userId + "@test.local", "INSTRUCTOR", false, "jti-" + userId);
    }

    private Path resolveUserDir(long userId, String lesson) {
        String key = String.valueOf(userId);
        Path direct = Paths.get("output", "users", key, lesson);
        if (Files.exists(direct)) return direct;
        Path root = Paths.get("..", "output", "users", key, lesson);
        if (Files.exists(root)) return root;
        return direct;
    }

    @AfterEach
    void tearDown() throws IOException {
        for (Path base : List.of(Paths.get("output", "users"), Paths.get("..", "output", "users"))) {
            if (Files.exists(base)) {
                for (String testUser : List.of(String.valueOf(USER_A), String.valueOf(USER_B), "____test_hack___")) {
                    Path uDir = base.resolve(testUser);
                    if (Files.exists(uDir)) {
                        Files.walk(uDir)
                                .sorted(Comparator.reverseOrder())
                                .map(Path::toFile)
                                .forEach(File::delete);
                    }
                }
            }
        }
    }

    @Test
    @DisplayName("1. Lưu dự án thành công: tạo đủ project.json, segments.json và trả về HTTP 200")
    void testSaveProjectSuccess() throws Exception {
        Map<String, Object> payload = Map.of(
                "lesson", "Bai05_VongLap",
                "video", "vibe_short.mp4",
                "duration", 120.0,
                "segments", List.of(
                        Map.of("id", "seg01", "topic", "Vòng lặp for", "start", 0.0, "end", 45.0)
                )
        );

        ResponseEntity<?> response = controller.saveProject(principal(USER_A), payload);

        Assertions.assertEquals(HttpStatus.OK, response.getStatusCode());
        Assertions.assertNotNull(response.getBody());

        @SuppressWarnings("unchecked")
        Map<String, Object> body = (Map<String, Object>) response.getBody();
        Assertions.assertEquals("SAVED", body.get("status"));
        Assertions.assertTrue(body.containsKey("cloudUrl"));

        Path userDir = resolveUserDir(USER_A, "Bai05_VongLap");
        Path projectFile = userDir.resolve("project.json");
        Path segmentsFile = userDir.resolve("segments.json");

        Assertions.assertTrue(Files.exists(projectFile), "Tệp project.json phải được tạo trên đĩa");
        Assertions.assertTrue(Files.exists(segmentsFile), "Tệp segments.json phải được tạo trên đĩa");

        // Kiểm tra nội dung project.json
        Map<?, ?> readMeta = objectMapper.readValue(projectFile.toFile(), Map.class);
        Assertions.assertEquals(String.valueOf(USER_A), String.valueOf(readMeta.get("user")),
                "project.json phải ghi khoá thư mục là userId lấy từ JWT");
        Assertions.assertEquals("2.0", readMeta.get("schemaVersion"));
        Assertions.assertNotNull(readMeta.get("savedAt"));
    }

    @Test
    @DisplayName("2. Phân lập người dùng: hai userId lưu cùng tên bài không bị đè dữ liệu")
    void testSaveProjectUserIsolation() throws Exception {
        Map<String, Object> payloadA = Map.of(
                "lesson", "ChungTenBai",
                "video", "vid1.mp4",
                "customNote", "Ghi chú của A"
        );
        Map<String, Object> payloadB = Map.of(
                "lesson", "ChungTenBai",
                "video", "vid2.mp4",
                "customNote", "Ghi chú của B"
        );

        controller.saveProject(principal(USER_A), payloadA);
        controller.saveProject(principal(USER_B), payloadB);

        Path p1 = resolveUserDir(USER_A, "ChungTenBai").resolve("project.json");
        Path p2 = resolveUserDir(USER_B, "ChungTenBai").resolve("project.json");

        Assertions.assertTrue(Files.exists(p1));
        Assertions.assertTrue(Files.exists(p2));

        Map<?, ?> read1 = objectMapper.readValue(p1.toFile(), Map.class);
        Map<?, ?> read2 = objectMapper.readValue(p2.toFile(), Map.class);

        Assertions.assertEquals("Ghi chú của A", read1.get("customNote"));
        Assertions.assertEquals("Ghi chú của B", read2.get("customNote"));
    }

    @Test
    @DisplayName("3. Body gửi kèm \"user\" của người khác BỊ BỎ QUA — dữ liệu vẫn vào thư mục người gọi")
    void testSaveProjectIgnoresUserInBody() throws Exception {
        // Lỗ hổng cũ: payload["user"] quyết định thư mục, nên gửi user của người
        // khác là ghi đè dự án của họ. Sau F02 FR-7, body bị bỏ qua.
        Map<String, Object> payload = Map.of(
                "user", String.valueOf(USER_B),
                "lesson", "BiChiem",
                "video", "x.mp4",
                "customNote", "A ghi vào thư mục B"
        );

        ResponseEntity<?> response = controller.saveProject(principal(USER_A), payload);
        Assertions.assertEquals(HttpStatus.OK, response.getStatusCode());

        Path mine = resolveUserDir(USER_A, "BiChiem").resolve("project.json");
        Path victims = resolveUserDir(USER_B, "BiChiem").resolve("project.json");

        Assertions.assertTrue(Files.exists(mine), "Phải ghi vào thư mục của người gọi");
        Assertions.assertFalse(Files.exists(victims), "KHÔNG được ghi vào thư mục người khác");
    }

    @Test
    @DisplayName("4. Tên bài giảng có ký tự đặc biệt vẫn được làm sạch, không thoát thư mục")
    void testSaveProjectSanitize() {
        Map<String, Object> payload = Map.of(
                "lesson", "Bài Giảng 01: C/C++",
                "video", "test.mp4"
        );

        ResponseEntity<?> response = controller.saveProject(principal(USER_A), payload);
        Assertions.assertEquals(HttpStatus.OK, response.getStatusCode());

        @SuppressWarnings("unchecked")
        Map<String, Object> body = (Map<String, Object>) response.getBody();
        Assertions.assertEquals("SAVED", body.get("status"));
    }

    @Test
    @DisplayName("5. Chưa đăng nhập -> 401, KHÔNG lặng lẽ rơi về thư mục admin")
    void testSaveProjectRequiresLogin() {
        Map<String, Object> payload = Map.of("lesson", "Bai05_VongLap", "video", "x.mp4");

        AuthException ex = Assertions.assertThrows(AuthException.class,
                () -> controller.saveProject(null, payload));
        Assertions.assertEquals("AUTH_REQUIRED", ex.getCode());
    }

    @Test
    @DisplayName("6. Nạp lại dự án đã lưu trả về đúng dữ liệu project và segments")
    void testLoadProjectSuccess() {
        Map<String, Object> payload = Map.of(
                "lesson", "Bai05_VongLap",
                "video", "Bai05_VongLap.mp4",
                "segments", List.of(
                        Map.of("id", "seg_1", "topic", "Tổng quan th:each", "start", 0.0, "end", 15.0)
                )
        );

        controller.saveProject(principal(USER_A), payload);

        ResponseEntity<?> loadResp = controller.loadProject(principal(USER_A), "Bai05_VongLap", "Bai05_VongLap.mp4");
        Assertions.assertEquals(HttpStatus.OK, loadResp.getStatusCode());

        @SuppressWarnings("unchecked")
        Map<String, Object> loadBody = (Map<String, Object>) loadResp.getBody();
        Assertions.assertNotNull(loadBody);
        Assertions.assertEquals("SUCCESS", loadBody.get("status"));
        Assertions.assertNotNull(loadBody.get("project"));
        Assertions.assertNotNull(loadBody.get("segments"));
    }

    @Test
    @DisplayName("7. B không nạp được dự án của A dù biết đúng tên bài")
    void testLoadProjectCannotReadOtherUser() {
        Map<String, Object> payload = Map.of(
                "lesson", "CuaRiengA",
                "video", "a.mp4",
                "segments", List.of(Map.of("id", "s1", "topic", "A", "start", 0.0, "end", 5.0))
        );
        controller.saveProject(principal(USER_A), payload);

        ResponseEntity<?> asB = controller.loadProject(principal(USER_B), "CuaRiengA", null);
        Assertions.assertEquals(HttpStatus.NOT_FOUND, asB.getStatusCode(),
                "B không được đọc dự án của A — kể cả khi biết đúng tên bài");
    }

    @Test
    @DisplayName("8. Nạp dự án chưa từng lưu trả về HTTP 404 NOT_FOUND")
    void testLoadProjectNotFound() {
        ResponseEntity<?> loadResp = controller.loadProject(principal(USER_A), "Bai_Chua_Luu_Never_Exist", null);
        Assertions.assertEquals(HttpStatus.NOT_FOUND, loadResp.getStatusCode());
    }

    @Test
    @DisplayName("9. F00: POST /save nhận videoId, không tạo bản ghi mới và tăng version")
    void testSaveProject_WithVideoId_DoesNotCreateNewRecordAndIncrementsVersion() {
        com.autocut.entity.VideoEntity existing = new com.autocut.entity.VideoEntity("Bai05.mp4", "h1", "UPLOADED", 100L);
        existing.setId(42L);
        existing.setOwnerId(USER_A);
        existing.setVersion(1L);

        when(videoRepository.findById(42L)).thenReturn(java.util.Optional.of(existing));
        when(videoRepository.save(any(com.autocut.entity.VideoEntity.class))).thenAnswer(inv -> inv.getArgument(0));

        Map<String, Object> payload = Map.of(
                "videoId", 42L,
                "baseVersion", 1L,
                "lesson", "F00_Save_Test",
                "video", "Bai05.mp4",
                "segments", List.of(Map.of("id", "seg_1", "topic", "Mo dau", "start", 0.0, "end", 10.0))
        );

        ResponseEntity<?> resp = controller.saveProject(principal(USER_A), payload);
        Assertions.assertEquals(HttpStatus.OK, resp.getStatusCode());

        @SuppressWarnings("unchecked")
        Map<String, Object> body = (Map<String, Object>) resp.getBody();
        Assertions.assertNotNull(body);
        Assertions.assertEquals(42L, body.get("videoId"));
        Assertions.assertEquals(2L, body.get("version"));
        Mockito.verify(videoRepository).save(Mockito.argThat(v -> Long.valueOf(42L).equals(v.getId())));
    }

    @Test
    @DisplayName("10. F00: POST /save với version lạc hậu trả 409 CONFLICT kèm bản mới nhất")
    void testSaveProject_StaleVersion_Returns409WithLatestSnapshot() {
        com.autocut.entity.VideoEntity existing = new com.autocut.entity.VideoEntity("Bai05.mp4", "h1", "UPLOADED", 100L);
        existing.setId(42L);
        existing.setOwnerId(USER_A);
        existing.setVersion(5L);

        when(videoRepository.findById(42L)).thenReturn(java.util.Optional.of(existing));
        when(videoRepository.save(any(com.autocut.entity.VideoEntity.class))).thenAnswer(inv -> inv.getArgument(0));

        // Lưu trước bản mới nhất trên đĩa (không truyền baseVersion cũ)
        Map<String, Object> latestPayload = Map.of(
                "videoId", 42L,
                "lesson", "F00_Version_Test",
                "video", "Bai05.mp4",
                "segments", List.of(Map.of("id", "seg_latest", "topic", "Ban moi nhat", "start", 0.0, "end", 20.0))
        );
        existing.setVersion(4L);
        controller.saveProject(principal(USER_A), latestPayload);
        existing.setVersion(5L);

        // Client cũ gửi baseVersion=2 (lạc hậu)
        Map<String, Object> stalePayload = Map.of(
                "videoId", 42L,
                "baseVersion", 2L,
                "lesson", "F00_Version_Test",
                "video", "Bai05.mp4",
                "segments", List.of(Map.of("id", "seg_old", "topic", "Ban cu", "start", 0.0, "end", 5.0))
        );

        ResponseEntity<?> conflictResp = controller.saveProject(principal(USER_A), stalePayload);
        Assertions.assertEquals(HttpStatus.CONFLICT, conflictResp.getStatusCode());

        @SuppressWarnings("unchecked")
        Map<String, Object> body = (Map<String, Object>) conflictResp.getBody();
        Assertions.assertNotNull(body);
        Assertions.assertEquals("VERSION_CONFLICT", body.get("errorCode"));
        Assertions.assertEquals(42L, body.get("videoId"));
        Assertions.assertEquals(5L, body.get("latestVersion"));
        Assertions.assertNotNull(body.get("latestSegments"));
        Assertions.assertNotNull(body.get("latestProject"));
    }

    @Test
    @DisplayName("11. F00: POST /save với videoId của user khác trả 404 NOT_FOUND")
    void testSaveProject_OtherOwnersVideoId_Returns404() {
        com.autocut.entity.VideoEntity existing = new com.autocut.entity.VideoEntity("Bai05.mp4", "h1", "UPLOADED", 100L);
        existing.setId(42L);
        existing.setOwnerId(USER_A);

        when(videoRepository.findById(42L)).thenReturn(java.util.Optional.of(existing));

        ResponseEntity<?> resp = controller.saveProject(principal(USER_B), Map.of(
                "videoId", 42L,
                "lesson", "Hack",
                "segments", List.of()
        ));
        Assertions.assertEquals(HttpStatus.NOT_FOUND, resp.getStatusCode());
    }
}

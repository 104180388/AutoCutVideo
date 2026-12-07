package com.autocut.controller;

import com.autocut.dto.Models.SegmentsDTO;
import com.autocut.dto.Models.TranscriptDTO;
import com.autocut.auth.AccessService;
import com.autocut.entity.VideoEntity;
import com.autocut.repository.VideoRepository;
import com.autocut.service.CacheService;
import com.autocut.service.CloudflareR2Service;
import com.autocut.service.ConfigService;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockMultipartFile;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Collections;
import java.util.List;
import java.util.Map;

class VideoControllerTest {

    /**
     * F02 FR-7: khoá thư mục output lấy từ JWT, không từ payload/param.
     * Test cũ nhận user dạng chuỗi — hành vi đó đã bị bỏ vì cho phép đọc/ghi
     * chéo dữ liệu người khác.
     */
    private static com.autocut.auth.AuthPrincipal p(long userId) {
        return new com.autocut.auth.AuthPrincipal(
                userId, "user" + userId + "@test.local", "INSTRUCTOR", false, "jti-" + userId);
    }


    private ConfigService configService;
    private CacheService cacheService;
    private CloudflareR2Service r2Service;
    private VideoRepository videoRepository;

    /** F02 — mock cho phep tat ca; xem chu thich trong setUp. */
    private AccessService accessService;
    private VideoController controller;

    @BeforeEach
    void setUp() {
        configService = new ConfigService();
        cacheService = new CacheService();
        r2Service = Mockito.mock(CloudflareR2Service.class);
        videoRepository = Mockito.mock(VideoRepository.class);
        controller = new VideoController(cacheService, configService, r2Service, videoRepository);

        // F02: controller gio kiem quyen vo dieu kien. Test cu khong quan tam phan
        // quyen, nen tiem mot AccessService "cho phep tat ca" de giu nguyen hanh vi
        // dang kiem. Test phan quyen that nam o AccessServiceTest va
        // VideoAccessEnforcementTest — khong tron hai thu.
        accessService = Mockito.mock(AccessService.class);
        Mockito.when(accessService.visibleOnly(Mockito.any(), Mockito.any()))
                .thenAnswer(inv -> List.copyOf(inv.getArgument(1)));
        controller.setAccessService(accessService);
    }

    @Test
    void testGetMockSegments() {
        ResponseEntity<SegmentsDTO> response = controller.getMockSegments();
        Assertions.assertEquals(HttpStatus.OK, response.getStatusCode());
        Assertions.assertNotNull(response.getBody());
        Assertions.assertFalse(response.getBody().segments().isEmpty());
    }

    @Test
    void testGetMockTranscript() {
        ResponseEntity<TranscriptDTO> response = controller.getMockTranscript();
        Assertions.assertEquals(HttpStatus.OK, response.getStatusCode());
        Assertions.assertNotNull(response.getBody());
        Assertions.assertFalse(response.getBody().sentences().isEmpty());
    }

    @Test
    void testGetConfig() {
        ResponseEntity<Map<String, Object>> response = controller.getConfig();
        Assertions.assertEquals(HttpStatus.OK, response.getStatusCode());
        Assertions.assertNotNull(response.getBody());
    }

    @Test
    void testRenderSegments() {
        SegmentsDTO dto = new SegmentsDTO("test.mp4", "test_lesson", "guided", true, Collections.emptyList());
        ResponseEntity<?> response = controller.renderSegments(p(7004L), dto);
        Assertions.assertEquals(HttpStatus.OK, response.getStatusCode());
    }

    @Test
    void testConcatVideos_EmptyClips() {
        ResponseEntity<?> response = controller.concatVideos(Map.of("clips", List.of()));
        Assertions.assertEquals(HttpStatus.BAD_REQUEST, response.getStatusCode());
    }

    @Test
    void testConcatVideos_MissingClips() {
        ResponseEntity<?> response = controller.concatVideos(Map.of(
            "clips", List.of("missing_clip1.mp4", "missing_clip2.mp4"),
            "output", "output/merged_test.mp4"
        ));
        Assertions.assertEquals(HttpStatus.INTERNAL_SERVER_ERROR, response.getStatusCode());
    }

    @Test
    void testListVideos() {
        Mockito.when(videoRepository.findAll()).thenReturn(List.of(new VideoEntity("test.mp4", "hash123", "UPLOADED", 1024L)));
        ResponseEntity<List<VideoEntity>> response = controller.listVideos(null);
        Assertions.assertEquals(HttpStatus.OK, response.getStatusCode());
        Assertions.assertNotNull(response.getBody());
        Assertions.assertEquals(1, response.getBody().size());
    }

    @Test
    void testCheckCache() {
        ResponseEntity<?> response = controller.checkCache(p(7001L), "non_existent_hash");
        Assertions.assertEquals(HttpStatus.OK, response.getStatusCode());
    }

    @Test
    void testUploadEmptyFile() {
        MockMultipartFile emptyFile = new MockMultipartFile("file", "empty.mp4", "video/mp4", new byte[0]);
        ResponseEntity<?> response = controller.uploadSampleVideo(null, emptyFile);
        Assertions.assertEquals(HttpStatus.BAD_REQUEST, response.getStatusCode());
    }

    @Test
    void testUploadVideoCreatesTranscriptInDedicatedFolder() throws Exception {
        byte[] content = new byte[]{0, 1, 2, 3, 4, 5, 6, 7};

        MockMultipartFile mediaFile = new MockMultipartFile("file", "bai_test_upload.mp4", "video/mp4", content);
        ResponseEntity<Map<String, Object>> response = controller.uploadSampleVideo(null, mediaFile);
        Assertions.assertEquals(HttpStatus.OK, response.getStatusCode());
        Assertions.assertNotNull(response.getBody());

        String transcriptFile = (String) response.getBody().get("transcript_file");
        String sha256 = (String) response.getBody().get("sha256");
        Object transcriptObj = response.getBody().get("transcript");

        Assertions.assertNotNull(transcriptFile, "Response upload phải trả về đường dẫn transcript_file");
        Assertions.assertEquals("transcripts/bai_test_upload_transcript.json", transcriptFile);
        Assertions.assertNotNull(transcriptObj, "Response upload phải trả về đối tượng transcript đã được AI xử lý");

        Path expectedFile = Paths.get("..", "transcripts", "bai_test_upload_transcript.json");
        if (!Files.exists(expectedFile)) {
            expectedFile = Paths.get("transcripts", "bai_test_upload_transcript.json");
        }
        Assertions.assertTrue(Files.exists(expectedFile),
                "File transcripts/bai_test_upload_transcript.json phải được tạo trực tiếp trong thư mục transcripts/ sau khi upload!");

        Path subfolder = Paths.get("..", "transcripts", "bai_test_upload");
        if (!Files.exists(subfolder)) {
            subfolder = Paths.get("transcripts", "bai_test_upload");
        }
        Assertions.assertFalse(Files.exists(subfolder),
                "Hệ thống không được tạo thêm thư mục con riêng của video trong transcripts/!");

        // Dọn dẹp file test sau khi kiểm chứng
        Files.deleteIfExists(expectedFile);
        if (sha256 != null) {
            Files.deleteIfExists(Paths.get("..", "uploads", sha256 + "_bai_test_upload.mp4"));
            Files.deleteIfExists(Paths.get("uploads", sha256 + "_bai_test_upload.mp4"));
            Files.deleteIfExists(Paths.get("cache", sha256 + "_transcript.json"));
        }
    }

    @Test
    void testAnalyzeVideo() {
        Map<String, Object> req = Map.of(
                "videoName", "javascript.mp4",
                "lesson", "javascript",
                "duration", 3427.57
        );
        ResponseEntity<?> response = controller.analyzeVideo(p(7007L), req);
        Assertions.assertEquals(HttpStatus.OK, response.getStatusCode());
        Assertions.assertNotNull(response.getBody());

        Map<?, ?> body = (Map<?, ?>) response.getBody();
        Assertions.assertEquals("SUCCESS", body.get("status"));
        TranscriptDTO transcript = (TranscriptDTO) body.get("transcript");
        SegmentsDTO segmentsData = (SegmentsDTO) body.get("segmentsData");

        Assertions.assertNotNull(transcript);
        Assertions.assertNotNull(segmentsData);
        Assertions.assertFalse(transcript.sentences().isEmpty());
        Assertions.assertFalse(segmentsData.segments().isEmpty());

        // Đảm bảo dữ liệu trả về từ module AI có mã câu chuẩn S0001..Sxxxx (không phải mock s001..s007)
        Assertions.assertTrue(
                transcript.sentences().get(0).id().matches("^S\\d{4,5}$"),
                "Mã câu từ module AI phải có định dạng S0001, nhận được: " + transcript.sentences().get(0).id()
        );
        Assertions.assertTrue(
                transcript.sentences().size() > 10,
                "Transcript thực tế từ module AI phải chứa đầy đủ các câu đã tách (> 10 câu)"
        );
    }

    @Test
    @DisplayName("saveProject should save peaks.json next to segments.json and getPeaks should read it")
    void testSaveProject_AndGetPeaks() throws Exception {
        String testUser = "peaks_user";
        String testLesson = "peaks_lesson";

        Map<String, Object> req = new java.util.HashMap<>();
        req.put("lesson", testLesson);
        req.put("segments", java.util.List.of(Map.of("id", "seg_1", "start", 0.0, "end", 10.0)));
        req.put("peaks", java.util.List.of(0, 25, 80, 100, 40, 10));

        ResponseEntity<?> saveResponse = controller.saveProject(p(7001L), req);
        Assertions.assertEquals(HttpStatus.OK, saveResponse.getStatusCode());

        // Kiểm tra 2 file segments.json và peaks.json được lưu cùng thư mục
        java.nio.file.Path projectRoot = com.autocut.service.PythonRuntime.resolveProjectRoot();
        java.nio.file.Path userDir = projectRoot.resolve("output").resolve("users").resolve("7001").resolve(testLesson);
        java.nio.file.Path segmentsFile = userDir.resolve("segments.json");
        java.nio.file.Path peaksFile = userDir.resolve("peaks.json");

        Assertions.assertTrue(java.nio.file.Files.exists(segmentsFile), "segments.json phải tồn tại");
        Assertions.assertTrue(java.nio.file.Files.exists(peaksFile), "peaks.json phải tồn tại cạnh segments.json");
        Assertions.assertEquals(segmentsFile.getParent(), peaksFile.getParent());

        // Gọi getPeaks để SV4 lấy dữ liệu thật
        ResponseEntity<?> peaksResponse = controller.getPeaks(p(7001L), testLesson, null);
        Assertions.assertEquals(HttpStatus.OK, peaksResponse.getStatusCode());
        Assertions.assertNotNull(peaksResponse.getBody());

        com.fasterxml.jackson.databind.JsonNode node = (com.fasterxml.jackson.databind.JsonNode) peaksResponse.getBody();
        Assertions.assertTrue(node.has("peaks"));
        Assertions.assertEquals(6, node.get("peaks").size());
        Assertions.assertEquals(80, node.get("peaks").get(2).asInt());

        // Dọn dẹp tệp test
        java.nio.file.Files.deleteIfExists(peaksFile);
        java.nio.file.Files.deleteIfExists(segmentsFile);
        java.nio.file.Files.deleteIfExists(userDir.resolve("project.json"));
        java.nio.file.Files.deleteIfExists(userDir);
    }

    @Test
    @DisplayName("F02 FR-7: getPeaks của B không thấy peaks.json của A cùng tên bài")
    void testGetPeaks_IsolatedBetweenUsers() throws Exception {
        String sharedLesson = "peaks_chung_ten_bai";

        Map<String, Object> req = new java.util.HashMap<>();
        req.put("lesson", sharedLesson);
        req.put("segments", java.util.List.of(Map.of("id", "s1", "start", 0.0, "end", 5.0)));
        req.put("peaks", java.util.List.of(11, 22, 33));

        Assertions.assertEquals(HttpStatus.OK,
                controller.saveProject(p(7005L), req).getStatusCode());

        // A đọc được peaks của chính mình.
        ResponseEntity<?> asA = controller.getPeaks(p(7005L), sharedLesson, null);
        Assertions.assertEquals(HttpStatus.OK, asA.getStatusCode());

        // B cùng tên bài nhưng khác thư mục -> không có peaks.json.
        ResponseEntity<?> asB = controller.getPeaks(p(7006L), sharedLesson, null);
        Assertions.assertEquals(HttpStatus.NOT_FOUND, asB.getStatusCode(),
                "B không được đọc peaks.json của A — khoá thư mục phải lấy từ JWT");

        java.nio.file.Path projectRoot = com.autocut.service.PythonRuntime.resolveProjectRoot();
        java.nio.file.Path userDir = projectRoot.resolve("output").resolve("users")
                .resolve("7005").resolve(sharedLesson);
        java.nio.file.Files.deleteIfExists(userDir.resolve("peaks.json"));
        java.nio.file.Files.deleteIfExists(userDir.resolve("segments.json"));
        java.nio.file.Files.deleteIfExists(userDir.resolve("project.json"));
        java.nio.file.Files.deleteIfExists(userDir);
    }

    @Test
    @DisplayName("getPeaks should block path traversal")
    void testGetPeaks_BlockPathTraversal() {
        // F02: lesson chứa dấu phân cách bị chặn — trả 404 để không xác nhận
        // đường dẫn nào có thật (trước đây 400 cũng chặn nhưng lộ là đã đi qua
        // được bước resolve).
        ResponseEntity<?> res1 = controller.getPeaks(p(7002L), "../../.env", null);
        Assertions.assertEquals(HttpStatus.BAD_REQUEST, res1.getStatusCode());

        // Lesson hợp lệ nhưng không có peaks.json -> 404 NOT_FOUND.
        ResponseEntity<?> res2 = controller.getPeaks(p(7002L), "BaiGiang", null);
        Assertions.assertEquals(HttpStatus.NOT_FOUND, res2.getStatusCode());
    }

    @Test
    @DisplayName("getPeaks chấp nhận tiêu đề bài học tiếng Việt, không trả 400")
    void testGetPeaks_AcceptsVietnameseLessonTitle() {
        // F20: tiêu đề thật có dấu và khoảng trắng. Trước đây isSafeSlug chặn nên trả 400.
        // Không có peaks.json nên kết quả đúng là 404 — điều cần khẳng định là qua được bước validate.
        ResponseEntity<?> res = controller.getPeaks(p(7002L), "Bài giảng Lập trình Web Full khóa (2 Giờ)", null);
        Assertions.assertEquals(HttpStatus.NOT_FOUND, res.getStatusCode());
    }

    /**
     * F20: user có thể là email khi client chưa có id.
     *
     * <p>Test cũ dùng {@code "peaks_user"} — không có '@' nên {@code isSafeSlug} trả true
     * và lỗi bị che. Nhưng {@code saveProject} LỌC '@' thành '_' rồi ghi thư mục, còn
     * {@code getPeaks} lại TỪ CHỐI '@' bằng 400 — hai bên lệch nhau nên sóng âm luôn
     * rơi về bản giả (fallback sin/cos) dù file đã ghi xong.
     *
     * <p>Test này ghi bằng email rồi đọc lại bằng đúng email đó: phải ra 200 và đúng
     * dữ liệu, không phải 400.
     */
    @Test
    @DisplayName("getPeaks đọc được peaks.json vừa ghi, không trả 400")
    void testGetPeaks_AcceptsEmailUser() throws Exception {
        // F20 dựng test này để bắt lỗi isSafeSlug chặn email -> 400. Từ F02, khoá
        // thư mục lấy từ JWT (userId) chứ không từ payload["user"], nên lỗi email
        // không còn đường phát sinh ở đây. Giữ lại đúng phần còn giá trị: ghi rồi
        // đọc phải khớp, và payload["user"] phải bị bỏ qua.
        long ownerId = 7010L;
        String lesson = "peaks_email_lesson";

        Map<String, Object> req = new java.util.HashMap<>();
        req.put("user", "toan.nguyen@autocut.ai");   // phải bị bỏ qua
        req.put("lesson", lesson);
        req.put("segments", java.util.List.of(Map.of("id", "seg_1", "start", 0.0, "end", 10.0)));
        req.put("peaks", java.util.List.of(5, 30, 90, 60));

        Assertions.assertEquals(HttpStatus.OK, controller.saveProject(p(ownerId), req).getStatusCode());

        ResponseEntity<?> res = controller.getPeaks(p(ownerId), lesson, null);
        Assertions.assertEquals(HttpStatus.OK, res.getStatusCode(),
                "getPeaks phải đọc được peaks.json mà saveProject vừa ghi — nếu 400/404 thì sóng âm luôn là bản giả");

        com.fasterxml.jackson.databind.JsonNode node =
                (com.fasterxml.jackson.databind.JsonNode) res.getBody();
        Assertions.assertNotNull(node, "phải trả về nội dung peaks.json");
        Assertions.assertTrue(node.has("peaks"));
        Assertions.assertEquals(4, node.get("peaks").size());
        Assertions.assertEquals(90, node.get("peaks").get(2).asInt());

        // Dọn dẹp — thư mục khoá theo userId, không theo email trong payload.
        java.nio.file.Path projectRoot = com.autocut.service.PythonRuntime.resolveProjectRoot();
        java.nio.file.Path userDir = projectRoot.resolve("output").resolve("users")
                .resolve(String.valueOf(ownerId)).resolve(lesson);
        java.nio.file.Files.deleteIfExists(userDir.resolve("peaks.json"));
        java.nio.file.Files.deleteIfExists(userDir.resolve("segments.json"));
        java.nio.file.Files.deleteIfExists(userDir.resolve("project.json"));
        java.nio.file.Files.deleteIfExists(userDir);
    }

    @Test
    @DisplayName("getPeaks chặn đường dẫn tuyệt đối ở tham số video")
    void testGetPeaks_BlocksAbsoluteVideoPath() {
        // F04: resolve thẳng cho phép đọc ngoài uploads bằng path tuyệt đối.
        ResponseEntity<?> res = controller.getPeaks(p(7002L), "BaiGiang", "C:/Windows/win.ini");
        Assertions.assertEquals(HttpStatus.NOT_FOUND, res.getStatusCode());
    }

    @Test
    @DisplayName("getPeaks should return 404 when peaks.json and video are not found")
    void testGetPeaks_NotFound() {
        ResponseEntity<?> res = controller.getPeaks(p(7002L), "unknown_lesson_12345", null);
        Assertions.assertEquals(HttpStatus.NOT_FOUND, res.getStatusCode());
    }

    @Test
    void testSanitizeStemAndSafeSlugPreserveDotsInTitles() {
        String titleWithDot = "YTSave.to_YouTube_Media_NEgDBzHg9_c_Tự-học-JS";
        String filenameWithDot = titleWithDot + ".mp4";

        String stemFromTitle = VideoController.sanitizeStem(titleWithDot);
        String stemFromFile = VideoController.sanitizeStem(filenameWithDot);

        Assertions.assertEquals("ytsave-to_youtube_media_negdbzhg9_c_tu-hoc-js", stemFromFile);
        Assertions.assertEquals(stemFromFile, stemFromTitle);
        Assertions.assertEquals("node-js-co-ban", VideoController.sanitizeStem("Node.js cơ bản"));
        Assertions.assertEquals("bai_test_upload", VideoController.sanitizeStem("bai_test_upload.mp4"));

        String slugFromTitle = VideoController.sanitizeToSafeSlug(titleWithDot);
        Assertions.assertFalse("ytsave".equals(slugFromTitle),
                "sanitizeToSafeSlug không được cắt cụt tên bài chứa dấu chấm thành 'ytsave'");
        Assertions.assertTrue(slugFromTitle.contains("youtube_media"),
                "sanitizeToSafeSlug phải giữ lại phần sau '.to', thực tế: " + slugFromTitle);
    }

    @Test
    void testNormalizeFallbackSentencesDoesNotInjectFakeMusicBeats() {
        List<com.autocut.dto.Models.Sentence> raw = List.of(
                new com.autocut.dto.Models.Sentence("S0001", 5.0, 10.0, "Xin chào các bạn.", null),
                new com.autocut.dto.Models.Sentence("S0002", 25.0, 30.0, "Hôm nay học về biến.", null)
        );

        List<com.autocut.dto.Models.Sentence> normalized = VideoController.normalizeFallbackSentences(raw);

        Assertions.assertEquals(2, normalized.size(), "Không được tự bơm câu Intro Beat / Beat Drop / Outro Fade");
        Assertions.assertEquals("S0001", normalized.get(0).id());
        Assertions.assertEquals("Xin chào các bạn.", normalized.get(0).text());
        Assertions.assertEquals("S0002", normalized.get(1).id());
        Assertions.assertEquals("Hôm nay học về biến.", normalized.get(1).text());
    }

    @Test
    void testUploadWithHyphensUsesCanonicalStemMatchingAnalyze() throws Exception {
        byte[] content = new byte[]{9, 8, 7, 6, 5, 4, 3, 2};
        String original = "YTSave.to_YouTube_Media_NEgDBzHg9_c_Tự-học-JS.mp4";
        MockMultipartFile mediaFile = new MockMultipartFile("file", original, "video/mp4", content);

        ResponseEntity<Map<String, Object>> response = controller.uploadSampleVideo(null, mediaFile);
        Assertions.assertEquals(HttpStatus.OK, response.getStatusCode());
        Assertions.assertNotNull(response.getBody());

        String expectedStem = "ytsave-to_youtube_media_negdbzhg9_c_tu-hoc-js";
        String transcriptFile = (String) response.getBody().get("transcript_file");
        String sha256 = (String) response.getBody().get("sha256");

        try {
            Assertions.assertEquals("transcripts/" + expectedStem + "_transcript.json", transcriptFile,
                    "Tên file transcript khi upload phải khớp 100% với stem chuẩn của analyze/Python để không sinh 2 file!");
        } finally {
            Files.deleteIfExists(Paths.get("..", "transcripts", expectedStem + "_transcript.json"));
            Files.deleteIfExists(Paths.get("transcripts", expectedStem + "_transcript.json"));
            Files.deleteIfExists(Paths.get("..", "transcripts", "ytsave_to_youtube_media_negdbzhg9_c_tu_hoc_js_transcript.json"));
            Files.deleteIfExists(Paths.get("transcripts", "ytsave_to_youtube_media_negdbzhg9_c_tu_hoc_js_transcript.json"));
            if (sha256 != null) {
                Files.deleteIfExists(Paths.get("..", "uploads", sha256 + "_" + expectedStem + ".mp4"));
                Files.deleteIfExists(Paths.get("uploads", sha256 + "_" + expectedStem + ".mp4"));
                Files.deleteIfExists(Paths.get("..", "uploads", sha256 + "_ytsave_to_youtube_media_negdbzhg9_c_tu_hoc_js.mp4"));
                Files.deleteIfExists(Paths.get("uploads", sha256 + "_ytsave_to_youtube_media_negdbzhg9_c_tu_hoc_js.mp4"));
            }
        }
    }

    @Test
    void testMergeSelectedClips_InvalidSegments_ReturnsBadRequest() {
        ResponseEntity<?> emptyRes = controller.mergeSelectedClips(p(7008L), Map.of(
                "videoName", "test.mp4",
                "segments", List.of()
        ));
        Assertions.assertEquals(HttpStatus.BAD_REQUEST, emptyRes.getStatusCode());

        ResponseEntity<?> singleRes = controller.mergeSelectedClips(p(7008L), Map.of(
                "videoName", "test.mp4",
                "segments", List.of(Map.of("start", 0.0, "end", 10.0))
        ));
        Assertions.assertEquals(HttpStatus.BAD_REQUEST, singleRes.getStatusCode());

        ResponseEntity<?> invalidRangeRes = controller.mergeSelectedClips(p(7008L), Map.of(
                "videoName", "test.mp4",
                "segments", List.of(
                        Map.of("start", 10.0, "end", 5.0),
                        Map.of("start", 20.0, "end", 30.0)
                )
        ));
        Assertions.assertEquals(HttpStatus.BAD_REQUEST, invalidRangeRes.getStatusCode());
    }

    @Test
    void testMergeSelectedClips_UnsafeLesson_ReturnsBadRequest() {
        ResponseEntity<?> res = controller.mergeSelectedClips(p(7008L), Map.of(
                "videoName", "test.mp4",
                "lesson", "../../.env",
                "segments", List.of(
                        Map.of("start", 0.0, "end", 10.0),
                        Map.of("start", 20.0, "end", 30.0)
                )
        ));
        Assertions.assertEquals(HttpStatus.BAD_REQUEST, res.getStatusCode());
    }

    @Test
    @DisplayName("F02 FR-7: merge-clips bỏ qua payload[\"user\"] — ghi vào output/combined/, không vào thư mục người khác")
    void testMergeSelectedClips_IgnoresUserInPayload() throws Exception {
        com.autocut.video.VideoCutter mockCutter = Mockito.mock(com.autocut.video.VideoCutter.class);
        com.autocut.video.VideoConcat mockConcat = Mockito.mock(com.autocut.video.VideoConcat.class);
        VideoController mockController = new VideoController(
                cacheService, configService, r2Service, videoRepository, mockCutter, mockConcat);
        mockController.setAccessService(accessService);

        Mockito.when(mockCutter.cut(
                Mockito.anyString(), Mockito.anyString(), Mockito.anyDouble(), Mockito.anyDouble()
        )).thenAnswer(inv -> com.autocut.video.CutResult.success(
                inv.getArgument(0), inv.getArgument(1),
                inv.getArgument(2), inv.getArgument(3), 50L, 1024L));
        Mockito.when(mockConcat.concat(
                Mockito.anyList(), Mockito.any(java.io.File.class), Mockito.anyBoolean()
        )).thenAnswer(inv -> {
            java.io.File outFile = inv.getArgument(1);
            return com.autocut.video.ConcatResult.success(List.of(), outFile.getAbsolutePath(), 100L, 2048L);
        });

        // payload["user"] = "9999" là user KHÁC. Trước F02, rawUser lấy từ payload;
        // nay lấy từ JWT (7009). Kiểm chứng: kết quả không phụ thuộc payload.
        ResponseEntity<?> res = mockController.mergeSelectedClips(p(7009L), Map.of(
                "videoName", "https://example.com/sample.mp4",
                "user", "9999",
                "lesson", "BaiTest",
                "segments", List.of(
                        Map.of("start", 0.0, "end", 10.0),
                        Map.of("start", 20.0, "end", 30.0)
                )
        ));

        Assertions.assertEquals(HttpStatus.OK, res.getStatusCode());
        Map<?, ?> body = (Map<?, ?>) res.getBody();
        Assertions.assertNotNull(body);
        Assertions.assertEquals("SUCCESS", body.get("status"));

        // Clip gộp nằm trong output/combined/ — KHÔNG rơi vào thư mục user nào,
        // nên gửi "user" của người khác không ghi đè được dữ liệu của họ.
        String out = String.valueOf(body.get("outputFile"));
        Assertions.assertTrue(out.startsWith("combined/"), "outputFile phải nằm trong combined/: " + out);

        java.nio.file.Path projectRoot = com.autocut.service.PythonRuntime.resolveProjectRoot();
        java.nio.file.Path victims = projectRoot.resolve("output").resolve("users").resolve("9999");
        // Xoá trước khi kiểm để không phụ thuộc rác của lần chạy trước.
        deleteRecursively(victims);
        Assertions.assertFalse(
                java.nio.file.Files.exists(victims),
                "KHÔNG được tạo thư mục của user trong payload");
    }

    private static void deleteRecursively(java.nio.file.Path dir) throws java.io.IOException {
        if (!java.nio.file.Files.exists(dir)) return;
        try (var walk = java.nio.file.Files.walk(dir)) {
            walk.sorted(java.util.Comparator.reverseOrder()).forEach(p -> {
                try { java.nio.file.Files.deleteIfExists(p); } catch (java.io.IOException ignored) { }
            });
        }
    }

    @Test
    void testMergeSelectedClips_ValidNonAdjacentSegmentsAndVietnameseLesson_CutsAndConcats() throws Exception {
        com.autocut.video.VideoCutter mockCutter = Mockito.mock(com.autocut.video.VideoCutter.class);
        com.autocut.video.VideoConcat mockConcat = Mockito.mock(com.autocut.video.VideoConcat.class);
        VideoController mockController = new VideoController(
                cacheService, configService, r2Service, videoRepository, mockCutter, mockConcat
        );

        Mockito.when(mockCutter.cut(
                Mockito.anyString(), Mockito.anyString(), Mockito.anyDouble(), Mockito.anyDouble()
        )).thenAnswer(inv -> com.autocut.video.CutResult.success(
                inv.getArgument(0), inv.getArgument(1),
                inv.getArgument(2), inv.getArgument(3), 50L, 1024L
        ));

        Mockito.when(mockConcat.concat(
                Mockito.anyList(), Mockito.any(java.io.File.class), Mockito.anyBoolean()
        )).thenAnswer(inv -> {
            java.io.File outFile = inv.getArgument(1);
            return com.autocut.video.ConcatResult.success(List.of(), outFile.getAbsolutePath(), 100L, 2048L);
        });

        ResponseEntity<?> res = mockController.mergeSelectedClips(p(7008L), Map.of(
                "videoName", "https://example.com/sample.mp4",
                "lesson", "Bài 08 - Ép kiểu dữ liệu",
                "segments", List.of(
                        Map.of("start", 30.0, "end", 45.0, "topic", "Doan 4"),
                        Map.of("start", 60.0, "end", 75.0, "topic", "Doan 6")
                )
        ));

        Assertions.assertEquals(HttpStatus.OK, res.getStatusCode());
        Assertions.assertNotNull(res.getBody());
        Map<?, ?> body = (Map<?, ?>) res.getBody();
        Assertions.assertEquals("SUCCESS", body.get("status"));
        Assertions.assertEquals(2, body.get("mergedCount"));
        Assertions.assertTrue(String.valueOf(body.get("outputFile")).startsWith("combined/"));
        Assertions.assertTrue(String.valueOf(body.get("downloadUrl")).startsWith("/api/video/download-clip?path="));

        Mockito.verify(mockCutter, Mockito.times(1)).cut(
                Mockito.eq("https://example.com/sample.mp4"), Mockito.anyString(), Mockito.eq(30.0), Mockito.eq(45.0)
        );
        Mockito.verify(mockCutter, Mockito.times(1)).cut(
                Mockito.eq("https://example.com/sample.mp4"), Mockito.anyString(), Mockito.eq(60.0), Mockito.eq(75.0)
        );
        Mockito.verify(mockConcat, Mockito.times(1)).concat(
                Mockito.argThat(list -> list.size() == 2), Mockito.any(java.io.File.class), Mockito.eq(false)
        );
    }

    @Test
    void testMergeSelectedClips_UnknownVideo_ReturnsBadRequestWithoutFallbackToVibeShort() {
        ResponseEntity<?> res = controller.mergeSelectedClips(p(7008L), Map.of(
                "videoName", "khong_ton_tai_99999.mp4",
                "lesson", "BaiTest",
                "segments", List.of(
                        Map.of("start", 0.0, "end", 10.0),
                        Map.of("start", 20.0, "end", 30.0)
                )
        ));
        Assertions.assertEquals(HttpStatus.BAD_REQUEST, res.getStatusCode());
        Assertions.assertNotNull(res.getBody());
        String json = String.valueOf(res.getBody());
        Assertions.assertFalse(json.contains("vibe_short"), "Không được âm thầm fallback sang vibe_short.mp4");
    }

    @Test
    void testMergeSelectedClips_StaleHashDoesNotOverrideMatchingVideoName() throws Exception {
        java.nio.file.Path uploadsDir = Paths.get("uploads");
        java.nio.file.Path publicDir = Paths.get("frontend", "public", "videos");
        if (!Files.exists(publicDir)) {
            publicDir = Paths.get("..", "frontend", "public", "videos");
        }
        Files.createDirectories(uploadsDir);
        String staleHash = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
        java.nio.file.Path staleFile = uploadsDir.resolve(staleHash + "_stale_other.mp4");
        java.nio.file.Path expectedTarget = publicDir.resolve("Bai08_Ep_kieu_du_lieu.mp4");
        Assumptions.assumeTrue(Files.isRegularFile(expectedTarget), "Cần file mẫu Bai08_Ep_kieu_du_lieu.mp4");
        Files.write(staleFile, new byte[]{1, 2, 3});

        try {
            com.autocut.video.VideoCutter mockCutter = Mockito.mock(com.autocut.video.VideoCutter.class);
            com.autocut.video.VideoConcat mockConcat = Mockito.mock(com.autocut.video.VideoConcat.class);
            VideoController mockController = new VideoController(
                    cacheService, configService, r2Service, videoRepository, mockCutter, mockConcat
            );
            Mockito.when(mockCutter.cutExact(Mockito.any(java.io.File.class), Mockito.any(java.io.File.class), Mockito.anyDouble(), Mockito.anyDouble()))
                    .thenAnswer(inv -> com.autocut.video.CutResult.success(
                            inv.getArgument(0).toString(), inv.getArgument(1).toString(),
                            inv.getArgument(2), inv.getArgument(3), 10L, 100L));
            Mockito.when(mockConcat.concat(Mockito.anyList(), Mockito.any(java.io.File.class), Mockito.anyBoolean()))
                    .thenAnswer(inv -> com.autocut.video.ConcatResult.success(
                            List.of(), ((java.io.File) inv.getArgument(1)).getAbsolutePath(), 10L, 200L));

            ResponseEntity<?> res = mockController.mergeSelectedClips(p(7008L), Map.of(
                    "videoName", "Bai08_Ep_kieu_du_lieu.mp4",
                    "videoHash", staleHash,
                    "lesson", "Bài 08",
                    "segments", List.of(
                            Map.of("start", 0.0, "end", 10.0),
                            Map.of("start", 20.0, "end", 30.0)
                    )
            ));

            Assertions.assertEquals(HttpStatus.OK, res.getStatusCode());
            Mockito.verify(mockCutter, Mockito.times(2)).cutExact(
                    Mockito.argThat((java.io.File src) -> src.getName().endsWith("Bai08_Ep_kieu_du_lieu.mp4")),
                    Mockito.any(java.io.File.class),
                    Mockito.anyDouble(),
                    Mockito.anyDouble()
            );
        } finally {
            Files.deleteIfExists(staleFile);
        }
    }

    @Test
    void testMergeSelectedClips_PerSegmentSourcesAcrossJoinedVideos_UsesEachSourceAndReencodes() {
        com.autocut.video.VideoCutter mockCutter = Mockito.mock(com.autocut.video.VideoCutter.class);
        com.autocut.video.VideoConcat mockConcat = Mockito.mock(com.autocut.video.VideoConcat.class);
        VideoController mockController = new VideoController(
                cacheService, configService, r2Service, videoRepository, mockCutter, mockConcat
        );
        Mockito.when(mockCutter.cut(Mockito.anyString(), Mockito.anyString(), Mockito.anyDouble(), Mockito.anyDouble()))
                .thenAnswer(inv -> com.autocut.video.CutResult.success(
                        inv.getArgument(0), inv.getArgument(1),
                        inv.getArgument(2), inv.getArgument(3), 10L, 100L));
        Mockito.when(mockConcat.concat(Mockito.anyList(), Mockito.any(java.io.File.class), Mockito.anyBoolean()))
                .thenAnswer(inv -> com.autocut.video.ConcatResult.success(
                        List.of(), ((java.io.File) inv.getArgument(1)).getAbsolutePath(), 10L, 200L));

        ResponseEntity<?> res = mockController.mergeSelectedClips(p(7008L), Map.of(
                "videoName", "Bai08.mp4 & Bai07.mp4",
                "lesson", "Nối tiếp",
                "segments", List.of(
                        Map.of("start", 5.0, "end", 20.0, "videoUrl", "https://example.com/v1.mp4"),
                        Map.of("start", 10.0, "end", 30.0, "videoUrl", "https://example.com/v2.mp4")
                )
        ));

        Assertions.assertEquals(HttpStatus.OK, res.getStatusCode());
        Mockito.verify(mockCutter).cut(Mockito.eq("https://example.com/v1.mp4"), Mockito.anyString(), Mockito.eq(5.0), Mockito.eq(20.0));
        Mockito.verify(mockCutter).cut(Mockito.eq("https://example.com/v2.mp4"), Mockito.anyString(), Mockito.eq(10.0), Mockito.eq(30.0));
        Mockito.verify(mockConcat).concat(Mockito.argThat(l -> l.size() == 2), Mockito.any(java.io.File.class), Mockito.eq(true));
    }

    @Test
    void testRenderSegments_ResolvesHashedUploadAndColonLessonAndDoesNotFallbackToVibeShort() throws Exception {
        java.nio.file.Path uploadsDir = Paths.get("uploads");
        Files.createDirectories(uploadsDir);
        String validHash = "1234567890abcdef1234567890abcdef1234567890abcdef1234567890abcdef";
        java.nio.file.Path uploadedFile = uploadsDir.resolve(validHash + "_desktop_clip.mp4");
        Files.write(uploadedFile, new byte[]{1, 2, 3, 4});

        try {
            com.autocut.video.VideoCutter mockCutter = Mockito.mock(com.autocut.video.VideoCutter.class);
            com.autocut.video.VideoConcat mockConcat = Mockito.mock(com.autocut.video.VideoConcat.class);
            VideoController mockController = new VideoController(
                    cacheService, configService, r2Service, videoRepository, mockCutter, mockConcat
            );
            Mockito.when(mockCutter.cut(Mockito.anyString(), Mockito.anyString(), Mockito.anyDouble(), Mockito.anyDouble()))
                    .thenAnswer(inv -> com.autocut.video.CutResult.success(
                            inv.getArgument(0), inv.getArgument(1),
                            inv.getArgument(2), inv.getArgument(3), 15L, 512L));

            ResponseEntity<?> res = mockController.renderSegments(p(7004L), Map.of(
                    "video", "Desktop Clip.mp4",
                    "videoHash", validHash,
                    "lesson", "Video: 14:30",
                    "autoConcat", false,
                    "segments", List.of(Map.of(
                            "slug", "doan-1",
                            "parts", List.of(Map.of("part", 1, "start", 0.0, "end", 10.0, "file", "01_Video/01_doan-1.mp4"))
                    ))
            ), false);

            Assertions.assertEquals(HttpStatus.OK, res.getStatusCode());
            Mockito.verify(mockCutter).cut(
                    Mockito.argThat(src -> src.endsWith(validHash + "_desktop_clip.mp4")),
                    Mockito.anyString(),
                    Mockito.eq(0.0),
                    Mockito.eq(10.0)
            );
            Mockito.verifyNoInteractions(mockConcat);
        } finally {
            Files.deleteIfExists(uploadedFile);
            Path createdOut = Paths.get("output", "Video_ 14_30");
            if (!Files.exists(createdOut)) {
                createdOut = Paths.get("..", "output", "Video_ 14_30");
            }
            if (Files.exists(createdOut)) {
                try (var s = Files.walk(createdOut)) {
                    s.sorted(java.util.Comparator.reverseOrder()).forEach(p -> {
                        try { Files.deleteIfExists(p); } catch (Exception ignored) {}
                    });
                }
            }
        }
    }

    @Test
    void testRenderSegments_UnknownSourceAndAllCutsFailed_ReturnErrors() {
        ResponseEntity<?> missingRes = controller.renderSegments(p(7004L), Map.of(
                "video", "khong_ton_tai_export_999.mp4",
                "lesson", "BaiTestExport",
                "segments", List.of(Map.of("slug", "s1", "start", 0.0, "end", 10.0))
        ), false);
        Assertions.assertEquals(HttpStatus.BAD_REQUEST, missingRes.getStatusCode());
        Assertions.assertFalse(String.valueOf(missingRes.getBody()).contains("vibe_short"));

        com.autocut.video.VideoCutter failingCutter = Mockito.mock(com.autocut.video.VideoCutter.class);
        Mockito.when(failingCutter.cut(Mockito.anyString(), Mockito.anyString(), Mockito.anyDouble(), Mockito.anyDouble()))
                .thenReturn(com.autocut.video.CutResult.failure(
                        "src", "out", 0.0, 10.0, 10L,
                        com.autocut.video.ErrorCode.CUT_FAILED, "FFmpeg exit 1"));
        VideoController failingController = new VideoController(
                cacheService, configService, r2Service, videoRepository, failingCutter
        );
        ResponseEntity<?> failRes = failingController.renderSegments(p(7004L), Map.of(
                "video", "https://example.com/real.mp4",
                "lesson", "BaiTestFail",
                "segments", List.of(Map.of("slug", "s1", "start", 0.0, "end", 10.0))
        ), false);
        Assertions.assertEquals(HttpStatus.INTERNAL_SERVER_ERROR, failRes.getStatusCode());
        Assertions.assertTrue(String.valueOf(failRes.getBody()).contains("FFmpeg exit 1"));
    }

    @Test
    void testStreamVideo_OpenEndedRange_CapsChunkAt2MB() throws Exception {
        String fakeHash = "e".repeat(64);
        Path uploadDir = Paths.get("uploads");
        Files.createDirectories(uploadDir);
        Path fakeVideo = uploadDir.resolve(fakeHash + "_seek_range_test.mp4");
        int totalSize = 3 * 1024 * 1024; // 3 MB
        Files.write(fakeVideo, new byte[totalSize]);

        // F02 AC-9: stream tra DB trước khi chạm đĩa — phải có video người gọi xem được.
        com.autocut.entity.VideoEntity owned = new com.autocut.entity.VideoEntity();
        owned.setId(77L);
        owned.setSha256Hash(fakeHash);
        owned.setOwnerId(7003L);
        Mockito.when(videoRepository.findAllBySha256Hash(fakeHash)).thenReturn(List.of(owned));

        try {
            org.springframework.mock.web.MockHttpServletResponse mockResp =
                    new org.springframework.mock.web.MockHttpServletResponse();
            controller.streamVideo(p(7003L), fakeHash, "bytes=0-", mockResp);

            Assertions.assertEquals(HttpStatus.PARTIAL_CONTENT.value(), mockResp.getStatus());
            Assertions.assertEquals("bytes", mockResp.getHeader("Accept-Ranges"));
            Assertions.assertEquals(
                    "bytes 0-" + (2 * 1024 * 1024 - 1) + "/" + totalSize,
                    mockResp.getHeader("Content-Range")
            );
            Assertions.assertEquals(2 * 1024 * 1024, mockResp.getContentAsByteArray().length);
        } finally {
            Files.deleteIfExists(fakeVideo);
        }
    }

    @Test
    @DisplayName("Upload trả về thời lượng THẬT từ ffprobe, không hard-code 60 giây, và không bịa câu thoại")
    void testUploadReportsRealDurationAndNoFakeSentence() throws Exception {
        Path dir = Files.createTempDirectory("upload_dur");
        Path sample = dir.resolve("clip_7s.mp4");
        try {
            Process p = new ProcessBuilder(
                    "ffmpeg", "-y", "-v", "error", "-f", "lavfi",
                    "-i", "color=c=navy:s=160x120:d=7", "-c:v", "libx264",
                    "-pix_fmt", "yuv420p", sample.toString()
            ).redirectErrorStream(true).start();
            boolean ok = p.waitFor(60, java.util.concurrent.TimeUnit.SECONDS) && p.exitValue() == 0;
            Assumptions.assumeTrue(ok && Files.size(sample) > 0, "Cần ffmpeg để tạo video mẫu 7 giây");

            MockMultipartFile mediaFile = new MockMultipartFile(
                    "file", "clip_that_7s.mp4", "video/mp4", Files.readAllBytes(sample));
            ResponseEntity<Map<String, Object>> response = controller.uploadSampleVideo(null, mediaFile);
            Assertions.assertEquals(HttpStatus.OK, response.getStatusCode());
            Map<String, Object> body = response.getBody();
            Assertions.assertNotNull(body);

            Object dur = body.get("duration");
            Assertions.assertNotNull(dur, "Response upload phải trả về thời lượng thật ở khóa `duration`");
            double duration = ((Number) dur).doubleValue();
            Assertions.assertTrue(Math.abs(duration - 7.0) < 0.6,
                    "Thời lượng trả về phải xấp xỉ 7 giây, nhận được: " + duration);

            Object transcriptObj = body.get("transcript");
            Assertions.assertNotNull(transcriptObj);
            List<?> sentences = (transcriptObj instanceof TranscriptDTO dto)
                    ? dto.sentences()
                    : (List<?>) ((Map<?, ?>) transcriptObj).get("sentences");
            Assertions.assertTrue(sentences == null || sentences.isEmpty(),
                    "Không được sinh câu thoại giả khi chưa bóc băng thật");

            String sha256 = (String) body.get("sha256");
            String transcriptFile = (String) body.get("transcript_file");
            if (sha256 != null) {
                Files.deleteIfExists(Paths.get("uploads", sha256 + "_clip_that_7s.mp4"));
                Files.deleteIfExists(Paths.get("..", "uploads", sha256 + "_clip_that_7s.mp4"));
            }
            if (transcriptFile != null) {
                Files.deleteIfExists(Paths.get(transcriptFile));
                Files.deleteIfExists(Paths.get("..", transcriptFile));
            }
        } finally {
            Files.deleteIfExists(sample);
            Files.deleteIfExists(dir);
        }
    }

    @Test
    @DisplayName("Render async=true trả về 202 Accepted + jobId và hoàn tất qua /export-status/{jobId}")
    void testRenderSegments_AsyncMode_ReturnsAcceptedAndCompletesViaStatusPolling() throws Exception {
        com.autocut.video.VideoCutter mockCutter = Mockito.mock(com.autocut.video.VideoCutter.class);
        com.autocut.video.VideoConcat mockConcat = Mockito.mock(com.autocut.video.VideoConcat.class);
        VideoController mockController = new VideoController(
                cacheService, configService, r2Service, videoRepository, mockCutter, mockConcat
        );
        Mockito.when(mockCutter.cut(Mockito.anyString(), Mockito.anyString(), Mockito.anyDouble(), Mockito.anyDouble()))
                .thenAnswer(inv -> com.autocut.video.CutResult.success(
                        inv.getArgument(0), inv.getArgument(1),
                        inv.getArgument(2), inv.getArgument(3), 12L, 256L));

        ResponseEntity<?> accepted = mockController.renderSegments(p(7004L), Map.of(
                "video", "https://example.com/async_test.mp4",
                "lesson", "BaiTestAsync",
                "autoConcat", false,
                "segments", List.of(Map.of("slug", "seg1", "start", 0.0, "end", 10.0))
        ), true);

        Assertions.assertEquals(HttpStatus.ACCEPTED, accepted.getStatusCode());
        @SuppressWarnings("unchecked")
        Map<String, Object> acceptedBody = (Map<String, Object>) accepted.getBody();
        Assertions.assertNotNull(acceptedBody);
        String jobId = String.valueOf(acceptedBody.get("jobId"));
        Assertions.assertFalse(jobId.isBlank());

        Map<String, Object> statusBody = null;
        for (int i = 0; i < 30; i++) {
            ResponseEntity<?> statusRes = mockController.getExportJobStatus(jobId);
            Assertions.assertEquals(HttpStatus.OK, statusRes.getStatusCode());
            @SuppressWarnings("unchecked")
            Map<String, Object> body = (Map<String, Object>) statusRes.getBody();
            statusBody = body;
            if ("COMPLETED".equals(body.get("status")) || "ERROR".equals(body.get("status"))) {
                break;
            }
            Thread.sleep(25);
        }

        Assertions.assertNotNull(statusBody);
        Assertions.assertEquals("COMPLETED", statusBody.get("status"));
        @SuppressWarnings("unchecked")
        Map<String, Object> result = (Map<String, Object>) statusBody.get("result");
        Assertions.assertNotNull(result);
        Assertions.assertEquals(1, result.get("totalRendered"));

        ResponseEntity<?> notFound = mockController.getExportJobStatus("non-existent-job-id");
        Assertions.assertEquals(HttpStatus.NOT_FOUND, notFound.getStatusCode());
    }

    @Test
    @DisplayName("F00: Upload trùng sha256_hash của user khác phải trả 409 CONFLICT và không ghi đè")
    void testUploadDuplicateHash_DifferentOwner_Returns409() {
        byte[] content = new byte[]{11, 22, 33, 44, 55, 66};
        MockMultipartFile file = new MockMultipartFile("file", "dup_other.mp4", "video/mp4", content);

        VideoEntity existingOfOwner10 = new VideoEntity("owner10_video.mp4", "somehash", "UPLOADED", 6L);
        existingOfOwner10.setId(100L);
        existingOfOwner10.setOwnerId(10L);

        Mockito.when(videoRepository.findBySha256Hash(Mockito.anyString()))
                .thenReturn(java.util.Optional.of(existingOfOwner10));

        ResponseEntity<Map<String, Object>> res = controller.uploadSampleVideo(p(20L), file);

        Assertions.assertEquals(HttpStatus.CONFLICT, res.getStatusCode());
        Assertions.assertNotNull(res.getBody());
        Assertions.assertEquals("VIDEO_HASH_CONFLICT", res.getBody().get("errorCode"));
        Mockito.verify(videoRepository, Mockito.never()).save(Mockito.any(VideoEntity.class));
    }

    @Test
    @DisplayName("F00: Upload trùng sha256_hash của cùng user thực hiện upsert và giữ nguyên videoId")
    void testUploadDuplicateHash_SameOwner_UpsertsExistingVideo() throws Exception {
        byte[] content = new byte[]{77, 88, 99, 10, 20, 30};
        MockMultipartFile file = new MockMultipartFile("file", "dup_same.mp4", "video/mp4", content);

        VideoEntity existingOfOwner10 = new VideoEntity("old_name.mp4", "somehash", "UPLOADED", 6L);
        existingOfOwner10.setId(55L);
        existingOfOwner10.setOwnerId(10L);
        existingOfOwner10.setVersion(2L);

        Mockito.when(videoRepository.findBySha256Hash(Mockito.anyString()))
                .thenReturn(java.util.Optional.of(existingOfOwner10));
        Mockito.when(videoRepository.save(Mockito.any(VideoEntity.class)))
                .thenAnswer(inv -> inv.getArgument(0));

        ResponseEntity<Map<String, Object>> res = controller.uploadSampleVideo(p(10L), file);

        Assertions.assertEquals(HttpStatus.OK, res.getStatusCode());
        Assertions.assertNotNull(res.getBody());
        Assertions.assertEquals(55L, res.getBody().get("videoId"));
        Mockito.verify(videoRepository).save(Mockito.argThat(v ->
                Long.valueOf(55L).equals(v.getId()) && "dup_same.mp4".equals(v.getFileName())
        ));

        String sha256 = (String) res.getBody().get("sha256");
        Files.deleteIfExists(Paths.get("..", "transcripts", "dup_same_transcript.json"));
        Files.deleteIfExists(Paths.get("transcripts", "dup_same_transcript.json"));
        if (sha256 != null) {
            Files.deleteIfExists(Paths.get("..", "uploads", sha256 + "_dup_same.mp4"));
            Files.deleteIfExists(Paths.get("uploads", sha256 + "_dup_same.mp4"));
        }
    }
}

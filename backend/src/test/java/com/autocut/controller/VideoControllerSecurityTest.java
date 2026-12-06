package com.autocut.controller;

import com.autocut.repository.VideoRepository;
import com.autocut.service.CacheService;
import com.autocut.service.CloudflareR2Service;
import com.autocut.service.ConfigService;
import com.autocut.video.ConcatResult;
import com.autocut.video.VideoConcat;
import com.autocut.video.VideoCutter;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * F04 — Kiểm tra bốn lỗ hổng đường dẫn qua đúng tầng HTTP.
 *
 * <p>Test gọi MockMvc nên đi qua đúng chuỗi: tham số → Spring → controller →
 * {@code SafePaths}. Không mock {@code SafePaths} để tránh trường hợp test xanh
 * mà lỗ hổng vẫn còn.
 */
class VideoControllerSecurityTest {

    @TempDir
    Path tmp;

    private Path outputRoot;
    private Path uploadsRoot;
    private VideoConcat videoConcat;
    private MockMvc mvc;
    private com.autocut.auth.AccessService accessService;
    private com.autocut.repository.VideoRepository videoRepository;
    private CacheService cacheService;

    @BeforeEach
    void setUp(@TempDir Path tempDir) throws Exception {
        tmp = tempDir;
        outputRoot = Files.createDirectories(tempDir.resolve("output"));
        uploadsRoot = Files.createDirectories(tempDir.resolve("uploads"));

        ConfigService config = Mockito.mock(ConfigService.class);
        Mockito.when(config.getEnv(Mockito.anyString(), Mockito.any()))
                .thenReturn(null);
        Mockito.when(config.getEnv(Mockito.eq("STORAGE_OUTPUT_DIR"), Mockito.any()))
                .thenReturn(outputRoot.toString());
        Mockito.when(config.getEnv(Mockito.eq("STORAGE_UPLOADS_DIR"), Mockito.any()))
                .thenReturn(uploadsRoot.toString());

        videoConcat = Mockito.mock(VideoConcat.class);
        Mockito.when(videoConcat.concat(Mockito.anyList(), Mockito.any(File.class), Mockito.anyBoolean()))
                .thenAnswer(call -> ConcatResult.success(
                        List.of(),
                        ((File) call.getArgument(1)).getAbsolutePath(),
                        1L,
                        10L));

        accessService = Mockito.mock(com.autocut.auth.AccessService.class);
        videoRepository = Mockito.mock(com.autocut.repository.VideoRepository.class);
        cacheService = Mockito.mock(CacheService.class);
        VideoController controller = new VideoController(
                cacheService,
                config,
                Mockito.mock(CloudflareR2Service.class),
                videoRepository,
                Mockito.mock(VideoCutter.class),
                videoConcat);
        controller.setAccessService(accessService);

        mvc = MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new GlobalExceptionHandler())
                // F02 FR-7: controller lấy khoá thư mục từ AuthPrincipal (JWT) chứ
                // không từ ?user= nữa. Standalone MockMvc không có security filter
                // nên phải tự cấp principal cho tham số @AuthenticationPrincipal.
                .setCustomArgumentResolvers(new FixedPrincipalResolver(TEST_USER_A))
                .build();
    }

    /** userId dùng cho các request "của chính mình". */
    private static final long TEST_USER_A = 9501L;

    /** Cấp một AuthPrincipal cố định để test HTTP đi qua được bước lấy khoá thư mục. */
    private static final class FixedPrincipalResolver
            implements org.springframework.web.method.support.HandlerMethodArgumentResolver {

        private final long userId;

        FixedPrincipalResolver(long userId) {
            this.userId = userId;
        }

        @Override
        public boolean supportsParameter(org.springframework.core.MethodParameter parameter) {
            return com.autocut.auth.AuthPrincipal.class.equals(parameter.getParameterType());
        }

        @Override
        public Object resolveArgument(org.springframework.core.MethodParameter parameter,
                                      org.springframework.web.method.support.ModelAndViewContainer mav,
                                      org.springframework.web.context.request.NativeWebRequest request,
                                      org.springframework.web.bind.support.WebDataBinderFactory binderFactory) {
            return new com.autocut.auth.AuthPrincipal(
                    userId, "user" + userId + "@test.local", "INSTRUCTOR", false, "jti-" + userId);
        }
    }

    // ------------------------------------------------ 1. download-clip (đọc tuỳ ý)

    @Test
    @DisplayName("download-clip từ chối mọi đường dẫn thoát khỏi thư mục output")
    void downloadClipRejectsEscapingPaths() throws Exception {
        String sep = java.io.File.separator;
        String[] vectors = {
                ".." + sep + ".env",
                ".." + sep + ".." + sep + ".env",
                "/etc/passwd",
                "\\\\server\\share\\key.txt"
        };
        for (String path : vectors) {
            mvc.perform(get("/api/video/download-clip").param("path", path))
                    .andExpect(status().isBadRequest());
        }
    }

    @Test
    @DisplayName("download-clip chặn cả dạng URL-encode (?path=..%2F.env)")
    void downloadClipRejectsUrlEncodedTraversal() throws Exception {
        // MockMvc không giải mã %2F trong query string, còn Tomcat thật thì chặn
        // encoded slash trước khi vào controller. Vì vậy ở đây chỉ khẳng định
        // điều quan trọng nhất: không bao giờ trả về 200 cho dạng này.
        // Dạng đã giải mã ("../.env") được phủ bởi test tham số ở trên.
        mvc.perform(get("/api/video/download-clip?path=..%2F.env"))
                .andExpect(status().is4xxClientError());
    }

    @Test
    @DisplayName("download-clip không trả tệp .env dù nó nằm trong thư mục output")
    void downloadClipRejectsNonWhitelistedExtension() throws Exception {
        // Đặt ngay trong thư mục của người gọi: 404 ở đây là do chặn đuôi tệp,
        // không phải do ra ngoài phạm vi (đã có test khác lo việc đó).
        Path userDir = Files.createDirectories(
                outputRoot.resolve("users").resolve(String.valueOf(TEST_USER_A)));
        Files.writeString(userDir.resolve("gizli.env"), "GEMINI_API_KEY=bi-mat");

        mvc.perform(get("/api/video/download-clip").param("path", "gizli.env"))
                .andExpect(status().isBadRequest());
    }

    @Test
    @DisplayName("AC-8: clip hợp lệ trong thư mục output vẫn tải được")
    void downloadClipStillServesValidClip() throws Exception {
        // F02 FR-7: clip phải nằm trong output/users/<userId của người gọi>.
        Path userDir = Files.createDirectories(
                outputRoot.resolve("users").resolve(String.valueOf(TEST_USER_A)));
        Files.write(userDir.resolve("clip_01.mp4"), new byte[]{1, 2, 3});

        mvc.perform(get("/api/video/download-clip").param("path", "clip_01.mp4"))
                .andExpect(status().isOk());
    }

    @Test
    @DisplayName("AC-8: frontend cũ gửi đường dẫn tuyệt đối trong output vẫn chạy")
    void downloadClipAcceptsAbsolutePathInsideRoot() throws Exception {
        Path userDir = Files.createDirectories(
                outputRoot.resolve("users").resolve(String.valueOf(TEST_USER_A)));
        Path clip = Files.write(userDir.resolve("clip_02.mp4"), new byte[]{1, 2, 3});

        mvc.perform(get("/api/video/download-clip").param("path", clip.toAbsolutePath().toString()))
                .andExpect(status().isOk());
    }

    @Test
    @DisplayName("F02 FR-7: download-clip KHÔNG tải được clip của người khác")
    void downloadClipCannotReadOtherUsersClip() throws Exception {
        Path foreignDir = Files.createDirectories(
                outputRoot.resolve("users").resolve("9999"));
        Files.write(foreignDir.resolve("bi_mat.mp4"), new byte[]{5, 5, 5});

        mvc.perform(get("/api/video/download-clip").param("path", "bi_mat.mp4"))
                .andExpect(status().isNotFound());

        // Đường dẫn tuyệt đối trỏ sang thư mục người khác cũng bị chặn.
        mvc.perform(get("/api/video/download-clip")
                        .param("path", "users/9999/bi_mat.mp4"))
                .andExpect(status().isNotFound());
    }

    // ------------------------------------------------ 2. download-zip (nén dự án)

    @ParameterizedTest(name = "download-zip chặn lesson: {0}")
    @ValueSource(strings = {"../..", "../../", "..\\..", "a/b", "."})
    @DisplayName("download-zip từ chối lesson không phải slug")
    void downloadZipRejectsTraversalLesson(String lesson) throws Exception {
        mvc.perform(get("/api/video/download-zip").param("lesson", lesson))
                .andExpect(status().isBadRequest());
    }

    @Test
    @DisplayName("download-zip vẫn nén được bài học bình thường")
    void downloadZipStillWorksForValidLesson() throws Exception {
        Path lessonDir = Files.createDirectories(
                outputRoot.resolve("users").resolve(String.valueOf(TEST_USER_A)).resolve("Bai05_VongLap"));
        Files.write(lessonDir.resolve("clip_01.mp4"), new byte[]{1, 2, 3});

        mvc.perform(get("/api/video/download-zip").param("lesson", "Bai05_VongLap"))
                .andExpect(status().isOk());
    }

    @Test
    @DisplayName("download-zip nén được bài học có tên tiếng Việt, khoảng trắng, ngoặc")
    void downloadZipAcceptsVietnameseLessonName() throws Exception {
        String lesson = "Bài giảng Lập trình Web Full khóa (2 Giờ - Vibe-Coding-4.mp4)";
        Path lessonDir = Files.createDirectories(
                outputRoot.resolve("users").resolve(String.valueOf(TEST_USER_A)).resolve(lesson));
        Files.write(lessonDir.resolve("clip_01.mp4"), new byte[]{1, 2, 3});

        mvc.perform(get("/api/video/download-zip")
                        .param("lesson", lesson))
                .andExpect(status().isOk());
    }

    @Test
    @DisplayName("download-zip với tham số paths chỉ nén đúng các clip được chọn và chặn đường dẫn ngoài output")
    void downloadZipWithSelectedPathsFiltersAndRejectsTraversal() throws Exception {
        Path lessonDir = Files.createDirectories(
                outputRoot.resolve("users").resolve(String.valueOf(TEST_USER_A)).resolve("Bai08"));
        Files.write(lessonDir.resolve("clip_01.mp4"), new byte[]{1, 2, 3});
        Files.write(lessonDir.resolve("clip_02.mp4"), new byte[]{4, 5, 6});

        byte[] zipBytes = mvc.perform(get("/api/video/download-zip")
                        .param("lesson", "Bai08")
                        .param("paths", "users/" + TEST_USER_A + "/Bai08/clip_02.mp4"))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsByteArray();

        try (java.util.zip.ZipInputStream zis = new java.util.zip.ZipInputStream(new java.io.ByteArrayInputStream(zipBytes))) {
            java.util.List<String> names = new java.util.ArrayList<>();
            java.util.zip.ZipEntry entry;
            while ((entry = zis.getNextEntry()) != null) {
                names.add(entry.getName());
            }
            Assertions.assertEquals(List.of("clip_02.mp4"), names);
        }

        mvc.perform(get("/api/video/download-zip")
                        .param("lesson", "Bai08")
                        .param("paths", "../.env"))
                .andExpect(status().isBadRequest());
    }

    @Test
    @DisplayName("render nhận tên bài học tiếng Việt thay vì chặn 400")
    void renderAcceptsVietnameseLessonName() throws Exception {
        String body = "{\"video\":\"v.mp4\",\"lesson\":\"Bài giảng Lập trình Web (2 Giờ)\",\"segments\":[]}";

        mvc.perform(post("/api/video/render")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isOk());
    }

    @Test
    @DisplayName("render vẫn chặn lesson thoát khỏi thư mục output")
    void renderStillRejectsTraversalLesson() throws Exception {
        String body = "{\"video\":\"v.mp4\",\"lesson\":\"../..\",\"segments\":[]}";

        mvc.perform(post("/api/video/render")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isBadRequest());
    }

    // ------------------------------------------------ 3+4. ghép video (đọc & ghi)

    @Test
    @DisplayName("concat từ chối clip nằm ngoài thư mục output")
    void concatRejectsClipOutsideRoot() throws Exception {
        String body = "{\"clips\":[\"../../../etc/passwd\"]}";

        mvc.perform(post("/api/video/concat")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isBadRequest());
    }

    @Test
    @DisplayName("concat bỏ qua 'output' do client gửi, không ghi đè tệp ngoài")
    void concatIgnoresClientSuppliedOutputPath() throws Exception {
        Path clip = Files.write(outputRoot.resolve("clip_01.mp4"), new byte[]{1, 2, 3});
        Path target = tmp.resolve("bi-ghi-de.mp4");

        String body = "{\"clips\":[\"" + clip.toString().replace("\\", "\\\\") + "\"],"
                + "\"output\":\"" + target.toString().replace("\\", "\\\\") + "\"}";

        mvc.perform(post("/api/video/concat")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isOk());

        Assertions.assertFalse(Files.exists(target),
                "Không được ghi vào đường dẫn client chỉ định: " + target);

        ArgumentCaptor<File> captured = ArgumentCaptor.forClass(File.class);
        Mockito.verify(videoConcat)
                .concat(Mockito.anyList(), captured.capture(), Mockito.anyBoolean());

        Assertions.assertTrue(captured.getValue().toPath().startsWith(outputRoot),
                "Tệp ghép phải nằm trong thư mục output, thực tế: " + captured.getValue());
    }

    // ------------------------------------------------ 5. stream theo mã băm

    @ParameterizedTest(name = "stream chặn hash: ''{0}''")
    @ValueSource(strings = {
            "a",
            "abc",
            "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
            "zzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzz"
    })
    @DisplayName("stream từ chối mã hash không đúng 64 ký tự hex")
    void streamRejectsInvalidHash(String hash) throws Exception {
        mvc.perform(get("/api/video/stream/" + hash))
                .andExpect(status().isBadRequest());
    }

    @Test
    @DisplayName("stream phát được tệp đã upload theo định dạng <hash>_<ten_file>.mp4")
    void streamServesUploadedVideoWithHashPrefixFilename() throws Exception {
        String validHash = "0f1b867ff583f404f58fbfc305eb0dfbf4dc544c812351393d5e0bb526f175b8";
        Files.write(uploadsRoot.resolve(validHash + "_download.mp4"), new byte[]{0, 1, 2, 3});

        // F02 AC-9: stream chỉ phục vụ khi người gọi có quyền VIEW trên một video
        // mang hash đó. Test này cấp cho người gọi một video sở hữu mang hash trên.
        com.autocut.entity.VideoEntity owned = new com.autocut.entity.VideoEntity();
        owned.setId(1L);
        owned.setSha256Hash(validHash);
        owned.setOwnerId(TEST_USER_A);
        Mockito.when(videoRepository.findAllBySha256Hash(validHash))
                .thenReturn(List.of(owned));
        Mockito.when(accessService.visibleOnly(Mockito.any(), Mockito.anyCollection()))
                .thenReturn(List.of(owned));

        mvc.perform(get("/api/video/stream/" + validHash))
                .andExpect(status().isOk());

        String otherHash = "ffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffff";
        Mockito.when(videoRepository.findAllBySha256Hash(otherHash))
                .thenReturn(List.of());
        mvc.perform(get("/api/video/stream/" + otherHash))
                .andExpect(status().isNotFound());
    }

    @Test
    @DisplayName("F02 AC-9: stream TỪ CHỐI hash của video người khác, dù tệp có trên đĩa")
    void streamRejectsHashOfOtherUsersVideo() throws Exception {
        String foreignHash = "abcdefabcdefabcdefabcdefabcdefabcdefabcdefabcdefabcdefabcdefabcd";
        Files.write(uploadsRoot.resolve(foreignHash + "_private.mp4"), new byte[]{9, 9, 9});

        // Video tồn tại trong DB nhưng thuộc người khác: visibleOnly trả rỗng.
        com.autocut.entity.VideoEntity foreign = new com.autocut.entity.VideoEntity();
        foreign.setId(2L);
        foreign.setSha256Hash(foreignHash);
        foreign.setOwnerId(9999L);
        Mockito.when(videoRepository.findAllBySha256Hash(foreignHash))
                .thenReturn(List.of(foreign));
        Mockito.when(accessService.visibleOnly(Mockito.any(), Mockito.anyCollection()))
                .thenReturn(List.of());

        mvc.perform(get("/api/video/stream/" + foreignHash))
                .andExpect(status().isNotFound());
    }

    // ------------------------------------------------ 6. render (ghi theo lesson)

    @Test
    @DisplayName("F02 AC-9: /cache/{hash} KHÔNG trả transcript của video người khác")
    void cacheDoesNotLeakOtherUsersTranscript() throws Exception {
        String foreignHash = "0a0a0a0a0a0a0a0a0a0a0a0a0a0a0a0a0a0a0a0a0a0a0a0a0a0a0a0a0a0a0a0a";
        // Cache dùng chung theo hash: bản bóc băng của người khác nằm sẵn trong đó.
        Mockito.when(cacheService.getCachedTranscript(foreignHash))
                .thenReturn(java.util.Optional.of(
                        new com.autocut.dto.Models.TranscriptDTO("private.mp4", 10.0, List.of())));

        com.autocut.entity.VideoEntity foreign = new com.autocut.entity.VideoEntity();
        foreign.setId(11L);
        foreign.setSha256Hash(foreignHash);
        foreign.setOwnerId(9999L);
        Mockito.when(videoRepository.findAllBySha256Hash(foreignHash)).thenReturn(List.of(foreign));
        Mockito.when(accessService.visibleOnly(Mockito.any(), Mockito.anyCollection()))
                .thenReturn(List.of());

        mvc.perform(get("/api/video/cache/" + foreignHash))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.cached").value(false))
                .andExpect(jsonPath("$.transcript").doesNotExist());
    }

    @Test
    @DisplayName("F02 FR-7: download-zip KHÔNG nén được bài giảng của người khác")
    void downloadZipCannotReadOtherUsersFolder() throws Exception {
        // Bài giảng tồn tại, nhưng nằm trong thư mục của userId 9999.
        Path foreignDir = Files.createDirectories(
                outputRoot.resolve("users").resolve("9999").resolve("Bai09"));
        Files.write(foreignDir.resolve("clip_01.mp4"), new byte[]{7, 7, 7});

        mvc.perform(get("/api/video/download-zip").param("lesson", "Bai09"))
                .andExpect(status().isNotFound());
    }

    @Test
    @DisplayName("render từ chối lesson chứa đường dẫn")
    void renderRejectsTraversalLesson() throws Exception {
        String body = "{\"lesson\":\"../../pwn\",\"video\":\"x.mp4\",\"segments\":[]}";

        mvc.perform(post("/api/video/render")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isBadRequest());
    }
}

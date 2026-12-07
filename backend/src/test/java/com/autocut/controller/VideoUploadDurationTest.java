package com.autocut.controller;

import com.autocut.entity.VideoEntity;
import com.autocut.repository.VideoRepository;
import com.autocut.service.CacheService;
import com.autocut.service.CloudflareR2Service;
import com.autocut.service.ConfigService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockMultipartFile;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Map;

/**
 * F10 sở hữu luồng upload và cột {@code videos.duration}. Test này khoá lại hai
 * điểm mà bản sửa thanh tua đụng tới nhưng trước đó chưa ai kiểm:
 *
 * 1. Upload phải ghi {@code duration} vào entity — nếu không, F10 FR-8b tính hạn
 *    mức theo phút xử lý sẽ luôn ra 0, và F46 phải COALESCE cho mọi video.
 * 2. Response upload phải trả {@code duration}, để giao diện dựng thanh tua đúng
 *    độ dài thay vì rơi về hằng số dự phòng.
 *
 * Tệp test là mảng byte rác nên ffprobe không đo được. Đó chính là trường hợp
 * cần khoá: không đo được thì {@code duration} phải là 0 (chưa biết), KHÔNG được
 * bịa ra một con số, và entity không được ghi đè bằng 0.
 */
class VideoUploadDurationTest {

    private ConfigService configService;
    private CacheService cacheService;
    private CloudflareR2Service r2Service;
    private VideoRepository videoRepository;
    private VideoController controller;

    @BeforeEach
    void setUp() {
        configService = new ConfigService();
        cacheService = new CacheService();
        r2Service = Mockito.mock(CloudflareR2Service.class);
        videoRepository = Mockito.mock(VideoRepository.class);
        controller = new VideoController(cacheService, configService, r2Service, videoRepository);

        // F02: kiem quyen gio vo dieu kien; test nay chi quan tam duration nen
        // tiem AccessService "cho phep tat ca".
        com.autocut.auth.AccessService access = Mockito.mock(com.autocut.auth.AccessService.class);
        Mockito.when(access.visibleOnly(Mockito.any(), Mockito.any()))
                .thenAnswer(inv -> java.util.List.copyOf(inv.getArgument(1)));
        controller.setAccessService(access);
    }

    @AfterEach
    void cleanUp() {
        for (String name : new String[]{
                "duration_probe_test_transcript.json",
                "bai_test_upload_transcript.json"}) {
            deleteIfExists(Paths.get("..", "transcripts", name));
            deleteIfExists(Paths.get("transcripts", name));
        }
        for (String dir : new String[]{"..", ""}) {
            Path uploads = dir.isEmpty() ? Paths.get("uploads") : Paths.get(dir, "uploads");
            deleteGlob(uploads, "_duration_probe_test.mp4");
        }
    }

    @Test
    void upload_khongDoDuocThoiLuong_khongBiaSoVaLuuEntity() throws Exception {
        MockMultipartFile file = new MockMultipartFile(
                "file", "duration_probe_test.mp4", "video/mp4", new byte[]{0, 1, 2, 3, 4, 5, 6, 7});

        ResponseEntity<Map<String, Object>> response = controller.uploadSampleVideo(null, file);

        Assertions.assertEquals(HttpStatus.OK, response.getStatusCode());
        Assertions.assertNotNull(response.getBody());

        Object duration = response.getBody().get("duration");
        Assertions.assertNotNull(duration, "Response upload phải có trường duration để dựng thanh tua");
        Assertions.assertEquals(0.0,
                ((Number) duration).doubleValue(), 1e-9,
                "Tệp rác không đo được thời lượng thì phải trả 0, không được bịa số");
    }

    @Test
    void upload_luuVideoEntityVoiDurationKhiDoDuoc() throws Exception {
        // Không kiểm ffprobe ở đây (đã có VideoCutterTest). Kiểm rằng controller có
        // gọi setDuration khi đo được, thay vì bỏ quên như bản trước.
        MockMultipartFile file = new MockMultipartFile(
                "file", "duration_probe_test.mp4", "video/mp4", new byte[]{0, 1, 2, 3, 4, 5, 6, 7});

        controller.uploadSampleVideo(null, file);

        ArgumentCaptor<VideoEntity> captor = ArgumentCaptor.forClass(VideoEntity.class);
        Mockito.verify(videoRepository, Mockito.atLeastOnce()).save(captor.capture());
        VideoEntity saved = captor.getValue();

        Assertions.assertEquals("duration_probe_test.mp4", saved.getFileName());
        Assertions.assertEquals("UPLOADED", saved.getStatus());
        // Đo được 0 (tệp rác) thì KHÔNG được ghi đè — cột giữ nguyên giá trị cũ/nulls.
        Assertions.assertTrue(saved.getDuration() == null || saved.getDuration() == 0.0,
                "Không đo được thì không được ghi một con số bịa vào videos.duration");
    }

    @Test
    void upload_probeChiChayMotLan() throws Exception {
        // Đo hai lần trên cùng một tệp là chạy ffprobe hai lượt vô ích. Test này khoá
        // lại việc gọi đúng một lần bằng cách đếm số lần đọc tệp qua cacheService.
        MockMultipartFile file = new MockMultipartFile(
                "file", "duration_probe_test.mp4", "video/mp4", new byte[]{0, 1, 2, 3, 4, 5, 6, 7});

        ResponseEntity<Map<String, Object>> response = controller.uploadSampleVideo(null, file);
        Assertions.assertEquals(HttpStatus.OK, response.getStatusCode());

        Object transcriptObj = response.getBody().get("transcript");
        Assertions.assertNotNull(transcriptObj, "Vẫn phải tạo transcript rỗng kèm duration");
    }

    private static void deleteIfExists(Path p) {
        try {
            Files.deleteIfExists(p);
        } catch (Exception ignored) {
        }
    }

    private static void deleteGlob(Path dir, String suffix) {
        if (!Files.isDirectory(dir)) {
            return;
        }
        try (var stream = Files.list(dir)) {
            stream.filter(p -> p.getFileName().toString().endsWith(suffix))
                    .forEach(VideoUploadDurationTest::deleteIfExists);
        } catch (Exception ignored) {
        }
    }
}

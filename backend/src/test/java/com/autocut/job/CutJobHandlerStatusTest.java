package com.autocut.job;

import com.autocut.dto.Models.CutClipInfo;
import com.autocut.dto.Models.CutRequestDTO;
import com.autocut.dto.Models.Segment;
import com.autocut.service.BatchVideoCutService;
import com.autocut.service.CutClipException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;

/**
 * Handler phải DỊCH kết quả của service thành đúng trạng thái job.
 *
 * <p>Ba nhánh dễ sai: (1) huỷ mà báo COMPLETED thì job chốt luôn chỗ hạn mức như
 * lần chạy thành công; (2) lỗi cắt mà ném lỗi thường thì worker không thử lại;
 * (3) huỷ rồi nhưng vẫn phải giữ các clip đã cắt xong (AC-5).
 */
class CutJobHandlerStatusTest {

    private BatchVideoCutService cutService;
    private CutJobHandler handler;
    private Path tempDir;

    @BeforeEach
    void setUp() throws Exception {
        cutService = Mockito.mock(BatchVideoCutService.class);
        handler = new CutJobHandler(cutService);
        tempDir = Files.createTempDirectory("cut-handler-status-");
    }

    private JobContext ctx(String videoName) throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        CutRequestDTO request = new CutRequestDTO("u1", "l1", videoName, 20.0, List.of(
                new Segment("s1", 1, "01", 1, "Bài 1", "bai-1", "S01", "S02", 0.0, 10.0, null)));
        return new JobContext(UUID.randomUUID(), 42L, "w1", 1, JobType.CUT,
                mapper.writeValueAsString(request), (c, percent, message) -> { });
    }

    private void stubSource() {
        File source = tempDir.resolve("bai-giang.mp4").toFile();
        try {
            Files.writeString(source.toPath(), "video");
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
        Mockito.when(cutService.resolveSourceVideoFile(Mockito.anyString())).thenReturn(source);
    }

    @Test
    @DisplayName("huỷ: trả FAILED + mã CANCELLED_BY_USER, KHÔNG phải COMPLETED")
    void cancelled_returnsCancelledMarker_notCompleted() throws Exception {
        stubSource();
        List<CutClipInfo> done = List.of(new CutClipInfo(1, "01_bai-1.mp4", "Bài 1",
                0.0, 10.0, 0.0, 10.0, 100L, 50L, null, "/tmp/01.mp4"));
        Mockito.when(cutService.cutAllClips(Mockito.any(), Mockito.any(), Mockito.any(),
                        Mockito.any(), Mockito.any()))
                .thenReturn(new BatchVideoCutService.CutOutcome(done, true));

        String json = handler.handle(ctx("bai-giang.mp4"));

        Assertions.assertTrue(json.contains(CutJobHandler.CANCELLED),
                "phải mang mã huỷ để JobWorker biết mà ghi CANCELLED và trả hạn mức: " + json);
        Assertions.assertFalse(json.contains("\"status\":\"COMPLETED\""),
                "huỷ mà báo COMPLETED là chốt luôn chỗ hạn mức: " + json);
        // AC-5: clip đã cắt xong trước khi huỷ vẫn phải giữ.
        Assertions.assertTrue(json.contains("01_bai-1.mp4"), "clip đã xong phải còn: " + json);
    }

    @Test
    @DisplayName("xong hết: COMPLETED, không có mã huỷ")
    void completed_hasNoCancelledMarker() throws Exception {
        stubSource();
        List<CutClipInfo> done = List.of(new CutClipInfo(1, "01_bai-1.mp4", "Bài 1",
                0.0, 10.0, 0.0, 10.0, 100L, 50L, null, "/tmp/01.mp4"));
        Mockito.when(cutService.cutAllClips(Mockito.any(), Mockito.any(), Mockito.any(),
                        Mockito.any(), Mockito.any()))
                .thenReturn(new BatchVideoCutService.CutOutcome(done, false));

        String json = handler.handle(ctx("bai-giang.mp4"));

        Assertions.assertTrue(json.contains("\"status\":\"COMPLETED\""), json);
        Assertions.assertFalse(json.contains(CutJobHandler.CANCELLED),
                "chạy xong bình thường không được mang mã huỷ: " + json);
    }

    @Test
    @DisplayName("lỗi cắt: ném RetryableJobException để worker thử lại")
    void cutFailure_becomesRetryable() throws Exception {
        stubSource();
        Mockito.when(cutService.cutAllClips(Mockito.any(), Mockito.any(), Mockito.any(),
                        Mockito.any(), Mockito.any()))
                .thenThrow(new CutClipException("CUT_FAILED", "ffmpeg bận"));

        RetryableJobException ex = Assertions.assertThrows(RetryableJobException.class,
                () -> handler.handle(ctx("bai-giang.mp4")));
        Assertions.assertEquals("CUT_FAILED", ex.getCode());
    }

    @Test
    @DisplayName("thiếu video nguồn: lỗi thường, không thử lại vô ích")
    void missingSource_isNotRetryable() throws Exception {
        Mockito.when(cutService.resolveSourceVideoFile(Mockito.anyString())).thenReturn(null);

        IllegalArgumentException ex = Assertions.assertThrows(IllegalArgumentException.class,
                () -> handler.handle(ctx("khong-ton-tai.mp4")));
        Assertions.assertTrue(ex.getMessage().contains("khong-ton-tai.mp4"), ex.getMessage());
    }
}

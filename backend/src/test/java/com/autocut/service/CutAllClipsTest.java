package com.autocut.service;

import com.autocut.dto.Models.*;
import com.autocut.video.CutResult;
import com.autocut.video.VideoCutter;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Cắt song song nhiều clip trong một job.
 *
 * <p>Ba điều dễ sai và đều được kiểm ở đây: (1) chạy thật sự song song chứ không
 * tuần tự, (2) kết quả giữ đúng thứ tự phân đoạn dù clip xong lộn xộn, (3) huỷ giữa
 * hai clip thì dừng và báo {@code cancelled} thay vì coi là xong.
 */
class CutAllClipsTest {

    private VideoCutter videoCutter;
    private BatchVideoCutService service;
    private ExecutorService pool;
    private Path tempDir;

    @BeforeEach
    void setUp() throws Exception {
        videoCutter = Mockito.mock(VideoCutter.class);
        pool = Executors.newFixedThreadPool(3);
        tempDir = Files.createTempDirectory("cut-all-clips-");
        service = new BatchVideoCutService(
                videoCutter, null, new ConfigService(), new com.fasterxml.jackson.databind.ObjectMapper(),
                null, null, pool, 3);
    }

    private List<Segment> segments(int count) {
        List<Segment> list = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            list.add(new Segment("seg_" + (i + 1), 1, "01", i + 1, "Bài " + (i + 1),
                    "bai-" + (i + 1), "S0" + (i + 1), "S0" + (i + 2),
                    i * 10.0, (i + 1) * 10.0, null));
        }
        return list;
    }

    @Test
    @DisplayName("cắt thật sự song song: nhiều clip cùng chạy một lúc")
    void cutsClipsConcurrently() throws Exception {
        File source = tempDir.resolve("source.mp4").toFile();
        Files.writeString(source.toPath(), "video");

        AtomicInteger active = new AtomicInteger();
        AtomicInteger maxActive = new AtomicInteger();

        Mockito.when(videoCutter.cut(Mockito.any(File.class), Mockito.any(File.class),
                        Mockito.anyDouble(), Mockito.anyDouble(), Mockito.anyDouble()))
                .thenAnswer(inv -> {
                    int now = active.incrementAndGet();
                    maxActive.accumulateAndGet(now, Math::max);
                    try {
                        // Giữ luồng đủ lâu để clip khác kịp vào: không có độ trễ thì
                        // máy nhanh vẫn chạy lần lượt và test không phân biệt được.
                        Thread.sleep(120);
                        File out = inv.getArgument(1);
                        Files.writeString(out.toPath(), "clip-bytes");
                        double s = inv.getArgument(2);
                        double e = inv.getArgument(3);
                        return CutResult.success(source.getAbsolutePath(), out.getAbsolutePath(),
                                s, e, 120L, 5L);
                    } finally {
                        active.decrementAndGet();
                    }
                });

        CutRequestDTO request = new CutRequestDTO("u1", "l1", source.getAbsolutePath(), 40.0,
                segments(4));

        BatchVideoCutService.CutOutcome outcome =
                service.cutAllClips(request, source, null, () -> false, null);

        Assertions.assertEquals(4, outcome.clips().size());
        Assertions.assertFalse(outcome.cancelled());
        Assertions.assertTrue(maxActive.get() >= 2,
                "phải có ít nhất 2 clip chạy cùng lúc, thực tế tối đa: " + maxActive.get());
    }

    @Test
    @DisplayName("kết quả giữ đúng thứ tự phân đoạn dù clip xong lộn xộn")
    void preservesSegmentOrder() throws Exception {
        File source = tempDir.resolve("source.mp4").toFile();
        Files.writeString(source.toPath(), "video");

        Mockito.when(videoCutter.cut(Mockito.any(File.class), Mockito.any(File.class),
                        Mockito.anyDouble(), Mockito.anyDouble(), Mockito.anyDouble()))
                .thenAnswer(inv -> {
                    File out = inv.getArgument(1);
                    double s = inv.getArgument(2);
                    // Clip ĐẦU ngủ lâu nhất để nó xong SAU CÙNG — nếu code gom kết quả
                    // theo thứ tự hoàn thành thì clip 1 sẽ nằm cuối danh sách.
                    if (s < 0.5) {
                        Thread.sleep(200);
                    }
                    Files.writeString(out.toPath(), "clip");
                    return CutResult.success(source.getAbsolutePath(), out.getAbsolutePath(),
                            s, inv.getArgument(3), 10L, 3L);
                });

        CutRequestDTO request = new CutRequestDTO("u1", "l1", source.getAbsolutePath(), 40.0,
                segments(4));

        BatchVideoCutService.CutOutcome outcome =
                service.cutAllClips(request, source, null, () -> false, null);

        List<CutClipInfo> clips = outcome.clips();
        Assertions.assertEquals(4, clips.size());
        for (int i = 0; i < 4; i++) {
            Assertions.assertEquals(i + 1, clips.get(i).index(),
                    "clip thứ " + i + " phải mang index " + (i + 1) + ", nhận được "
                            + clips.get(i).index());
        }
        // Tên tệp cũng phải theo đúng thứ tự: %02d_topic.mp4
        Assertions.assertTrue(clips.get(0).name().startsWith("01_"), clips.get(0).name());
        Assertions.assertTrue(clips.get(3).name().startsWith("04_"), clips.get(3).name());
    }

    @Test
    @DisplayName("huỷ giữa hai clip: dừng lại và báo cancelled, không báo xong")
    void stopsWhenCancelled() throws Exception {
        File source = tempDir.resolve("source.mp4").toFile();
        Files.writeString(source.toPath(), "video");

        Mockito.when(videoCutter.cut(Mockito.any(File.class), Mockito.any(File.class),
                        Mockito.anyDouble(), Mockito.anyDouble(), Mockito.anyDouble()))
                .thenAnswer(inv -> {
                    File out = inv.getArgument(1);
                    Files.writeString(out.toPath(), "clip");
                    return CutResult.success(source.getAbsolutePath(), out.getAbsolutePath(),
                            inv.getArgument(2), inv.getArgument(3), 10L, 2L);
                });

        // Cho chạy 1 clip rồi báo huỷ.
        AtomicInteger seen = new AtomicInteger();
        java.util.function.BooleanSupplier cancelAfterFirst = () -> seen.incrementAndGet() > 1;

        CutRequestDTO request = new CutRequestDTO("u1", "l1", source.getAbsolutePath(), 60.0,
                segments(6));

        BatchVideoCutService.CutOutcome outcome =
                service.cutAllClips(request, source, null, cancelAfterFirst, null);

        Assertions.assertTrue(outcome.cancelled(),
                "phải báo cancelled để handler ghi CANCELLED và trả lại hạn mức");
        Assertions.assertTrue(outcome.clips().size() < 6,
                "không được cắt hết 6 clip sau khi đã huỷ, thực tế: " + outcome.clips().size());
    }

    @Test
    @DisplayName("cắt hỏng thì ném lỗi để worker thử lại, không lặng lẽ bỏ qua")
    void failedCutThrowsRetryable() throws Exception {
        File source = tempDir.resolve("source.mp4").toFile();
        Files.writeString(source.toPath(), "video");

        Mockito.when(videoCutter.cut(Mockito.any(File.class), Mockito.any(File.class),
                        Mockito.anyDouble(), Mockito.anyDouble(), Mockito.anyDouble()))
                .thenReturn(CutResult.failure(source.getAbsolutePath(), "out.mp4", 0.0, 10.0,
                        0L, com.autocut.video.ErrorCode.UNKNOWN_ERROR, "ffmpeg hỏng"));

        CutRequestDTO request = new CutRequestDTO("u1", "l1", source.getAbsolutePath(), 10.0,
                segments(1));

        CutClipException ex = Assertions.assertThrows(CutClipException.class,
                () -> service.cutAllClips(request, source, null, () -> false, null));
        Assertions.assertEquals("CUT_FAILED", ex.getCode());
    }

    @Test
    @DisplayName("parallelism = 1 thì cắt tuần tự, không mở luồng")
    void sequentialWhenParallelismIsOne() throws Exception {
        File source = tempDir.resolve("source.mp4").toFile();
        Files.writeString(source.toPath(), "video");

        ExecutorService unusedPool = Executors.newFixedThreadPool(3);
        BatchVideoCutService sequential = new BatchVideoCutService(
                videoCutter, null, new ConfigService(), new com.fasterxml.jackson.databind.ObjectMapper(),
                null, null, unusedPool, 1);

        AtomicInteger active = new AtomicInteger();
        AtomicInteger maxActive = new AtomicInteger();
        Mockito.when(videoCutter.cut(Mockito.any(File.class), Mockito.any(File.class),
                        Mockito.anyDouble(), Mockito.anyDouble(), Mockito.anyDouble()))
                .thenAnswer(inv -> {
                    maxActive.accumulateAndGet(active.incrementAndGet(), Math::max);
                    try {
                        Thread.sleep(40);
                        File out = inv.getArgument(1);
                        Files.writeString(out.toPath(), "clip");
                        return CutResult.success(source.getAbsolutePath(), out.getAbsolutePath(),
                                inv.getArgument(2), inv.getArgument(3), 40L, 1L);
                    } finally {
                        active.decrementAndGet();
                    }
                });

        CutRequestDTO request = new CutRequestDTO("u1", "l1", source.getAbsolutePath(), 30.0,
                segments(3));
        sequential.cutAllClips(request, source, null, () -> false, null);

        Assertions.assertEquals(1, maxActive.get(),
                "parallelism=1 phải chạy lần lượt, thực tế tối đa: " + maxActive.get());
        unusedPool.shutdown();
    }
}

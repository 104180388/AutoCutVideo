package com.autocut.job;

import com.autocut.dto.Models.Segment;
import com.autocut.entity.VideoEntity;
import com.autocut.pipeline.PythonJobException;
import com.autocut.pipeline.PythonRunner;
import com.autocut.pipeline.VideoEventBroadcaster;
import com.autocut.repository.VideoRepository;
import com.autocut.service.PythonRuntime;
import com.autocut.service.SegmentPersistenceService;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.mockito.Mockito;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * F10 FR-2 + AC-9: analyze phải ghi DB trước khi gửi {@code done}.
 *
 * <p>Nếu đảo thứ tự, client nhận {@code done}, gọi {@code segmentsUrl} ngay và
 * nhận về rỗng — vì giao dịch chưa commit. AC-9 đòi segment trả về có
 * {@code topicId} số.
 */
class AnalyzeJobHandlerTest {

    private VideoRepository videoRepository;
    private SegmentPersistenceService persistence;
    private PythonRunner pythonRunner;
    private VideoEventBroadcaster broadcaster;
    private AnalyzeJobHandler handler;

    @BeforeEach
    void setUp() {
        videoRepository = Mockito.mock(VideoRepository.class);
        persistence = Mockito.mock(SegmentPersistenceService.class);
        pythonRunner = Mockito.mock(PythonRunner.class);
        // Mock broadcaster: cần QUAN SÁT thời điểm gửi done so với lúc ghi DB.
        // Broadcaster thật giữ trạng thái nội bộ nên không dùng InOrder được.
        broadcaster = Mockito.mock(VideoEventBroadcaster.class);
        handler = new AnalyzeJobHandler(videoRepository, persistence, pythonRunner, broadcaster);
    }

    private VideoEntity video() {
        VideoEntity v = new VideoEntity();
        v.setId(42L);
        v.setOwnerId(7L);
        v.setFileName("bai-giang.mp4");
        v.setSha256Hash("abc123");
        v.setStatus("TRANSCRIBED");
        v.setDuration(600.0);
        Mockito.when(videoRepository.findById(42L)).thenReturn(Optional.of(v));
        return v;
    }

    private JobContext ctx() {
        return new JobContext(UUID.randomUUID(), 42L, "w1", 1, JobType.ANALYZE, "{}",
                (c, percent, message) -> { });
    }

    /** Python giả: ghi tệp kết quả đúng định dạng cli.py xuất ra. */
    private void stubPythonOutput() throws Exception {
        Mockito.when(pythonRunner.run(Mockito.anyList(), Mockito.any(), Mockito.any(), Mockito.any()))
                .thenAnswer(inv -> {
                    List<String> cmd = inv.getArgument(0);
                    String outPath = cmd.get(cmd.indexOf("--output") + 1);
                    Path out = Path.of(outPath);
                    Files.createDirectories(out.getParent());
                    Files.writeString(out, """
                            {"status":"SUCCESS","mode":"analyzed","segmentsData":{
                              "video":"bai-giang.mp4","lesson":"bai1","mode":"analyzed","cached":false,
                              "segments":[{"id":"a","section_no":1,"section":"Phần 1","topic_no":1,
                              "topic":"Chủ đề A","slug":"chu_de_a","start_id":"S0001","end_id":"S0002",
                              "start":0.0,"end":30.0,"parts":[]}]}}
                            """, StandardCharsets.UTF_8);
                    return new PythonRunner.Result(0, List.of(), List.of("ok"));
                });
    }

    @Test
    void success_upsertsTopicsWithOriginAi_beforeDone() throws Exception {
        VideoEntity v = video();
        stubPythonOutput();
        Mockito.when(persistence.saveSegmentsToDatabase(Mockito.eq(42L), Mockito.anyList(),
                Mockito.eq("AI"))).thenReturn(1);

        // Ghi lại thứ tự THẬT của hai lời gọi. Không dùng InOrder: handler có hai
        // lần gọi publishDone (nhánh lỗi + nhánh thành công) nên InOrder khớp
        // nhầm lần sau và bỏ qua việc done bị đẩy lên trước.
        java.util.List<String> trace = new java.util.ArrayList<>();
        Mockito.doAnswer(inv -> {
            trace.add("save");
            return 1;
        }).when(persistence).saveSegmentsToDatabase(Mockito.anyLong(), Mockito.anyList(),
                Mockito.anyString());
        Mockito.doAnswer(inv -> {
            trace.add("done");
            return null;
        }).when(broadcaster).publishDone(Mockito.anyLong(), Mockito.anyString());

        handler.handle(ctx());

        // AC-9: ghi DB phải xong TRƯỚC khi gửi done. Nếu đảo lại, client nhận
        // done rồi gọi segmentsUrl ngay và nhận về rỗng vì chưa commit.
        int iSave = trace.indexOf("save");
        int iDone = trace.indexOf("done");
        Assertions.assertTrue(iSave >= 0, "phải ghi segment: " + trace);
        Assertions.assertTrue(iDone >= 0, "phải gửi done: " + trace);
        Assertions.assertTrue(iSave < iDone, "ghi DB phải xong trước khi gửi done: " + trace);

        Assertions.assertEquals("READY", v.getStatus());
        Assertions.assertNull(v.getCurrentJobId(), "Xong thì phải xoá job hiện tại");
    }

    @Test
    void success_passesOriginAi_soTopicsAreMarked() throws Exception {
        video();
        stubPythonOutput();
        Mockito.when(persistence.saveSegmentsToDatabase(Mockito.anyLong(), Mockito.anyList(),
                Mockito.anyString())).thenReturn(1);

        handler.handle(ctx());

        // F00 AC-6: topic do AI sinh phải có origin='AI', không phải 'MANUAL'.
        Mockito.verify(persistence).saveSegmentsToDatabase(Mockito.eq(42L),
                Mockito.argThat((List<Segment> segs) -> segs != null && segs.size() == 1),
                Mockito.eq("AI"));
    }

    @Test
    void noOutputFile_isNonRetryable() throws Exception {
        video();
        Mockito.when(pythonRunner.run(Mockito.anyList(), Mockito.any(), Mockito.any(), Mockito.any()))
                .thenReturn(new PythonRunner.Result(0, List.of(), List.of()));

        PythonJobException ex = Assertions.assertThrows(PythonJobException.class,
                () -> handler.handle(ctx()));
        Assertions.assertEquals("ANALYZE_NO_OUTPUT", ex.getCode());
    }

    @Test
    void emptySegments_isNonRetryable() throws Exception {
        video();
        Mockito.when(pythonRunner.run(Mockito.anyList(), Mockito.any(), Mockito.any(), Mockito.any()))
                .thenAnswer(inv -> {
                    List<String> cmd = inv.getArgument(0);
                    Path out = Path.of(cmd.get(cmd.indexOf("--output") + 1));
                    Files.createDirectories(out.getParent());
                    Files.writeString(out, "{\"status\":\"SUCCESS\",\"segmentsData\":null}");
                    return new PythonRunner.Result(0, List.of(), List.of());
                });

        PythonJobException ex = Assertions.assertThrows(PythonJobException.class,
                () -> handler.handle(ctx()));
        Assertions.assertEquals("ANALYZE_EMPTY", ex.getCode());
    }

    @Test
    void missingVideo_isNonRetryable() {
        Mockito.when(videoRepository.findById(42L)).thenReturn(Optional.empty());

        PythonJobException ex = Assertions.assertThrows(PythonJobException.class,
                () -> handler.handle(ctx()));
        Assertions.assertEquals("VIDEO_NOT_FOUND", ex.getCode());
    }
}

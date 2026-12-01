package com.autocut.job;

import com.autocut.dto.Models.TranscriptDTO;
import com.autocut.entity.VideoEntity;
import com.autocut.pipeline.PythonJobException;
import com.autocut.pipeline.PythonRunner;
import com.autocut.pipeline.VideoEventBroadcaster;
import com.autocut.repository.VideoRepository;
import com.autocut.service.CacheService;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * F10 FR-2/FR-3: chuỗi job và cache bóc băng.
 *
 * <p>Ba điều dễ sai: (1) trạng thái không đổi đúng thứ tự, (2) không tạo job
 * ANALYZE sau khi bóc băng xong, (3) cache hit vẫn gọi Whisper nên AC-5 (≤ 3
 * giây) trượt.
 */
class TranscribeJobHandlerTest {

    private VideoRepository videoRepository;
    private CacheService cacheService;
    private JobService jobService;
    private PythonRunner pythonRunner;
    private VideoEventBroadcaster broadcaster;
    private TranscribeJobHandler handler;

    @BeforeEach
    void setUp() {
        videoRepository = Mockito.mock(VideoRepository.class);
        cacheService = Mockito.mock(CacheService.class);
        jobService = Mockito.mock(JobService.class);
        pythonRunner = Mockito.mock(PythonRunner.class);
        broadcaster = new VideoEventBroadcaster();
        handler = new TranscribeJobHandler(videoRepository, cacheService, jobService,
                pythonRunner, broadcaster);
    }

    private VideoEntity video() {
        VideoEntity v = new VideoEntity();
        v.setId(42L);
        v.setOwnerId(7L);
        v.setFileName("bai-giang.mp4");
        v.setSha256Hash("abc123");
        v.setStatus("UPLOADED");
        v.setProgress(0);
        v.setDuration(600.0);
        Mockito.when(videoRepository.findById(42L)).thenReturn(Optional.of(v));
        return v;
    }

    private JobContext ctx(List<String> progress) {
        return new JobContext(UUID.randomUUID(), 42L, "w1", 1, JobType.TRANSCRIBE, "{}",
                (c, percent, message) -> progress.add(percent + "|" + message));
    }

    @Test
    void cacheHit_skipsWhisper_andEnqueuesAnalyze() throws Exception {
        VideoEntity v = video();
        Mockito.when(cacheService.getCachedTranscript("abc123"))
                .thenReturn(Optional.of(new TranscriptDTO("bai-giang.mp4", 600.0, List.of())));
        JobEntity analyzeJob = new JobEntity();
        analyzeJob.setId(UUID.randomUUID());
        Mockito.when(jobService.enqueue(Mockito.any(), Mockito.any(), Mockito.any(),
                Mockito.anyString(), Mockito.anyInt())).thenReturn(analyzeJob);

        List<String> progress = new java.util.ArrayList<>();
        handler.handle(ctx(progress));

        Mockito.verifyNoInteractions(pythonRunner);
        Assertions.assertEquals("TRANSCRIBED", v.getStatus());
        Mockito.verify(jobService).enqueue(Mockito.eq(JobType.ANALYZE), Mockito.eq(7L),
                Mockito.eq(42L), Mockito.anyString(), Mockito.anyInt());
        Assertions.assertEquals(analyzeJob.getId(), v.getCurrentJobId(),
                "videos.current_job_id phải trỏ tới job ANALYZE để client theo dõi tiếp");
        Assertions.assertTrue(progress.stream().anyMatch(p -> p.contains("Dùng lại bản bóc băng đã có")),
                "FR-3 đòi thông báo này khi dùng cache");
    }

    @Test
    void success_setsStatusTranscribed_andEnqueuesAnalyze() throws Exception {
        VideoEntity v = video();
        Mockito.when(cacheService.getCachedTranscript("abc123")).thenReturn(Optional.empty());

        // Handler kiểm Files.exists(transcriptPath) sau khi Python chạy, nên mock
        // phải tạo tệp thật — không thì job báo TRANSCRIPT_MISSING.
        java.nio.file.Path transcripts =
                com.autocut.service.PythonRuntime.resolveProjectRoot().resolve("transcripts");
        java.nio.file.Files.createDirectories(transcripts);
        java.nio.file.Path tf = transcripts.resolve("bai-giang_transcript.json");
        java.nio.file.Files.writeString(tf, "{\"video\":\"bai-giang.mp4\"}");
        Mockito.when(pythonRunner.run(Mockito.anyList(), Mockito.any(), Mockito.any(), Mockito.any()))
                .thenReturn(new PythonRunner.Result(0, List.of(), List.of("ok")));
        JobEntity analyzeJob = new JobEntity();
        analyzeJob.setId(UUID.randomUUID());
        Mockito.when(jobService.enqueue(Mockito.any(), Mockito.any(), Mockito.any(),
                Mockito.anyString(), Mockito.anyInt())).thenReturn(analyzeJob);

        List<String> statusesSeen = new java.util.ArrayList<>();
        Mockito.doAnswer(inv -> {
            VideoEntity saved = inv.getArgument(0);
            statusesSeen.add(saved.getStatus());
            return saved;
        }).when(videoRepository).save(Mockito.any(VideoEntity.class));

        handler.handle(ctx(new java.util.ArrayList<>()));

        // Trạng thái phải đi qua TRANSCRIBING rồi mới TRANSCRIBED.
        // Không dùng ArgumentCaptor/argThat: cả hai đọc entity SAU khi test xong,
        // lúc đó nó đã mang trạng thái cuối. Phải ghi lại ngay trong lúc save.
        Assertions.assertTrue(statusesSeen.contains("TRANSCRIBING"),
                "phải set TRANSCRIBING trước TRANSCRIBED: " + statusesSeen);
        Assertions.assertEquals("TRANSCRIBED", v.getStatus());
        Mockito.verify(jobService).enqueue(Mockito.eq(JobType.ANALYZE), Mockito.any(),
                Mockito.eq(42L), Mockito.anyString(), Mockito.anyInt());
    }

    @Test
    void missingVideo_isNonRetryable() {
        Mockito.when(videoRepository.findById(42L)).thenReturn(Optional.empty());

        PythonJobException ex = Assertions.assertThrows(PythonJobException.class,
                () -> handler.handle(ctx(new java.util.ArrayList<>())));
        Assertions.assertEquals("VIDEO_NOT_FOUND", ex.getCode());
    }

    @Test
    void transcribeTimeout_followsFr9() {
        // Dưới 20 phút: sàn 30 phút.
        Assertions.assertEquals(java.time.Duration.ofMinutes(30),
                TranscribeJobHandler.transcribeTimeout(600.0));
        // 60 phút: 1,5 × 60 = 90 phút, lớn hơn sàn.
        Assertions.assertEquals(java.time.Duration.ofMinutes(90),
                TranscribeJobHandler.transcribeTimeout(3600.0));
        // null: dùng sàn.
        Assertions.assertEquals(java.time.Duration.ofMinutes(30),
                TranscribeJobHandler.transcribeTimeout(null));
    }

    @Test
    void estimateMinutes_roundsUp() {
        Assertions.assertEquals(1, TranscribeJobHandler.estimateMinutes(null));
        Assertions.assertEquals(1, TranscribeJobHandler.estimateMinutes(30.0));
        Assertions.assertEquals(1, TranscribeJobHandler.estimateMinutes(60.0));
        Assertions.assertEquals(2, TranscribeJobHandler.estimateMinutes(61.0));
        Assertions.assertEquals(10, TranscribeJobHandler.estimateMinutes(600.0));
    }
}

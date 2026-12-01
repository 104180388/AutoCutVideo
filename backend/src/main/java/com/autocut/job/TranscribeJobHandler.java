package com.autocut.job;

import com.autocut.dto.Models.TranscriptDTO;
import com.autocut.entity.VideoEntity;
import com.autocut.pipeline.PythonJobException;
import com.autocut.pipeline.PythonRunner;
import com.autocut.pipeline.VideoEventBroadcaster;
import com.autocut.repository.VideoRepository;
import com.autocut.service.CacheService;
import com.autocut.service.PythonRuntime;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * Job bóc băng: chạy Whisper rồi tự tạo job ANALYZE (F10 FR-2).
 *
 * <p><b>FR-3:</b> nếu {@code sha256} đã có transcript trong cache thì hoàn tất
 * ngay, không gọi Whisper. Đây là chặng tốn thời gian nhất (10–70% tiến độ), nên
 * upload lại cùng một video phải xong trong vài giây (AC-5).
 */
@Component
public class TranscribeJobHandler implements JobHandler {

    private static final Logger log = LoggerFactory.getLogger(TranscribeJobHandler.class);

    /** FR-5: Whisper chiếm 10–70% tiến độ tổng. */
    private static final int STAGE_START = 10;
    private static final int STAGE_END = 70;

    private final VideoRepository videoRepository;
    private final CacheService cacheService;
    private final JobService jobService;
    private final PythonRunner pythonRunner;
    private final VideoEventBroadcaster broadcaster;
    private final ObjectMapper objectMapper = new ObjectMapper();

    public TranscribeJobHandler(VideoRepository videoRepository,
                                CacheService cacheService,
                                JobService jobService,
                                PythonRunner pythonRunner,
                                VideoEventBroadcaster broadcaster) {
        this.videoRepository = videoRepository;
        this.cacheService = cacheService;
        this.jobService = jobService;
        this.pythonRunner = pythonRunner;
        this.broadcaster = broadcaster;
    }

    @Override
    public JobType type() {
        return JobType.TRANSCRIBE;
    }

    @Override
    public String handle(JobContext ctx) throws Exception {
        Long videoId = ctx.getVideoId();
        VideoEntity video = videoId == null ? null : videoRepository.findById(videoId).orElse(null);
        if (video == null) {
            throw new PythonJobException("VIDEO_NOT_FOUND", "Không tìm thấy video cần bóc băng.");
        }

        setStatus(video, "TRANSCRIBING", 10);
        ctx.updateProgress(10, "Bắt đầu bóc băng");

        // FR-3 / AC-5: dùng lại bản bóc băng đã có theo sha256.
        Optional<TranscriptDTO> cached = cacheService.getCachedTranscript(video.getSha256Hash());
        if (cached.isPresent()) {
            log.info("Video {} dùng lại transcript trong cache ({})", videoId, video.getSha256Hash());
            ctx.updateProgress(70, "Dùng lại bản bóc băng đã có");
            return finishTranscribed(ctx, videoId, true);
        }

        Path transcriptPath = transcriptPath(video);
        List<String> command = new ArrayList<>();
        command.add(PythonRuntime.resolvePythonExecutable());
        command.add("-m");
        command.add("backend.ai.cli");
        command.add("--input");
        command.add(resolveVideoFile(video));
        command.add("--output");
        command.add(transcriptPath.toAbsolutePath().toString());
        if (video.getSha256Hash() != null && !video.getSha256Hash().isBlank()) {
            command.add("--hash");
            command.add(video.getSha256Hash());
        }

        // FR-9: TRANSCRIBE = max(30 phút, 1,5 × thời lượng video).
        Duration timeout = transcribeTimeout(video.getDuration());

        pythonRunner.run(command, PythonRuntime.resolveProjectRoot(), ctx, timeout);

        if (!Files.exists(transcriptPath)) {
            throw new PythonJobException("TRANSCRIPT_MISSING",
                    "Bóc băng xong nhưng không thấy tệp transcript.");
        }
        return finishTranscribed(ctx, videoId, false);
    }

    /**
     * Chặng cuối: đặt status TRANSCRIBED và tạo job ANALYZE.
     *
     * <p>Phải enqueue ANALYZE <b>sau</b> khi status đã TRANSCRIBED và trong cùng
     * transaction, để không có khoảng thời gian video kẹt ở TRANSCRIBING mà không
     * có job nào sẽ đẩy nó đi tiếp.
     */
    private String finishTranscribed(JobContext ctx, Long videoId, boolean fromCache) {
        VideoEntity video = videoRepository.findById(videoId).orElseThrow();
        setStatus(video, "TRANSCRIBED", 70);
        ctx.updateProgress(70, fromCache ? "Dùng lại bản bóc băng đã có" : "Đã bóc băng xong");

        int estimatedMinutes = estimateMinutes(video.getDuration());
        JobEntity analyzeJob = jobService.enqueue(
                JobType.ANALYZE, video.getOwnerId(), videoId,
                "{\"videoId\":" + videoId + "}", estimatedMinutes);

        video.setCurrentJobId(analyzeJob.getId());
        videoRepository.save(video);

        return "{\"status\":\"TRANSCRIBED\",\"nextJobId\":\"" + analyzeJob.getId() + "\"}";
    }

    private void setStatus(VideoEntity video, String status, int percent) {
        video.setStatus(status);
        video.setProgress(percent);
        videoRepository.save(video);
        broadcaster.publishStatus(video.getId(), status, percent);
    }

    private Path transcriptPath(VideoEntity video) {
        String stem = video.getFileName() == null ? "video" : video.getFileName();
        int dot = stem.lastIndexOf('.');
        if (dot > 0) {
            stem = stem.substring(0, dot);
        }
        return PythonRuntime.resolveProjectRoot().resolve("transcripts").resolve(stem + "_transcript.json");
    }

    private String resolveVideoFile(VideoEntity video) {
        // uploads/<tên tệp> là nơi VideoController lưu tệp khi upload.
        Path uploaded = PythonRuntime.resolveProjectRoot().resolve("uploads").resolve(video.getFileName());
        return Files.exists(uploaded) ? uploaded.toAbsolutePath().toString() : video.getFileName();
    }

    /** FR-9: max(30 phút, 1,5 × thời lượng). */
    static Duration transcribeTimeout(Double durationSeconds) {
        Duration floor = Duration.ofMinutes(30);
        if (durationSeconds == null || durationSeconds <= 0) {
            return floor;
        }
        Duration scaled = Duration.ofSeconds((long) (durationSeconds * 1.5));
        return scaled.compareTo(floor) > 0 ? scaled : floor;
    }

    /** Số phút giữ chỗ hạn mức (FR-8b): làm tròn lên, tối thiểu 1. */
    static int estimateMinutes(Double durationSeconds) {
        if (durationSeconds == null || durationSeconds <= 0) {
            return 1;
        }
        return Math.max(1, (int) Math.ceil(durationSeconds / 60.0));
    }
}

package com.autocut.job;

import com.autocut.dto.Models.Segment;
import com.autocut.dto.Models.SegmentsDTO;
import com.autocut.entity.VideoEntity;
import com.autocut.pipeline.PythonJobException;
import com.autocut.pipeline.PythonRunner;
import com.autocut.pipeline.VideoEventBroadcaster;
import com.autocut.repository.VideoRepository;
import com.autocut.service.PythonRuntime;
import com.autocut.service.SegmentPersistenceService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/**
 * Job phân đoạn bằng LLM (F10 FR-2).
 *
 * <p>Thứ tự bắt buộc: ghi DB <b>trước</b>, gửi {@code done} <b>sau</b>. Nếu đảo
 * lại, client nhận {@code done} rồi gọi {@code segmentsUrl} và nhận về rỗng —
 * AC-9 yêu cầu segment trong response phải có {@code topicId} số.
 */
@Component
public class AnalyzeJobHandler implements JobHandler {

    private static final Logger log = LoggerFactory.getLogger(AnalyzeJobHandler.class);

    private static final int STAGE_START = 70;
    private static final int STAGE_END = 100;

    private final VideoRepository videoRepository;
    private final SegmentPersistenceService persistence;
    private final PythonRunner pythonRunner;
    private final VideoEventBroadcaster broadcaster;
    private final ObjectMapper objectMapper = new ObjectMapper();

    public AnalyzeJobHandler(VideoRepository videoRepository,
                             SegmentPersistenceService persistence,
                             PythonRunner pythonRunner,
                             VideoEventBroadcaster broadcaster) {
        this.videoRepository = videoRepository;
        this.persistence = persistence;
        this.pythonRunner = pythonRunner;
        this.broadcaster = broadcaster;
    }

    @Override
    public JobType type() {
        return JobType.ANALYZE;
    }

    @Override
    public String handle(JobContext ctx) throws Exception {
        Long videoId = ctx.getVideoId();
        VideoEntity video = videoId == null ? null : videoRepository.findById(videoId).orElse(null);
        if (video == null) {
            throw new PythonJobException("VIDEO_NOT_FOUND", "Không tìm thấy video cần phân tích.");
        }

        video.setStatus("ANALYZING");
        video.setProgress(STAGE_START);
        videoRepository.save(video);
        broadcaster.publishStatus(videoId, "ANALYZING", STAGE_START);
        ctx.updateProgress(STAGE_START, "Bắt đầu phân đoạn bằng AI");

        Path output = PythonRuntime.resolveProjectRoot().resolve("cache")
                .resolve("ai_analyze_" + ctx.getJobId() + ".json");

        List<String> command = new ArrayList<>(List.of(
                PythonRuntime.resolvePythonExecutable(), "-m", "backend.ai.cli",
                "--analyze-backend",
                "--video-name", video.getFileName() == null ? "video.mp4" : video.getFileName(),
                "--duration", String.valueOf(video.getDuration() == null ? 0.0 : video.getDuration()),
                "--output", output.toAbsolutePath().toString()
        ));
        if (video.getSha256Hash() != null && !video.getSha256Hash().isBlank()) {
            command.add("--hash");
            command.add(video.getSha256Hash());
        }

        // FR-9: ANALYZE cố định 10 phút.
        PythonRunner.Result result = pythonRunner.run(
                command, PythonRuntime.resolveProjectRoot(), ctx, Duration.ofMinutes(10));

        if (!Files.exists(output)) {
            throw new PythonJobException("ANALYZE_NO_OUTPUT",
                    "Phân tích xong nhưng không thấy tệp kết quả.");
        }

        JsonNode root = objectMapper.readTree(Files.readString(output, StandardCharsets.UTF_8));
        JsonNode segNode = root.get("segmentsData");
        if (segNode == null || segNode.isNull()) {
            throw new PythonJobException("ANALYZE_EMPTY",
                    "Kết quả phân tích không có phân đoạn nào.");
        }
        SegmentsDTO dto = objectMapper.treeToValue(segNode, SegmentsDTO.class);

        ctx.updateProgress(90, "Đang lưu phân đoạn vào cơ sở dữ liệu");

        // FR-2 + AC-9: ghi DB trước khi báo done, với origin='AI'.
        int topicCount = persistence.saveSegmentsToDatabase(videoId, dto.segments(), "AI");

        video.setStatus("READY");
        video.setProgress(100);
        video.setCurrentJobId(null);
        videoRepository.save(video);

        broadcaster.publishStatus(videoId, "READY", 100);
        broadcaster.publishDone(videoId, "READY");

        log.info("Video {} phân tích xong: {} topic (warnings: {})",
                videoId, topicCount, result.warnings().size());
        return "{\"status\":\"READY\",\"topics\":" + topicCount + "}";
    }
}

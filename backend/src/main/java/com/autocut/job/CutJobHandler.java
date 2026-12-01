package com.autocut.job;

import com.autocut.dto.Models.CutClipInfo;
import com.autocut.dto.Models.CutJobStatus;
import com.autocut.dto.Models.CutRequestDTO;
import com.autocut.dto.Models.Segment;
import com.autocut.service.BatchVideoCutService;
import com.autocut.video.CutResult;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Chạy job cắt video: mỗi phân đoạn thành một clip.
 *
 * <p><b>Vì sao gọi thẳng {@code videoCutter.cut} chứ không {@code submitCutJob}:</b>
 * {@code submitCutJob} chỉ đẩy việc vào thread pool riêng của
 * {@link BatchVideoCutService} rồi trả về ngay. Handler khi đó không biết clip
 * đã cắt xong hay chưa, nên {@code fileSizeBytes} và {@code executionTimeMs}
 * luôn bằng 0, {@code localPath} luôn null, và không ghi được {@code video_parts}.
 * Job báo COMPLETED trong khi chưa có tệp nào.
 *
 * <p><b>Huỷ:</b> kiểm {@link JobContext#isCancelRequested()} <b>giữa hai clip</b>.
 * Clip đang cắt dở vẫn hoàn tất để không để lại tệp hỏng, rồi mới dừng; các clip
 * đã xong được giữ nguyên (AC-5). Trả {@link #CANCELLED} để
 * {@link JobWorker} ghi CANCELLED và trả lại hạn mức — không được báo COMPLETED,
 * vì như vậy sẽ chốt chỗ hạn mức như một lần chạy thành công.
 */
@Component
public class CutJobHandler implements JobHandler {

    private static final Logger log = LoggerFactory.getLogger(CutJobHandler.class);

    /** Tiền tố mã kết quả: worker nhìn vào đây để biết job bị huỷ hay xong thật. */
    static final String CANCELLED = "CANCELLED_BY_USER";

    private final BatchVideoCutService cutService;
    private final ObjectMapper objectMapper;

    public CutJobHandler(BatchVideoCutService cutService) {
        this.cutService = cutService;
        this.objectMapper = new ObjectMapper();
    }

    @Override
    public JobType type() {
        return JobType.CUT;
    }

    @Override
    public String handle(JobContext ctx) throws Exception {
        CutRequestDTO request = objectMapper.readValue(ctx.getPayload(), CutRequestDTO.class);
        if (request.segments() == null || request.segments().isEmpty()) {
            throw new IllegalArgumentException("Danh sách phân đoạn cắt không được để trống.");
        }

        List<Segment> segments = request.segments();
        int total = segments.size();
        List<CutClipInfo> clips = new ArrayList<>();

        ctx.updateProgress(0, "Chuẩn bị cắt " + total + " phân đoạn");

        File sourceFile = cutService.resolveSourceVideoFile(request.videoName());
        if (sourceFile == null || !sourceFile.exists()) {
            throw new IllegalArgumentException(
                    "Không tìm thấy tệp video nguồn: " + request.videoName());
        }

        for (int i = 0; i < total; i++) {
            if (ctx.isCancelRequested()) {
                log.info("Job {} nhận yêu cầu huỷ — dừng sau {} clip", ctx.getJobId(), clips.size());
                return resultJson(CutJobStatus.FAILED, clips,
                        "Đã huỷ theo yêu cầu sau " + clips.size() + "/" + total + " clip",
                        CANCELLED);
            }

            Segment seg = segments.get(i);
            int percent = (int) Math.round((i * 100.0) / total);
            String topicLabel = seg.topic() != null && !seg.topic().isBlank()
                    ? seg.topic()
                    : ("phân đoạn " + (i + 1));
            ctx.updateProgress(percent, "Đang cắt clip " + (i + 1) + "/" + total + ": " + topicLabel);

            Path outputPath = cutService.clipOutputPath(request, i + 1, seg);

            CutResult cutRes;
            try {
                cutRes = cutService.cutOneClip(sourceFile, outputPath, seg, request.totalDuration());
            } catch (Exception ex) {
                throw new RetryableJobException("CUT_FAILED",
                        "Không cắt được phân đoạn " + (i + 1) + ": " + ex.getMessage(), ex);
            }

            if (!cutRes.success()) {
                // Cắt hỏng là lỗi tạm thời (đĩa đầy, ffmpeg bận) — để worker thử lại.
                throw new RetryableJobException("CUT_FAILED",
                        "Cắt phân đoạn " + (i + 1) + " thất bại: " + cutRes.errorMessage());
            }

            long fileSize = Files.exists(outputPath) ? Files.size(outputPath) : 0L;
            clips.add(new CutClipInfo(
                    i + 1,                                    // index
                    outputPath.getFileName().toString(),      // name
                    seg.topic(),                              // topic
                    seg.start(),                              // start
                    seg.end(),                                // end
                    cutRes.start(),                           // paddedStart
                    cutRes.end(),                             // paddedEnd
                    fileSize,                                 // fileSizeBytes — số thật
                    cutRes.executionTimeMs(),                 // executionTimeMs — số thật
                    null,                                     // url — presigned khi tải (AD-3)
                    outputPath.toAbsolutePath().toString()    // localPath
            ));

            // Ghi video_parts ngay sau mỗi clip (AC-10). Lỗi ghi DB không được làm
            // hỏng cả job: clip đã có trên đĩa, chỉ thiếu bản ghi phụ.
            try {
                cutService.upsertVideoPart(ctx.getVideoId(), i + 1, seg, outputPath, fileSize);
            } catch (Exception ex) {
                log.warn("Job {}: không ghi được video_parts cho clip {}: {}",
                        ctx.getJobId(), i + 1, ex.getMessage());
            }
        }

        ctx.updateProgress(100, "Đã cắt xong " + total + " clip");
        return resultJson(CutJobStatus.COMPLETED, clips, "Hoàn tất " + total + " clip", null);
    }

    private String resultJson(CutJobStatus status, List<CutClipInfo> clips, String message, String error)
            throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("status", status.name());
        body.put("message", message);
        body.put("clips", clips);
        if (error != null) {
            body.put("error", error);
        }
        return objectMapper.writeValueAsString(body);
    }
}

package com.autocut.job;

import com.autocut.dto.Models.CutClipInfo;
import com.autocut.dto.Models.CutJobStatus;
import com.autocut.dto.Models.CutRequestDTO;
import com.autocut.service.BatchVideoCutService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.io.File;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Chạy job cắt video: mỗi phân đoạn thành một clip, cắt song song nhiều clip.
 *
 * <p><b>Vì sao không dùng {@code submitCutJob}:</b> hàm đó chỉ đẩy việc vào thread
 * pool riêng rồi trả về ngay. Handler khi đó không biết clip đã cắt xong hay chưa,
 * nên {@code fileSizeBytes} và {@code executionTimeMs} luôn bằng 0, {@code localPath}
 * luôn null, và không ghi được {@code video_parts}. Job báo COMPLETED trong khi chưa
 * có tệp nào.
 *
 * <p><b>Cắt song song:</b> giao cho {@link BatchVideoCutService#cutAllClips}, hàm này
 * trả về khi TẤT CẢ clip đã xong nên số liệu vẫn thật, và tự ghi {@code video_parts}
 * cho từng clip. Pool nằm trong {@code CutConfig} theo AD-10, không tạo ở đây.
 *
 * <p><b>Huỷ:</b> {@link JobContext#isCancelRequested()} được kiểm ở đầu mỗi clip.
 * Clip đang cắt dở vẫn hoàn tất để không để lại tệp hỏng trên đĩa. Trả
 * {@link #CANCELLED} để {@link JobWorker} ghi CANCELLED và trả lại hạn mức — không
 * được báo COMPLETED, vì như vậy sẽ chốt chỗ hạn mức như một lần chạy thành công.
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

        int total = request.segments().size();
        ctx.updateProgress(0, "Chuẩn bị cắt " + total + " phân đoạn");

        File sourceFile = cutService.resolveSourceVideoFile(request.videoName());
        if (sourceFile == null || !sourceFile.exists()) {
            throw new IllegalArgumentException(
                    "Không tìm thấy tệp video nguồn: " + request.videoName());
        }

        BatchVideoCutService.CutOutcome outcome;
        try {
            outcome = cutService.cutAllClips(
                    request,
                    sourceFile,
                    ctx.getVideoId(),
                    ctx::isCancelRequested,
                    ctx::updateProgress);
        } catch (com.autocut.service.CutClipException ex) {
            // Dịch sang lỗi có thể thử lại: đĩa đầy hay ffmpeg bận là tạm thời,
            // worker nên thử lại thay vì đánh FAILED luôn.
            throw new RetryableJobException(ex.getCode(), ex.getMessage(), ex);
        }

        List<CutClipInfo> clips = outcome.clips();
        if (outcome.cancelled()) {
            log.info("Job {} nhận yêu cầu huỷ — dừng sau {} clip", ctx.getJobId(), clips.size());
            return resultJson(CutJobStatus.FAILED, clips,
                    "Đã huỷ theo yêu cầu sau " + clips.size() + "/" + total + " clip",
                    CANCELLED);
        }

        ctx.updateProgress(100, "Đã cắt xong " + clips.size() + " clip");
        return resultJson(CutJobStatus.COMPLETED, clips,
                "Hoàn tất " + clips.size() + "/" + total + " clip", null);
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

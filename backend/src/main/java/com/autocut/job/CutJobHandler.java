package com.autocut.job;

import com.autocut.dto.Models.CutClipInfo;
import com.autocut.dto.Models.CutJobStatus;
import com.autocut.dto.Models.CutRequestDTO;
import com.autocut.dto.Models.Segment;
import com.autocut.service.BatchVideoCutService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Chạy job cắt video: mỗi phân đoạn thành một clip.
 *
 * <p>Điểm quan trọng: kiểm {@link JobContext#isCancelRequested()} <b>giữa hai
 * clip</b>. Clip đang cắt dở vẫn hoàn tất để không để lại tệp hỏng, rồi mới
 * dừng; các clip đã xong được giữ nguyên (AC-5).
 */
@Component
public class CutJobHandler implements JobHandler {

    private static final Logger log = LoggerFactory.getLogger(CutJobHandler.class);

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

        for (int i = 0; i < total; i++) {
            if (ctx.isCancelRequested()) {
                log.info("Job {} nhận yêu cầu huỷ — dừng sau {} clip", ctx.getJobId(), clips.size());
                return resultJson(CutJobStatus.FAILED, clips,
                        "Đã huỷ theo yêu cầu", "CANCELLED_BY_USER");
            }

            Segment seg = segments.get(i);
            int percent = (int) Math.round((i * 100.0) / total);
            String topicLabel = seg.topic() != null && !seg.topic().isBlank()
                    ? seg.topic()
                    : ("phân đoạn " + (i + 1));
            ctx.updateProgress(percent, "Đang cắt clip " + (i + 1) + "/" + total + ": " + topicLabel);

            try {
                CutRequestDTO single = new CutRequestDTO(
                        request.user(), request.lesson(), request.videoName(),
                        request.totalDuration(), List.of(seg));
                cutService.submitCutJob(single);

                clips.add(new CutClipInfo(
                        i + 1,                       // index
                        topicLabel,                  // name
                        seg.topic(),                 // topic
                        seg.start(),                 // start
                        seg.end(),                   // end
                        seg.start(),                 // paddedStart
                        seg.end(),                   // paddedEnd
                        0L,                          // fileSizeBytes — cập nhật khi ghi xong
                        0L,                          // executionTimeMs
                        null,                        // url — sinh presigned khi tải (AD-3)
                        null                         // localPath
                ));
            } catch (Exception ex) {
                throw new RetryableJobException("CUT_FAILED",
                        "Không cắt được phân đoạn " + (i + 1) + ": " + ex.getMessage(), ex);
            }
        }

        ctx.updateProgress(100, "Đã cắt xong " + total + " clip");
        return resultJson(CutJobStatus.COMPLETED, clips, "Hoàn tất", null);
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

package com.autocut.controller;

import com.autocut.auth.AccessService;
import com.autocut.auth.AuthPrincipal;
import com.autocut.entity.VideoEntity;
import com.autocut.job.JobEntity;
import com.autocut.job.JobService;
import com.autocut.job.JobType;
import com.autocut.pipeline.VideoEventBroadcaster;
import com.autocut.repository.VideoRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * API pipeline video (F10 §6.2).
 *
 * <p>Đường dẫn là {@code /api/v1/videos} theo spec. {@code VideoController} cũ ở
 * {@code /api/video} vẫn giữ nguyên cho tới khi frontend chuyển xong (FR-8 giữ
 * endpoint cũ 1 sprint).
 */
@RestController
@RequestMapping("/api/v1/videos")
public class VideoPipelineController {

    private static final Logger log = LoggerFactory.getLogger(VideoPipelineController.class);

    private final VideoRepository videoRepository;
    private final JobService jobService;
    private final AccessService accessService;
    private final VideoEventBroadcaster broadcaster;

    public VideoPipelineController(VideoRepository videoRepository,
                                   JobService jobService,
                                   AccessService accessService,
                                   VideoEventBroadcaster broadcaster) {
        this.videoRepository = videoRepository;
        this.jobService = jobService;
        this.accessService = accessService;
        this.broadcaster = broadcaster;
    }

    /**
     * Chạy lại analyze (sau khi đổi outline). Trả 202 + jobId.
     *
     * <p>402 khi vượt hạn mức là do {@link JobService#enqueue} ném
     * {@code QUOTA_EXCEEDED} từ {@code QuotaService.reserveForJob} — và vì reserve
     * nằm trong cùng transaction với việc lưu job, không có dòng nào được tạo.
     */
    @PostMapping("/{id}/analyze")
    public ResponseEntity<Map<String, Object>> analyze(
            @PathVariable("id") Long videoId,
            @AuthenticationPrincipal AuthPrincipal principal) {

        VideoEntity video = accessService.require(principal, videoId, AccessService.Action.EDIT);

        JobEntity job = jobService.enqueue(
                JobType.ANALYZE, video.getOwnerId(), videoId,
                "{\"videoId\":" + videoId + "}", estimateMinutes(video.getDuration()));

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("videoId", videoId);
        body.put("jobId", job.getId());
        body.put("status", video.getStatus());
        body.put("eventsUrl", "/api/v1/videos/" + videoId + "/events");
        return ResponseEntity.status(HttpStatus.ACCEPTED).body(body);
    }

    /** Trạng thái hiện tại, cho client không dùng SSE. */
    @GetMapping("/{id}/status")
    public Map<String, Object> status(@PathVariable("id") Long videoId,
                                      @AuthenticationPrincipal AuthPrincipal principal) {
        VideoEntity video = accessService.require(principal, videoId, AccessService.Action.VIEW);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("videoId", videoId);
        body.put("status", video.getStatus());
        body.put("percent", video.getProgress() == null ? 0 : video.getProgress());
        body.put("jobId", video.getCurrentJobId());
        return body;
    }

    /**
     * Kênh SSE (FR-6).
     *
     * <p>Vé đã được {@link com.autocut.auth.TicketAuthFilter} tiêu thụ trước khi
     * vào đây — controller <b>không</b> gọi {@code consume} lần nữa, vì vé chỉ
     * dùng một lần và lần thứ hai sẽ luôn nhận 401.
     *
     * <p>Còn phải kiểm quyền trên video: vé hợp lệ chỉ chứng minh danh tính,
     * không chứng minh người đó được xem video này (AC-8).
     */
    @GetMapping(value = "/{id}/events", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public ResponseEntity<SseEmitter> events(@PathVariable("id") Long videoId,
                                             @AuthenticationPrincipal AuthPrincipal principal) {

        if (principal == null) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "TICKET_INVALID");
        }

        VideoEntity video;
        try {
            video = accessService.require(principal, videoId, AccessService.Action.VIEW);
        } catch (AccessService.VideoNotFoundException ex) {
            // AC-8: người không có quyền xin vé cho video người khác phải nhận 404.
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "VIDEO_NOT_FOUND");
        }

        int percent = video.getProgress() == null ? 0 : video.getProgress();
        VideoEventBroadcaster.Subscription sub =
                broadcaster.subscribe(videoId, principal.userId(), video.getStatus(), percent);

        if (!sub.accepted()) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "SSE_LIMIT_REACHED");
        }

        log.debug("Mở kênh SSE cho video {} (user {})", videoId, principal.userId());

        // X-Accel-Buffering: Nginx gom dữ liệu theo mặc định và SSE sẽ tới thành
        // từng cục trễ hàng chục giây (§9). Cache-Control: no-cache để proxy không
        // giữ lại stream.
        HttpHeaders headers = new HttpHeaders();
        headers.set("X-Accel-Buffering", "no");
        headers.setCacheControl("no-cache");
        return ResponseEntity.ok().headers(headers).body(sub.emitter());
    }

    private static int estimateMinutes(Double durationSeconds) {
        if (durationSeconds == null || durationSeconds <= 0) {
            return 1;
        }
        return Math.max(1, (int) Math.ceil(durationSeconds / 60.0));
    }
}

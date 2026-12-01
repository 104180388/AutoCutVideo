package com.autocut.controller;

import com.autocut.auth.AccessService;
import com.autocut.auth.AuthPrincipal;
import com.autocut.entity.VideoEntity;
import com.autocut.job.JobEntity;
import com.autocut.job.JobService;
import com.autocut.job.JobType;
import com.autocut.pipeline.VideoEventBroadcaster;
import com.autocut.repository.VideoRepository;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.http.ResponseEntity;

import java.util.Map;
import java.util.UUID;

/**
 * F10 §6.2: quyền và mã lỗi của 4 endpoint pipeline.
 *
 * <p>Ba mã dễ lẫn (AD-2): 404 khi không xem được video, 403 khi xem được nhưng
 * không được sửa, 401 khi vé sai. Nhầm 404 thành 403 là tiết lộ video có tồn tại.
 */
class VideoPipelineControllerTest {

    private static final AuthPrincipal OWNER =
            new AuthPrincipal(7L, "a@b.c", "INSTRUCTOR", false, null);
    private static final AuthPrincipal OTHER =
            new AuthPrincipal(8L, "x@y.z", "INSTRUCTOR", false, null);
    private static final AuthPrincipal VIEWER =
            new AuthPrincipal(9L, "v@w.u", "VIEWER", false, null);

    private VideoRepository videoRepository;
    private JobService jobService;
    private VideoEventBroadcaster broadcaster;
    private VideoPipelineController controller;

    @BeforeEach
    void setUp() {
        videoRepository = Mockito.mock(VideoRepository.class);
        jobService = Mockito.mock(JobService.class);
        broadcaster = new VideoEventBroadcaster();
        controller = new VideoPipelineController(
                videoRepository, jobService, new AccessService(videoRepository), broadcaster);
    }

    private VideoEntity video(Long ownerId) {
        VideoEntity v = new VideoEntity();
        v.setId(42L);
        v.setOwnerId(ownerId);
        v.setFileName("bai-giang.mp4");
        v.setStatus("UPLOADED");
        v.setProgress(0);
        v.setDuration(600.0);
        Mockito.when(videoRepository.findById(42L)).thenReturn(java.util.Optional.of(v));
        return v;
    }

    @Test
    void analyze_returns202_withJobId() {
        video(7L);
        UUID jobId = UUID.randomUUID();
        JobEntity job = new JobEntity();
        job.setId(jobId);
        Mockito.when(jobService.enqueue(Mockito.eq(JobType.ANALYZE), Mockito.eq(7L),
                Mockito.eq(42L), Mockito.anyString(), Mockito.anyInt())).thenReturn(job);

        ResponseEntity<Map<String, Object>> res = controller.analyze(42L, OWNER);

        Assertions.assertEquals(202, res.getStatusCode().value());
        Assertions.assertEquals(jobId, res.getBody().get("jobId"));
        Assertions.assertEquals(42L, res.getBody().get("videoId"));
        Assertions.assertEquals("/api/v1/videos/42/events", res.getBody().get("eventsUrl"));
    }

    @Test
    void analyze_estimatesMinutesFromDuration() {
        video(7L);
        Mockito.when(jobService.enqueue(Mockito.any(), Mockito.anyLong(), Mockito.anyLong(),
                Mockito.anyString(), Mockito.anyInt())).thenReturn(new JobEntity());

        controller.analyze(42L, OWNER);

        // 600 giây = 10 phút → hạn mức giữ chỗ đúng 10 (FR-8b).
        Mockito.verify(jobService).enqueue(Mockito.eq(JobType.ANALYZE), Mockito.eq(7L),
                Mockito.eq(42L), Mockito.anyString(), Mockito.eq(10));
    }

    @Test
    void analyze_noAccess_returns404() {
        video(7L);

        Assertions.assertThrows(AccessService.VideoNotFoundException.class,
                () -> controller.analyze(42L, OTHER),
                "Người không xem được video phải nhận 404, không phải 403 (AD-2)");
    }

    @Test
    void analyze_viewerOnly_returns403() {
        video(9L);

        Assertions.assertThrows(AccessService.ForbiddenActionException.class,
                () -> controller.analyze(42L, VIEWER),
                "VIEWER xem được nhưng không được chạy analyze (AD-2)");
    }

    @Test
    void analyze_missingVideo_returns404() {
        Mockito.when(videoRepository.findById(99L)).thenReturn(java.util.Optional.empty());

        Assertions.assertThrows(AccessService.VideoNotFoundException.class,
                () -> controller.analyze(99L, OWNER));
    }

    @Test
    void status_returnsCurrentProgress() {
        VideoEntity v = video(7L);
        v.setStatus("TRANSCRIBING");
        v.setProgress(37);

        Map<String, Object> body = controller.status(42L, OWNER);

        Assertions.assertEquals("TRANSCRIBING", body.get("status"));
        Assertions.assertEquals((short) 37, body.get("percent"));
    }

    @Test
    void events_withoutAuthentication_returns401() {
        Assertions.assertThrows(org.springframework.web.server.ResponseStatusException.class,
                () -> controller.events(42L, null),
                "Không có danh tính nghĩa là vé sai hoặc thiếu");
    }

    @Test
    void events_subscribesWithCurrentState() {
        VideoEntity v = video(7L);
        v.setStatus("ANALYZING");
        v.setProgress(85);

        ResponseEntity<org.springframework.web.servlet.mvc.method.annotation.SseEmitter> res =
                controller.events(42L, OWNER);

        Assertions.assertEquals(200, res.getStatusCode().value());
        Assertions.assertEquals("no", res.getHeaders().getFirst("X-Accel-Buffering"),
                "Thiếu header này thì Nginx gom dữ liệu và SSE tới trễ từng cục (§9)");
        Assertions.assertEquals(1, broadcaster.connectionCount(42L),
                "Kết nối mới phải nhận trạng thái hiện tại ngay (AC-3)");
    }

    @Test
    void events_forOtherUsersVideo_returns404() {
        video(7L);

        org.springframework.web.server.ResponseStatusException ex = Assertions.assertThrows(
                org.springframework.web.server.ResponseStatusException.class,
                () -> controller.events(42L, OTHER));

        Assertions.assertEquals(404, ex.getStatusCode().value(),
                "AC-8: xin vé cho video người khác phải nhận 404");
    }
}

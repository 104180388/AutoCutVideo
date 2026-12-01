package com.autocut.job;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Khoá 5 lỗi concurrency mà bản review chỉ ra. Mỗi test ứng với một lỗi; nếu ai
 * sửa code theo hướng làm test xanh mà không sửa đúng gốc, các test khác sẽ đỏ.
 */
class JobWorkerConcurrencyTest {

    private JobRepository repository;
    private JobQueue queue;
    private RecordingQuota quota;

    static class RecordingQuota implements QuotaService {
        final java.util.List<String> calls = new java.util.ArrayList<>();

        @Override
        public void reserveForJob(Long ownerId, JobType type, int estimatedMinutes) {
            calls.add("reserve");
        }

        @Override
        public void commit(UUID jobId) {
            calls.add("commit:" + jobId);
        }

        @Override
        public void release(UUID jobId) {
            calls.add("release:" + jobId);
        }
    }

    @BeforeEach
    void setUp() {
        repository = Mockito.mock(JobRepository.class);
        queue = Mockito.mock(JobQueue.class);
        quota = new RecordingQuota();
    }

    private JobWorker newWorker(List<JobHandler> handlers) {
        return new JobWorker(queue, repository, quota, handlers, "test-worker", 2, 2, 1, 2);
    }

    private JobContext newCtx(UUID id, JobType type, int attempt) {
        JobContext ctx = new JobContext(id, 42L, "test-worker", attempt, type, "{}", null);
        return ctx;
    }

    /**
     * Heartbeat phải tự chạy theo nhịp, không chỉ tồn tại.
     *
     * <p>Test gọi thẳng {@code renewHeartbeats()} nên không phát hiện được việc
     * mất {@code @Scheduled} — mà mất annotation nghĩa là không ai gọi, và mọi
     * job dài hơn 120s bị reaper cướp. Test này kiểm chính annotation.
     */
    @Test
    void renewHeartbeats_coScheduledDeTuChay() throws Exception {
        java.lang.reflect.Method m = JobWorker.class.getMethod("renewHeartbeats");
        org.springframework.scheduling.annotation.Scheduled scheduled =
                m.getAnnotation(org.springframework.scheduling.annotation.Scheduled.class);
        Assertions.assertNotNull(scheduled,
                "renewHeartbeats phải có @Scheduled, nếu không sẽ không ai gọi định kỳ");
        Assertions.assertTrue(scheduled.fixedDelayString().contains("heartbeat-interval-ms"),
                "Chu kỳ heartbeat phải cấu hình được qua autocut.jobs.heartbeat-interval-ms");
    }

    @Test
    void poll_coScheduledNhip1Giay() throws Exception {
        java.lang.reflect.Method m = JobWorker.class.getMethod("poll");
        org.springframework.scheduling.annotation.Scheduled scheduled =
                m.getAnnotation(org.springframework.scheduling.annotation.Scheduled.class);
        Assertions.assertNotNull(scheduled, "poll phải có @Scheduled");
        Assertions.assertEquals(1000L, scheduled.fixedDelay(), "FR-2: nhịp lấy job 1 giây");
    }

    // ---------------------------------------------------------------------
    // Lỗi 1: heartbeat không được gọi ở đâu → job dài hơn ngưỡng bị reaper cướp.
    // ---------------------------------------------------------------------
    @Test
    void renewHeartbeats_giaHanChoMoiJobDangChay() throws Exception {
        JobQueue realQueue = Mockito.mock(JobQueue.class);
        Mockito.when(realQueue.heartbeat(Mockito.any(), Mockito.anyString(), Mockito.anyInt()))
                .thenReturn(1);

        JobHandler handler = Mockito.mock(JobHandler.class);
        Mockito.when(handler.type()).thenReturn(JobType.CUT);
        JobWorker worker = new JobWorker(realQueue, repository, quota, List.of(handler),
                "test-worker", 2, 2, 1, 2);

        UUID a = UUID.randomUUID();
        UUID b = UUID.randomUUID();
        @SuppressWarnings("unchecked")
        java.util.Map<UUID, JobContext> running =
                (java.util.Map<UUID, JobContext>) ReflectionTestUtils.getField(worker, "running");
        running.put(a, newCtx(a, JobType.CUT, 1));
        running.put(b, newCtx(b, JobType.CUT, 1));

        worker.renewHeartbeats();

        Mockito.verify(realQueue).heartbeat(a, "test-worker", 1);
        Mockito.verify(realQueue).heartbeat(b, "test-worker", 1);
    }

    @Test
    void renewHeartbeats_biThuHoi_thiYeuCauHuy() throws Exception {
        JobQueue realQueue = Mockito.mock(JobQueue.class);
        // Trả 0 = job đã bị reaper thu hồi hoặc đã bị huỷ
        Mockito.when(realQueue.heartbeat(Mockito.any(), Mockito.anyString(), Mockito.anyInt()))
                .thenReturn(0);

        JobHandler handler = Mockito.mock(JobHandler.class);
        Mockito.when(handler.type()).thenReturn(JobType.CUT);
        JobWorker worker = new JobWorker(realQueue, repository, quota, List.of(handler),
                "test-worker", 2, 2, 1, 2);

        UUID id = UUID.randomUUID();
        JobContext ctx = newCtx(id, JobType.CUT, 1);
        @SuppressWarnings("unchecked")
        java.util.Map<UUID, JobContext> running =
                (java.util.Map<UUID, JobContext>) ReflectionTestUtils.getField(worker, "running");
        running.put(id, ctx);

        worker.renewHeartbeats();

        Assertions.assertTrue(ctx.isCancelRequested(),
                "Heartbeat trả 0 nghĩa là mất quyền giữ job — phải dừng handler thay vì chạy tiếp");
    }

    // ---------------------------------------------------------------------
    // Lỗi 2: running là HashMap → đọc/ghi đồng thời từ nhiều thread.
    // ---------------------------------------------------------------------
    @Test
    void running_laConcurrentMap_deChiuDuocGhiDongThoi() throws Exception {
        JobHandler handler = Mockito.mock(JobHandler.class);
        Mockito.when(handler.type()).thenReturn(JobType.CUT);
        JobWorker worker = newWorker(List.of(handler));

        Object running = ReflectionTestUtils.getField(worker, "running");
        Assertions.assertTrue(running instanceof java.util.concurrent.ConcurrentHashMap,
                "running phải là ConcurrentHashMap: poll() đọc còn run() xoá từ thread pool khác");

        @SuppressWarnings("unchecked")
        java.util.Map<UUID, JobContext> map = (java.util.Map<UUID, JobContext>) running;
        int threads = 8;
        int perThread = 500;
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(threads);
        java.util.List<Throwable> errors = java.util.Collections.synchronizedList(new java.util.ArrayList<>());

        for (int t = 0; t < threads; t++) {
            new Thread(() -> {
                try {
                    start.await();
                    for (int i = 0; i < perThread; i++) {
                        UUID id = UUID.randomUUID();
                        map.put(id, newCtx(id, JobType.CUT, 1));
                        map.values().stream().count();
                        map.remove(id);
                    }
                } catch (Throwable ex) {
                    errors.add(ex);
                } finally {
                    done.countDown();
                }
            }).start();
        }

        start.countDown();
        Assertions.assertTrue(done.await(30, TimeUnit.SECONDS), "Test treo — có deadlock");
        Assertions.assertTrue(errors.isEmpty(),
                "Ghi/đọc đồng thời trên running ném lỗi: " + errors.stream().findFirst().orElse(null));
    }

    // ---------------------------------------------------------------------
    // Lỗi 3: handleRetryable đọc-rồi-ghi không fencing → ghi đè job của worker mới.
    // ---------------------------------------------------------------------
    @Test
    void handleRetryable_khongGhiDeJobCuaWorkerKhac() throws Exception {
        UUID id = UUID.randomUUID();
        JobEntity job = new JobEntity();
        job.setId(id);
        job.setMaxAttempts((short) 3);
        Mockito.when(repository.findById(id)).thenReturn(java.util.Optional.of(job));

        // Worker khác đã tiếp quản: requeueForRetry trả 0
        Mockito.when(queue.requeueForRetry(Mockito.eq(id), Mockito.anyString(), Mockito.anyInt(),
                Mockito.any(Instant.class), Mockito.anyString(), Mockito.anyString())).thenReturn(0);

        JobHandler handler = Mockito.mock(JobHandler.class);
        Mockito.when(handler.type()).thenReturn(JobType.CUT);
        Mockito.when(handler.handle(Mockito.any()))
                .thenThrow(new RetryableJobException("TEMP", "lỗi tạm"));
        JobWorker worker = newWorker(List.of(handler));

        JobContext ctx = newCtx(id, JobType.CUT, 1);
        ReflectionTestUtils.invokeMethod(worker, "run", ctx);

        // Phải dùng lệnh có điều kiện, KHÔNG được repository.save() mù
        Mockito.verify(queue).requeueForRetry(Mockito.eq(id), Mockito.eq("test-worker"),
                Mockito.eq(1), Mockito.any(Instant.class), Mockito.eq("TEMP"), Mockito.anyString());
        Mockito.verify(repository, Mockito.never()).save(Mockito.any(JobEntity.class));
    }

    // ---------------------------------------------------------------------
    // Lỗi 4: hết lượt thử trong handleRetryable quên release quota.
    // ---------------------------------------------------------------------
    @Test
    void handleRetryable_hetLuotThiTraLaiHanMuc() throws Exception {
        UUID id = UUID.randomUUID();
        JobEntity job = new JobEntity();
        job.setId(id);
        job.setMaxAttempts((short) 1);
        Mockito.when(repository.findById(id)).thenReturn(java.util.Optional.of(job));
        Mockito.when(queue.finishJob(Mockito.eq(id), Mockito.anyString(), Mockito.anyInt(),
                Mockito.eq(JobStatus.FAILED), Mockito.any(), Mockito.anyString(), Mockito.anyString()))
                .thenReturn(1);

        JobHandler handler = Mockito.mock(JobHandler.class);
        Mockito.when(handler.type()).thenReturn(JobType.CUT);
        Mockito.when(handler.handle(Mockito.any()))
                .thenThrow(new RetryableJobException("TEMP", "lỗi tạm"));
        JobWorker worker = newWorker(List.of(handler));

        ReflectionTestUtils.invokeMethod(worker, "run", newCtx(id, JobType.CUT, 1));

        Assertions.assertTrue(quota.calls.contains("release:" + id),
                "Job hỏng hẳn vẫn ăn phút hạn mức nếu không release");
    }

    // ---------------------------------------------------------------------
    // Lỗi 5: handler dừng vì huỷ vẫn bị ghi COMPLETED + commit quota.
    // ---------------------------------------------------------------------
    @Test
    void run_handlerBaoHuy_thiGhiCancelledVaLayLaiHanMuc() throws Exception {
        UUID id = UUID.randomUUID();
        Mockito.when(queue.finishCancelled(Mockito.eq(id), Mockito.anyString(), Mockito.anyInt(),
                Mockito.any(), Mockito.anyString())).thenReturn(1);

        JobHandler handler = Mockito.mock(JobHandler.class);
        Mockito.when(handler.type()).thenReturn(JobType.CUT);
        Mockito.when(handler.handle(Mockito.any())).thenAnswer(inv -> {
            JobContext c = inv.getArgument(0);
            c.requestCancel();
            return "{\"status\":\"FAILED\",\"error\":\"CANCELLED_BY_USER\"}";
        });
        JobWorker worker = newWorker(List.of(handler));

        ReflectionTestUtils.invokeMethod(worker, "run", newCtx(id, JobType.CUT, 1));

        Mockito.verify(queue).finishCancelled(Mockito.eq(id), Mockito.anyString(),
                Mockito.anyInt(), Mockito.any(), Mockito.anyString());
        Mockito.verify(queue, Mockito.never()).finishJob(Mockito.eq(id), Mockito.anyString(),
                Mockito.anyInt(), Mockito.eq(JobStatus.COMPLETED), Mockito.any(),
                Mockito.any(), Mockito.any());
        Assertions.assertTrue(quota.calls.contains("release:" + id),
                "Huỷ phải trả lại hạn mức, không được chốt như lần chạy thành công");
        Assertions.assertFalse(quota.calls.contains("commit:" + id),
                "Huỷ không được commit hạn mức");
    }
}

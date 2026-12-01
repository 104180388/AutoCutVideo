package com.autocut.job;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * F09 FR-9b — giữ chỗ hạn mức.
 *
 * <p>Bản no-op phải cho qua mọi job, nhưng {@link JobService} và {@link JobWorker}
 * phải THẬT SỰ gọi tới nó. Nếu ai xoá lời gọi, test này đỏ ngay — đó là toàn bộ
 * mục đích: giữ chỗ hook để F16/F49 cắm vào mà không phải sửa phía gọi.
 */
class QuotaServiceTest {

    private JobRepository repository;
    private JobQueue queue;
    private RecordingQuota quota;
    private JobService service;

    /** Bản ghi lại để kiểm chứng thay vì dùng NO_OP câm lặng. */
    static class RecordingQuota implements QuotaService {
        final List<String> calls = new ArrayList<>();
        RuntimeException failOnReserve;

        @Override
        public void reserveForJob(Long ownerId, JobType type, int estimatedMinutes) {
            calls.add("reserve:" + ownerId + ":" + type + ":" + estimatedMinutes);
            if (failOnReserve != null) {
                throw failOnReserve;
            }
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
        service = new JobService(repository, queue, quota);
    }

    @Test
    void noOp_khongNemVaKhongLamGi() {
        // Không có hạn mức (F16/F49 chưa có) thì mọi lời gọi phải im lặng.
        Assertions.assertDoesNotThrow(() ->
                QuotaService.NO_OP.reserveForJob(1L, JobType.CUT, 999));
        Assertions.assertDoesNotThrow(() -> QuotaService.NO_OP.commit(UUID.randomUUID()));
        Assertions.assertDoesNotThrow(() -> QuotaService.NO_OP.release(UUID.randomUUID()));
    }

    @Test
    void enqueue_goiReserveTruocKhiLuuJob() {
        JobEntity saved = new JobEntity();
        saved.setStatus(JobStatus.QUEUED);
        Mockito.when(repository.save(Mockito.any(JobEntity.class))).thenReturn(saved);

        service.enqueue(JobType.CUT, 7L, 42L, "{}", 12);

        Assertions.assertEquals(1, quota.calls.size(), "enqueue phải gọi reserveForJob đúng một lần");
        Assertions.assertEquals("reserve:7:CUT:12", quota.calls.get(0),
                "Phải truyền đúng chủ, đúng loại job và đúng số phút ước tính");

        // Thứ tự "giữ chỗ TRƯỚC, ghi job SAU" không cần inOrder ở đây: test
        // enqueue_vuotHanMuc_nemRaVaKhongLuuJob đã chứng minh trực tiếp — reserve
        // ném thì repository.save không bao giờ được gọi.
    }

    @Test
    void enqueue_vuotHanMuc_nemRaVaKhongLuuJob() {
        quota.failOnReserve = new QuotaService.QuotaExceededException("QUOTA_EXCEEDED", "Hết hạn mức");

        Assertions.assertThrows(QuotaService.QuotaExceededException.class,
                () -> service.enqueue(JobType.ANALYZE, 7L, 42L, "{}", 8));

        Mockito.verify(repository, Mockito.never()).save(Mockito.any(JobEntity.class));
    }

    @Test
    void enqueue_chuJobNull_vanGoiReserveVoiOwnerIdNull() {
        // Job hệ thống không có chủ. Bản thật (F16/F49) tự biết miễn giữ chỗ;
        // F09 vẫn phải chuyển tiếp để phía đó quyết định, không tự ý bỏ qua.
        JobEntity saved = new JobEntity();
        Mockito.when(repository.save(Mockito.any(JobEntity.class))).thenReturn(saved);

        service.enqueue(JobType.CUT, null, 42L, "{}", 5);

        Assertions.assertEquals("reserve:null:CUT:5", quota.calls.get(0));
    }

    @Test
    void worker_commitKhiFencingThang() throws Exception {
        JobWorker worker = newWorker();
        UUID id = UUID.randomUUID();
        JobContext ctx = Mockito.mock(JobContext.class);
        Mockito.when(ctx.getJobId()).thenReturn(id);
        Mockito.when(ctx.getType()).thenReturn(JobType.CUT);
        Mockito.when(ctx.getAttempt()).thenReturn(1);

        Mockito.when(queue.finishJob(Mockito.eq(id), Mockito.anyString(), Mockito.anyInt(),
                        Mockito.eq(JobStatus.COMPLETED), Mockito.any(), Mockito.any(), Mockito.any()))
                .thenReturn(1);

        invokeRun(worker, ctx);

        Assertions.assertTrue(quota.calls.contains("commit:" + id),
                "Fencing thắng thì phải chốt chỗ hạn mức");
    }

    @Test
    void worker_khongCommitKhiBiTiepQuan() throws Exception {
        JobWorker worker = newWorker();
        UUID id = UUID.randomUUID();
        JobContext ctx = Mockito.mock(JobContext.class);
        Mockito.when(ctx.getJobId()).thenReturn(id);
        Mockito.when(ctx.getType()).thenReturn(JobType.CUT);
        Mockito.when(ctx.getAttempt()).thenReturn(1);

        // Worker cũ: ghi trượt vì job đã bị reaper thu hồi và worker khác lấy.
        Mockito.when(queue.finishJob(Mockito.any(), Mockito.anyString(), Mockito.anyInt(),
                        Mockito.any(), Mockito.any(), Mockito.any(), Mockito.any()))
                .thenReturn(0);

        invokeRun(worker, ctx);

        Assertions.assertFalse(quota.calls.contains("commit:" + id),
                "Ghi trượt thì KHÔNG được commit hộ lần chạy mới");
    }

    private JobWorker newWorker() throws Exception {
        JobHandler handler = Mockito.mock(JobHandler.class);
        Mockito.when(handler.type()).thenReturn(JobType.CUT);
        Mockito.when(handler.handle(Mockito.any())).thenReturn("{}");

        JobWorker w = new JobWorker(queue, repository, quota, List.of(handler),
                "test-worker", 2, 2, 1, 2);
        ReflectionTestUtils.setField(w, "running",
                new java.util.HashMap<UUID, JobContext>());
        return w;
    }

    /** Gọi thẳng {@code run} vì nó private — test hành vi, không test đường vào. */
    private void invokeRun(JobWorker worker, JobContext ctx) {
        ReflectionTestUtils.invokeMethod(worker, "run", ctx);
    }
}

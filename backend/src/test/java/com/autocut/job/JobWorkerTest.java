package com.autocut.job;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

class JobWorkerTest {

    private JobRepository jobRepository;
    private JobHandler cutHandler;
    private JobWorker worker;

    @BeforeEach
    void setUp() {
        jobRepository = Mockito.mock(JobRepository.class);
        cutHandler = Mockito.mock(JobHandler.class);
        Mockito.when(cutHandler.type()).thenReturn(JobType.CUT);
        worker = new JobWorker(jobRepository, List.of(cutHandler), "worker-test", 2, 2);
    }

    private JobEntity createRunningJob(short attempt, short maxAttempts) {
        JobEntity job = new JobEntity(JobType.CUT, 1L, 10L, "{}");
        job.setId(UUID.randomUUID());
        job.setStatus(JobStatus.RUNNING);
        job.setLockedBy("worker-test");
        job.setAttempts(attempt);
        job.setMaxAttempts(maxAttempts);
        return job;
    }

    @Test
    @DisplayName("Thực thi thành công gọi completeJobWithFencing")
    void executeJob_success_completesWithFencing() throws Exception {
        JobEntity job = createRunningJob((short) 1, (short) 5);
        Mockito.when(cutHandler.handle(Mockito.any(JobContext.class))).thenReturn("{\"clips\":3}");
        Mockito.when(jobRepository.completeJobWithFencing(
                Mockito.eq(job.getId()), Mockito.eq("worker-test"), Mockito.eq((short) 1),
                Mockito.eq("{\"clips\":3}"), Mockito.anyString(), Mockito.any(Instant.class)
        )).thenReturn(1);

        worker.executeJob(job);

        Mockito.verify(jobRepository).completeJobWithFencing(
                Mockito.eq(job.getId()), Mockito.eq("worker-test"), Mockito.eq((short) 1),
                Mockito.eq("{\"clips\":3}"), Mockito.anyString(), Mockito.any(Instant.class)
        );
    }

    @Test
    @DisplayName("RetryableJobException ở lần < 5 đưa lại vào QUEUED với backoff 1-2-4-8 phút")
    void executeJob_retryableException_requeuesWithExponentialBackoff() throws Exception {
        JobEntity job = createRunningJob((short) 2, (short) 5);
        Mockito.when(cutHandler.handle(Mockito.any(JobContext.class)))
                .thenThrow(new RetryableJobException("R2_TIMEOUT", "Mất kết nối tạm thời"));

        Instant before = Instant.now();
        worker.executeJob(job);

        ArgumentCaptor<Instant> runAfterCaptor = ArgumentCaptor.forClass(Instant.class);
        Mockito.verify(jobRepository).requeueForRetryWithFencing(
                Mockito.eq(job.getId()),
                Mockito.eq("worker-test"),
                Mockito.eq((short) 2),
                runAfterCaptor.capture(),
                Mockito.eq("R2_TIMEOUT"),
                Mockito.contains("Mất kết nối tạm thời"),
                Mockito.any(Instant.class)
        );

        long waitSeconds = Duration.between(before, runAfterCaptor.getValue()).getSeconds();
        Assertions.assertTrue(waitSeconds >= 115 && waitSeconds <= 125,
                "Lần thử 2 phải chờ ~2 phút (120s), thực tế: " + waitSeconds + "s");
    }

    @Test
    @DisplayName("Đạt tối đa 5 lần vẫn lỗi Retryable thì dừng hẳn và chuyển FAILED")
    void executeJob_maxAttemptsReached_marksFailed() throws Exception {
        JobEntity job = createRunningJob((short) 5, (short) 5);
        Mockito.when(cutHandler.handle(Mockito.any(JobContext.class)))
                .thenThrow(new RetryableJobException("R2_TIMEOUT", "Vẫn lỗi ở lần 5"));

        worker.executeJob(job);

        Mockito.verify(jobRepository).failJobWithFencing(
                Mockito.eq(job.getId()),
                Mockito.eq("worker-test"),
                Mockito.eq((short) 5),
                Mockito.eq("R2_TIMEOUT"),
                Mockito.contains("Vẫn lỗi ở lần 5"),
                Mockito.any(Instant.class)
        );
        Mockito.verify(jobRepository, Mockito.never()).requeueForRetryWithFencing(
                Mockito.any(), Mockito.anyString(), Mockito.anyShort(),
                Mockito.any(), Mockito.anyString(), Mockito.anyString(), Mockito.any()
        );
    }

    @Test
    @DisplayName("Lỗi vĩnh viễn chuyển FAILED ngay không thử lại")
    void executeJob_nonRetryableException_marksFailedImmediately() throws Exception {
        JobEntity job = createRunningJob((short) 1, (short) 5);
        Mockito.when(cutHandler.handle(Mockito.any(JobContext.class)))
                .thenThrow(new IllegalArgumentException("Không tìm thấy tệp nguồn"));

        worker.executeJob(job);

        Mockito.verify(jobRepository).failJobWithFencing(
                Mockito.eq(job.getId()),
                Mockito.eq("worker-test"),
                Mockito.eq((short) 1),
                Mockito.eq("JOB_FAILED"),
                Mockito.contains("Không tìm thấy tệp nguồn"),
                Mockito.any(Instant.class)
        );
    }

    @Test
    @DisplayName("Heartbeat cập nhật cho tất cả job đang chạy trên worker hiện tại")
    void sendHeartbeats_updatesActiveJobs() {
        JobEntity job = createRunningJob((short) 1, (short) 5);
        JobContext ctx = new JobContext(job, "worker-test", jobRepository);
        worker.registerActiveContext(job.getId(), ctx);

        worker.sendHeartbeats();

        Mockito.verify(jobRepository).updateHeartbeat(
                Mockito.eq(job.getId()),
                Mockito.eq("worker-test"),
                Mockito.eq((short) 1),
                Mockito.any(Instant.class)
        );
        worker.unregisterActiveContext(job.getId());
    }
}

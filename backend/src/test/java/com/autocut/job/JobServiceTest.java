package com.autocut.job;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.time.Duration;
import java.util.Optional;
import java.util.UUID;

class JobServiceTest {

    private JobRepository jobRepository;
    private JobService jobService;

    @BeforeEach
    void setUp() {
        jobRepository = Mockito.mock(JobRepository.class);
        jobService = new JobService(jobRepository);
    }

    @Test
    @DisplayName("enqueue lưu job QUEUED với maxAttempts = 5")
    void enqueue_persistsQueuedJob_withMaxAttempts5() {
        Mockito.when(jobRepository.save(Mockito.any(JobEntity.class)))
                .thenAnswer(inv -> {
                    JobEntity e = inv.getArgument(0);
                    e.setId(UUID.randomUUID());
                    return e;
                });

        JobEntity created = jobService.enqueue(JobType.CUT, 1L, 10L, "{\"video\":\"test.mp4\"}");

        Assertions.assertNotNull(created.getId());
        Assertions.assertEquals(JobStatus.QUEUED, created.getStatus());
        Assertions.assertEquals((short) 5, created.getMaxAttempts());
        Assertions.assertEquals((short) 0, created.getAttempts());
    }

    @Test
    @DisplayName("cancel job đang QUEUED chuyển thẳng sang CANCELLED")
    void cancel_queuedJob_becomesCancelledImmediately() {
        UUID id = UUID.randomUUID();
        JobEntity job = new JobEntity(JobType.CUT, 1L, 10L, "{}");
        job.setId(id);
        job.setStatus(JobStatus.QUEUED);

        Mockito.when(jobRepository.findById(id)).thenReturn(Optional.of(job));
        Mockito.when(jobRepository.save(Mockito.any(JobEntity.class))).thenAnswer(inv -> inv.getArgument(0));

        JobEntity cancelled = jobService.cancel(id);

        Assertions.assertEquals(JobStatus.CANCELLED, cancelled.getStatus());
        Assertions.assertNotNull(cancelled.getFinishedAt());
    }

    @Test
    @DisplayName("cancel job đang RUNNING chỉ đặt cờ cancelRequested = true")
    void cancel_runningJob_setsCancelRequested() {
        UUID id = UUID.randomUUID();
        JobEntity job = new JobEntity(JobType.CUT, 1L, 10L, "{}");
        job.setId(id);
        job.setStatus(JobStatus.RUNNING);

        Mockito.when(jobRepository.findById(id)).thenReturn(Optional.of(job));
        Mockito.when(jobRepository.save(Mockito.any(JobEntity.class))).thenAnswer(inv -> inv.getArgument(0));

        JobEntity updated = jobService.cancel(id);

        Assertions.assertEquals(JobStatus.RUNNING, updated.getStatus());
        Assertions.assertTrue(Boolean.TRUE.equals(updated.getCancelRequested()));
    }

    @Test
    @DisplayName("cancel job đã COMPLETED ném IllegalStateException")
    void cancel_finishedJob_throwsConflict() {
        UUID id = UUID.randomUUID();
        JobEntity job = new JobEntity(JobType.CUT, 1L, 10L, "{}");
        job.setId(id);
        job.setStatus(JobStatus.COMPLETED);

        Mockito.when(jobRepository.findById(id)).thenReturn(Optional.of(job));

        Assertions.assertThrows(IllegalStateException.class, () -> jobService.cancel(id));
    }

    @Test
    @DisplayName("Tính thời gian chờ thử lại tăng dần: 1 - 2 - 4 - 8 phút")
    void calculateBackoff_returns1_2_4_8Minutes() {
        Assertions.assertEquals(Duration.ofMinutes(1), JobService.calculateBackoffDuration(1));
        Assertions.assertEquals(Duration.ofMinutes(2), JobService.calculateBackoffDuration(2));
        Assertions.assertEquals(Duration.ofMinutes(4), JobService.calculateBackoffDuration(3));
        Assertions.assertEquals(Duration.ofMinutes(8), JobService.calculateBackoffDuration(4));
    }
}

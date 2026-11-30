package com.autocut.job;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;

class JobReaperTest {

    private JobRepository jobRepository;
    private JobReaper reaper;

    @BeforeEach
    void setUp() {
        jobRepository = Mockito.mock(JobRepository.class);
        reaper = new JobReaper(jobRepository);
    }

    @Test
    @DisplayName("Job im quá 60s và chưa hết maxAttempts được thu hồi về QUEUED (không tăng attempts)")
    void reclaimStaleJobs_requeuesWhenUnderMaxAttempts() {
        JobEntity stale = new JobEntity(JobType.CUT, 1L, 10L, "{}");
        stale.setId(UUID.randomUUID());
        stale.setStatus(JobStatus.RUNNING);
        stale.setLockedBy("dead-worker");
        stale.setAttempts((short) 2);
        stale.setMaxAttempts((short) 5);
        stale.setHeartbeatAt(Instant.now().minus(75, ChronoUnit.SECONDS));

        Mockito.when(jobRepository.findByStatusAndHeartbeatAtBefore(
                Mockito.eq(JobStatus.RUNNING), Mockito.any(Instant.class)
        )).thenReturn(List.of(stale));

        reaper.reclaimStaleJobs();

        Mockito.verify(jobRepository).reclaimStaleJob(
                Mockito.eq(stale.getId()),
                Mockito.eq("dead-worker"),
                Mockito.eq((short) 2),
                Mockito.any(Instant.class)
        );
        Mockito.verify(jobRepository, Mockito.never()).failStaleJobWorkerLost(
                Mockito.any(), Mockito.anyString(), Mockito.anyShort(), Mockito.any()
        );
    }

    @Test
    @DisplayName("Job im quá 60s ở lần thử cuối cùng (attempt == 5) chuyển sang FAILED (WORKER_LOST)")
    void reclaimStaleJobs_marksWorkerLostAtMaxAttempts() {
        JobEntity stale = new JobEntity(JobType.CUT, 1L, 10L, "{}");
        stale.setId(UUID.randomUUID());
        stale.setStatus(JobStatus.RUNNING);
        stale.setLockedBy("dead-worker");
        stale.setAttempts((short) 5);
        stale.setMaxAttempts((short) 5);
        stale.setHeartbeatAt(Instant.now().minus(75, ChronoUnit.SECONDS));

        Mockito.when(jobRepository.findByStatusAndHeartbeatAtBefore(
                Mockito.eq(JobStatus.RUNNING), Mockito.any(Instant.class)
        )).thenReturn(List.of(stale));

        reaper.reclaimStaleJobs();

        Mockito.verify(jobRepository).failStaleJobWorkerLost(
                Mockito.eq(stale.getId()),
                Mockito.eq("dead-worker"),
                Mockito.eq((short) 5),
                Mockito.any(Instant.class)
        );
        Mockito.verify(jobRepository, Mockito.never()).reclaimStaleJob(
                Mockito.any(), Mockito.anyString(), Mockito.anyShort(), Mockito.any()
        );
    }
}

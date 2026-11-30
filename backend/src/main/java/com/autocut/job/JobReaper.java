package com.autocut.job;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;

/**
 * Thu hồi các job đang RUNNING nhưng máy chạy im quá 60 giây (mồ côi)
 * để giao lại cho máy khác hoặc đánh dấu WORKER_LOST nếu đã hết số lần thử.
 */
@Component
public class JobReaper {

    private static final Logger log = LoggerFactory.getLogger(JobReaper.class);
    public static final long STALE_HEARTBEAT_SECONDS = 60L;

    private final JobRepository jobRepository;

    public JobReaper(JobRepository jobRepository) {
        this.jobRepository = jobRepository;
    }

    @Scheduled(fixedDelay = 15000)
    public void reclaimStaleJobs() {
        Instant now = Instant.now();
        Instant staleThreshold = now.minus(STALE_HEARTBEAT_SECONDS, ChronoUnit.SECONDS);

        List<JobEntity> staleJobs = jobRepository.findByStatusAndHeartbeatAtBefore(JobStatus.RUNNING, staleThreshold);
        for (JobEntity job : staleJobs) {
            String lockedBy = job.getLockedBy();
            short attempt = job.getAttempts() != null ? job.getAttempts() : 0;
            short maxAttempts = job.getMaxAttempts() != null ? job.getMaxAttempts() : JobService.DEFAULT_MAX_ATTEMPTS;

            if (attempt >= maxAttempts) {
                int failed = jobRepository.failStaleJobWorkerLost(job.getId(), lockedBy, attempt, now);
                if (failed > 0) {
                    log.error("[F09] Job {} mất heartbeat >60s ở lần thử cuối ({}/{}) -> FAILED (WORKER_LOST)",
                            job.getId(), attempt, maxAttempts);
                }
            } else {
                int reclaimed = jobRepository.reclaimStaleJob(job.getId(), lockedBy, attempt, now);
                if (reclaimed > 0) {
                    log.warn("[F09] Job {} mất heartbeat >60s từ worker '{}' (attempt={}) -> thu hồi về QUEUED",
                            job.getId(), lockedBy, attempt);
                }
            }
        }
    }
}

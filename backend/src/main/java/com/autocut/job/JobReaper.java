package com.autocut.job;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

/**
 * Dọn job mồ côi: job ở trạng thái RUNNING nhưng heartbeat đã cũ hơn ngưỡng
 * nghĩa là worker đã chết (sập máy, kill -9, mất mạng). Đưa về hàng đợi để
 * chạy lại.
 *
 * <p>Không tăng {@code attempts} ở đây — lần lấy kế tiếp mới tăng. Nếu đã chạm
 * trần thì đánh FAILED với {@code WORKER_LOST} để không lặp vô hạn.
 */
@Component
public class JobReaper {

    private static final Logger log = LoggerFactory.getLogger(JobReaper.class);

    private final JobRepository repository;
    private final JobService jobService;
    private final Duration staleAfter;

    public JobReaper(JobRepository repository,
                     JobService jobService,
                     @Value("${autocut.jobs.heartbeat-stale-seconds:120}") long staleSeconds) {
        this.repository = repository;
        this.jobService = jobService;
        this.staleAfter = Duration.ofSeconds(Math.max(10, staleSeconds));
    }

    @Scheduled(fixedDelay = 60000)
    public void reap() {
        Instant threshold = Instant.now().minus(staleAfter);
        List<JobEntity> stale = repository.findStaleRunning(threshold);
        if (stale.isEmpty()) {
            return;
        }
        log.warn("Phát hiện {} job mồ côi (heartbeat cũ hơn {}s)", stale.size(), staleAfter.toSeconds());
        for (JobEntity job : stale) {
            try {
                jobService.requeueOrphaned(job.getId());
            } catch (Exception ex) {
                log.error("Không thu hồi được job {}: {}", job.getId(), ex.getMessage());
            }
        }
    }
}

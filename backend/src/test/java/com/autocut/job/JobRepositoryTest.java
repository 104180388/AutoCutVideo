package com.autocut.job;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Optional;

/**
 * Kiểm chứng schema bảng {@code jobs}, ánh xạ JPA {@link JobEntity}
 * và các truy vấn fencing/heartbeat/reclaim trong {@link JobRepository}.
 */
@SpringBootTest
class JobRepositoryTest {

    @Autowired
    private JobRepository jobRepository;

    @Test
    @DisplayName("Lưu và đọc JobEntity khớp với migration Flyway (ddl-auto=validate)")
    void saveAndFindJobEntity() {
        JobEntity job = new JobEntity(JobType.CUT, null, null, "{\"video\":\"demo.mp4\"}");
        JobEntity saved = jobRepository.save(job);

        Assertions.assertNotNull(saved.getId());
        Assertions.assertEquals(JobStatus.QUEUED, saved.getStatus());
        Assertions.assertEquals((short) 5, saved.getMaxAttempts());
        Assertions.assertEquals((short) 0, saved.getAttempts());

        Optional<JobEntity> found = jobRepository.findById(saved.getId());
        Assertions.assertTrue(found.isPresent());
        Assertions.assertEquals(JobType.CUT, found.get().getType());

        jobRepository.deleteById(saved.getId());
    }

    @Test
    @DisplayName("Heartbeat và Complete tuân thủ điều kiện fencing (lockedBy + attempts)")
    void fencingPreventsStaleWorkerOverwrite() {
        JobEntity job = new JobEntity(JobType.CUT, null, null, "{\"video\":\"demo.mp4\"}");
        job.setStatus(JobStatus.RUNNING);
        job.setLockedBy("worker-2");
        job.setAttempts((short) 2);
        job.setHeartbeatAt(Instant.now());
        JobEntity saved = jobRepository.save(job);

        // Worker cũ (worker-1, attempt=1) cập nhật heartbeat hoặc kết quả -> phải cập nhật 0 dòng
        int staleHb = jobRepository.updateHeartbeat(saved.getId(), "worker-1", (short) 1, Instant.now());
        Assertions.assertEquals(0, staleHb);

        int staleComplete = jobRepository.completeJobWithFencing(
                saved.getId(), "worker-1", (short) 1, "{\"ok\":false}", "stale", Instant.now()
        );
        Assertions.assertEquals(0, staleComplete);

        // Worker hợp lệ (worker-2, attempt=2) cập nhật -> phải cập nhật 1 dòng
        int validHb = jobRepository.updateHeartbeat(saved.getId(), "worker-2", (short) 2, Instant.now());
        Assertions.assertEquals(1, validHb);

        int validComplete = jobRepository.completeJobWithFencing(
                saved.getId(), "worker-2", (short) 2, "{\"ok\":true}", "done", Instant.now()
        );
        Assertions.assertEquals(1, validComplete);

        JobEntity reloaded = jobRepository.findById(saved.getId()).orElseThrow();
        Assertions.assertEquals(JobStatus.COMPLETED, reloaded.getStatus());
        Assertions.assertEquals((short) 100, reloaded.getProgress());
        Assertions.assertNull(reloaded.getLockedBy());

        jobRepository.deleteById(saved.getId());
    }

    @Test
    @DisplayName("Tìm và thu hồi job mồ côi khi heartbeat cũ hơn 60 giây")
    void findAndReclaimStaleRunningJobs() {
        Instant now = Instant.now();
        JobEntity staleJob = new JobEntity(JobType.CUT, null, null, "{}");
        staleJob.setStatus(JobStatus.RUNNING);
        staleJob.setLockedBy("dead-worker");
        staleJob.setAttempts((short) 1);
        staleJob.setHeartbeatAt(now.minus(90, ChronoUnit.SECONDS));
        JobEntity saved = jobRepository.save(staleJob);

        List<JobEntity> staleList = jobRepository.findByStatusAndHeartbeatAtBefore(
                JobStatus.RUNNING, now.minus(60, ChronoUnit.SECONDS)
        );
        Assertions.assertTrue(staleList.stream().anyMatch(j -> j.getId().equals(saved.getId())));

        int reclaimed = jobRepository.reclaimStaleJob(saved.getId(), "dead-worker", (short) 1, now);
        Assertions.assertEquals(1, reclaimed);

        JobEntity reloaded = jobRepository.findById(saved.getId()).orElseThrow();
        Assertions.assertEquals(JobStatus.QUEUED, reloaded.getStatus());
        Assertions.assertNull(reloaded.getLockedBy());
        Assertions.assertEquals((short) 1, reloaded.getAttempts(), "Reclaim không được tăng attempts");

        jobRepository.deleteById(saved.getId());
    }
}

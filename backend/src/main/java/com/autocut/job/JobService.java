package com.autocut.job;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.Instant;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.UUID;

/**
 * Service quản lý vòng đời job trong hàng đợi F09 (enqueue, tra cứu, huỷ, thử lại).
 */
@Service
public class JobService {

    public static final short DEFAULT_MAX_ATTEMPTS = 5;

    private final JobRepository jobRepository;

    public JobService(JobRepository jobRepository) {
        this.jobRepository = jobRepository;
    }

    /**
     * Thời gian chờ lũy tiến giữa các lần thử lại: 1 – 2 – 4 – 8 phút.
     */
    public static Duration calculateBackoffDuration(int attempt) {
        int shift = Math.max(0, Math.min(attempt - 1, 10));
        long minutes = 1L << shift;
        return Duration.ofMinutes(minutes);
    }

    @Transactional
    public JobEntity enqueue(JobType type, Long ownerId, Long videoId, String payloadJson) {
        JobEntity job = new JobEntity(type, ownerId, videoId, payloadJson != null ? payloadJson : "{}");
        job.setStatus(JobStatus.QUEUED);
        job.setAttempts((short) 0);
        job.setMaxAttempts(DEFAULT_MAX_ATTEMPTS);
        Instant now = Instant.now();
        job.setRunAfter(now);
        job.setCreatedAt(now);
        job.setUpdatedAt(now);
        return jobRepository.save(job);
    }

    public Optional<JobEntity> findById(UUID id) {
        return jobRepository.findById(id);
    }

    public Page<JobEntity> listByOwner(Long ownerId, Pageable pageable) {
        return jobRepository.findByOwnerIdOrderByCreatedAtDesc(ownerId, pageable);
    }

    @Transactional
    public JobEntity cancel(UUID id) {
        JobEntity job = jobRepository.findById(id)
                .orElseThrow(() -> new NoSuchElementException("Không tìm thấy job: " + id));

        if (job.getStatus() == JobStatus.COMPLETED
                || job.getStatus() == JobStatus.FAILED
                || job.getStatus() == JobStatus.CANCELLED) {
            throw new IllegalStateException("Không thể huỷ job đã kết thúc (" + job.getStatus() + ")");
        }

        Instant now = Instant.now();
        if (job.getStatus() == JobStatus.QUEUED) {
            job.setStatus(JobStatus.CANCELLED);
            job.setMessage("Đã huỷ theo yêu cầu người dùng");
            job.setFinishedAt(now);
        } else {
            job.setCancelRequested(true);
            job.setMessage("Đang huỷ tiến trình...");
        }
        job.setUpdatedAt(now);
        return jobRepository.save(job);
    }

    @Transactional
    public JobEntity retry(UUID id) {
        JobEntity job = jobRepository.findById(id)
                .orElseThrow(() -> new NoSuchElementException("Không tìm thấy job: " + id));

        if (job.getStatus() != JobStatus.FAILED) {
            throw new IllegalStateException("Chỉ có thể thử lại job đang ở trạng thái FAILED");
        }

        Instant now = Instant.now();
        job.setStatus(JobStatus.QUEUED);
        job.setAttempts((short) 0);
        job.setCancelRequested(false);
        job.setErrorCode(null);
        job.setErrorMessage(null);
        job.setRunAfter(now);
        job.setLockedBy(null);
        job.setLockedAt(null);
        job.setHeartbeatAt(null);
        job.setFinishedAt(null);
        job.setUpdatedAt(now);
        return jobRepository.save(job);
    }
}

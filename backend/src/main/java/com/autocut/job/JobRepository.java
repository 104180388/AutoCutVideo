package com.autocut.job;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Repository quản lý hàng đợi công việc {@code jobs} (F09).
 */
@Repository
public interface JobRepository extends JpaRepository<JobEntity, UUID> {

    Page<JobEntity> findByOwnerIdOrderByCreatedAtDesc(Long ownerId, Pageable pageable);

    List<JobEntity> findByStatusAndHeartbeatAtBefore(JobStatus status, Instant staleBefore);

    /**
     * Lấy 1 job đang QUEUED tiếp theo (dùng FOR UPDATE SKIP LOCKED trên PostgreSQL)
     * và chuyển sang RUNNING kèm tăng attempts thêm 1 (chỗ duy nhất tăng attempts).
     */
    @Modifying
    @Transactional
    @Query(value = """
            UPDATE jobs
            SET status = 'RUNNING',
                locked_by = :workerId,
                locked_at = :now,
                heartbeat_at = :now,
                started_at = COALESCE(started_at, :now),
                attempts = attempts + 1,
                updated_at = :now
            WHERE id = (
                SELECT j.id FROM jobs j
                WHERE j.status = 'QUEUED'
                  AND j.run_after <= :now
                  AND j.type = :type
                  AND (j.owner_id IS NULL OR (
                      SELECT COUNT(*) FROM jobs r
                      WHERE r.owner_id = j.owner_id AND r.status = 'RUNNING'
                  ) < :perUserRunning)
                ORDER BY j.priority DESC, j.created_at ASC
                FOR UPDATE SKIP LOCKED
                LIMIT 1
            )
            """, nativeQuery = true)
    int pickNextQueuedJobNative(@Param("type") String type,
                                @Param("workerId") String workerId,
                                @Param("perUserRunning") int perUserRunning,
                                @Param("now") Instant now);

    Optional<JobEntity> findFirstByStatusAndLockedByOrderByLockedAtDesc(JobStatus status, String lockedBy);

    @Modifying
    @Transactional
    @Query("""
            UPDATE JobEntity j
            SET j.heartbeatAt = :now, j.updatedAt = :now
            WHERE j.id = :id
              AND j.status = com.autocut.job.JobStatus.RUNNING
              AND j.lockedBy = :workerId
              AND j.attempts = :attempt
            """)
    int updateHeartbeat(@Param("id") UUID id,
                        @Param("workerId") String workerId,
                        @Param("attempt") short attempt,
                        @Param("now") Instant now);

    @Modifying
    @Transactional
    @Query("""
            UPDATE JobEntity j
            SET j.progress = :progress, j.message = :message, j.updatedAt = :now
            WHERE j.id = :id
              AND j.status = com.autocut.job.JobStatus.RUNNING
              AND j.lockedBy = :workerId
              AND j.attempts = :attempt
            """)
    int updateProgressWithFencing(@Param("id") UUID id,
                                  @Param("workerId") String workerId,
                                  @Param("attempt") short attempt,
                                  @Param("progress") short progress,
                                  @Param("message") String message,
                                  @Param("now") Instant now);

    @Modifying
    @Transactional
    @Query("""
            UPDATE JobEntity j
            SET j.status = com.autocut.job.JobStatus.COMPLETED,
                j.result = :result,
                j.progress = 100,
                j.message = :message,
                j.finishedAt = :now,
                j.lockedBy = null,
                j.updatedAt = :now
            WHERE j.id = :id
              AND j.status = com.autocut.job.JobStatus.RUNNING
              AND j.lockedBy = :workerId
              AND j.attempts = :attempt
            """)
    int completeJobWithFencing(@Param("id") UUID id,
                               @Param("workerId") String workerId,
                               @Param("attempt") short attempt,
                               @Param("result") String result,
                               @Param("message") String message,
                               @Param("now") Instant now);

    @Modifying
    @Transactional
    @Query("""
            UPDATE JobEntity j
            SET j.status = com.autocut.job.JobStatus.FAILED,
                j.errorCode = :errorCode,
                j.errorMessage = :errorMessage,
                j.finishedAt = :now,
                j.lockedBy = null,
                j.updatedAt = :now
            WHERE j.id = :id
              AND j.status = com.autocut.job.JobStatus.RUNNING
              AND j.lockedBy = :workerId
              AND j.attempts = :attempt
            """)
    int failJobWithFencing(@Param("id") UUID id,
                           @Param("workerId") String workerId,
                           @Param("attempt") short attempt,
                           @Param("errorCode") String errorCode,
                           @Param("errorMessage") String errorMessage,
                           @Param("now") Instant now);

    @Modifying
    @Transactional
    @Query("""
            UPDATE JobEntity j
            SET j.status = com.autocut.job.JobStatus.QUEUED,
                j.runAfter = :runAfter,
                j.errorCode = :errorCode,
                j.errorMessage = :errorMessage,
                j.lockedBy = null,
                j.lockedAt = null,
                j.heartbeatAt = null,
                j.updatedAt = :now
            WHERE j.id = :id
              AND j.status = com.autocut.job.JobStatus.RUNNING
              AND j.lockedBy = :workerId
              AND j.attempts = :attempt
            """)
    int requeueForRetryWithFencing(@Param("id") UUID id,
                                   @Param("workerId") String workerId,
                                   @Param("attempt") short attempt,
                                   @Param("runAfter") Instant runAfter,
                                   @Param("errorCode") String errorCode,
                                   @Param("errorMessage") String errorMessage,
                                   @Param("now") Instant now);

    @Modifying
    @Transactional
    @Query("""
            UPDATE JobEntity j
            SET j.status = com.autocut.job.JobStatus.QUEUED,
                j.lockedBy = null,
                j.lockedAt = null,
                j.heartbeatAt = null,
                j.updatedAt = :now
            WHERE j.id = :id
              AND j.status = com.autocut.job.JobStatus.RUNNING
              AND j.lockedBy = :expectedLockedBy
              AND j.attempts = :expectedAttempt
            """)
    int reclaimStaleJob(@Param("id") UUID id,
                        @Param("expectedLockedBy") String expectedLockedBy,
                        @Param("expectedAttempt") short expectedAttempt,
                        @Param("now") Instant now);

    @Modifying
    @Transactional
    @Query("""
            UPDATE JobEntity j
            SET j.status = com.autocut.job.JobStatus.FAILED,
                j.errorCode = 'WORKER_LOST',
                j.errorMessage = 'Worker bị mất kết nối quá thời gian quy định ở lần thử cuối',
                j.lockedBy = null,
                j.finishedAt = :now,
                j.updatedAt = :now
            WHERE j.id = :id
              AND j.status = com.autocut.job.JobStatus.RUNNING
              AND j.lockedBy = :expectedLockedBy
              AND j.attempts = :expectedAttempt
            """)
    int failStaleJobWorkerLost(@Param("id") UUID id,
                               @Param("expectedLockedBy") String expectedLockedBy,
                               @Param("expectedAttempt") short expectedAttempt,
                               @Param("now") Instant now);
}

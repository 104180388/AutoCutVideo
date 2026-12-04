package com.autocut.job;

import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Truy vấn đọc/ghi cơ bản. Các thao tác cần khoá dòng (giành job, heartbeat,
 * ghi kết quả có fencing) nằm ở {@link JobQueue}.
 */
public interface JobRepository extends JpaRepository<JobEntity, UUID> {

    @Query("""
            SELECT j FROM JobEntity j
            WHERE (:ownerId IS NULL OR j.ownerId = :ownerId)
              AND (:type IS NULL OR j.type = :type)
              AND (:status IS NULL OR j.status = :status)
            ORDER BY j.createdAt DESC
            """)
    List<JobEntity> search(@Param("ownerId") Long ownerId,
                           @Param("type") JobType type,
                           @Param("status") JobStatus status,
                           Pageable pageable);

    /** Job RUNNING có heartbeat cũ hơn ngưỡng — reaper sẽ thu hồi. */
    @Query("""
            SELECT j FROM JobEntity j
            WHERE j.status = com.autocut.job.JobStatus.RUNNING
              AND (j.heartbeatAt IS NULL OR j.heartbeatAt < :threshold)
            """)
    List<JobEntity> findStaleRunning(@Param("threshold") Instant threshold);

    Optional<JobEntity> findFirstByIdAndOwnerId(UUID id, Long ownerId);
}

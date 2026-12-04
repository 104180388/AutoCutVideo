package com.autocut.upload;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.Collection;
import java.util.Optional;
import java.util.UUID;

@Repository
public interface UploadRepository extends JpaRepository<UploadEntity, UUID> {

    Optional<UploadEntity> findFirstByOwnerIdAndFingerprintAndStatusIn(
            Long ownerId, String fingerprint, Collection<UploadStatus> statuses);

    Optional<UploadEntity> findFirstByOwnerIdIsNullAndFingerprintAndStatusIn(
            String fingerprint, Collection<UploadStatus> statuses);

    @Modifying
    @Transactional
    @Query("""
            UPDATE UploadEntity u
            SET u.status = com.autocut.upload.UploadStatus.COMPLETING, u.updatedAt = :now
            WHERE u.id = :id AND u.status = com.autocut.upload.UploadStatus.IN_PROGRESS
            """)
    int markCompleting(@Param("id") UUID id, @Param("now") Instant now);

    @Modifying
    @Transactional
    @Query("""
            UPDATE UploadEntity u
            SET u.status = com.autocut.upload.UploadStatus.IN_PROGRESS, u.updatedAt = :now
            WHERE u.id = :id AND u.status = com.autocut.upload.UploadStatus.COMPLETING
            """)
    int revertToInProgress(@Param("id") UUID id, @Param("now") Instant now);
}

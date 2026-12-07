package com.autocut.upload;

import jakarta.persistence.*;
import java.time.Instant;
import java.util.UUID;

/**
 * Thực thể JPA ánh xạ bảng {@code uploads} (F11).
 */
@Entity
@Table(name = "uploads")
public class UploadEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private UUID id;

    @Column(name = "owner_id")
    private Long ownerId;

    @Column(name = "file_name", nullable = false, length = 255)
    private String fileName;

    @Column(name = "file_size", nullable = false)
    private Long fileSize;

    @Column(name = "content_type", nullable = false, length = 100)
    private String contentType;

    @Column(name = "fingerprint", nullable = false, length = 64)
    private String fingerprint;

    @Column(name = "r2_key", nullable = false, length = 500)
    private String r2Key;

    @Column(name = "r2_upload_id", nullable = false, length = 255)
    private String r2UploadId;

    @Column(name = "part_size", nullable = false)
    private Integer partSize;

    @Column(name = "total_parts", nullable = false)
    private Integer totalParts;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 20)
    private UploadStatus status = UploadStatus.IN_PROGRESS;

    @Column(name = "video_id")
    private Long videoId;

    @Column(name = "job_id")
    private UUID jobId;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt = Instant.now();

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt = Instant.now();

    public UploadEntity() {}

    public UUID getId() { return id; }
    public void setId(UUID id) { this.id = id; }

    public Long getOwnerId() { return ownerId; }
    public void setOwnerId(Long ownerId) { this.ownerId = ownerId; }

    public String getFileName() { return fileName; }
    public void setFileName(String fileName) { this.fileName = fileName; }

    public Long getFileSize() { return fileSize; }
    public void setFileSize(Long fileSize) { this.fileSize = fileSize; }

    public String getContentType() { return contentType; }
    public void setContentType(String contentType) { this.contentType = contentType; }

    public String getFingerprint() { return fingerprint; }
    public void setFingerprint(String fingerprint) { this.fingerprint = fingerprint; }

    public String getR2Key() { return r2Key; }
    public void setR2Key(String r2Key) { this.r2Key = r2Key; }

    public String getR2UploadId() { return r2UploadId; }
    public void setR2UploadId(String r2UploadId) { this.r2UploadId = r2UploadId; }

    public Integer getPartSize() { return partSize; }
    public void setPartSize(Integer partSize) { this.partSize = partSize; }

    public Integer getTotalParts() { return totalParts; }
    public void setTotalParts(Integer totalParts) { this.totalParts = totalParts; }

    public UploadStatus getStatus() { return status; }
    public void setStatus(UploadStatus status) { this.status = status; }

    public Long getVideoId() { return videoId; }
    public void setVideoId(Long videoId) { this.videoId = videoId; }

    public UUID getJobId() { return jobId; }
    public void setJobId(UUID jobId) { this.jobId = jobId; }

    public Instant getCreatedAt() { return createdAt; }
    public void setCreatedAt(Instant createdAt) { this.createdAt = createdAt; }

    public Instant getUpdatedAt() { return updatedAt; }
    public void setUpdatedAt(Instant updatedAt) { this.updatedAt = updatedAt; }
}

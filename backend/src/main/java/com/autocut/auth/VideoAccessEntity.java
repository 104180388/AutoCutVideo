package com.autocut.auth;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.IdClass;
import jakarta.persistence.Table;

import java.io.Serializable;
import java.time.Instant;
import java.util.Objects;

/**
 * Một dòng trong {@code video_access} — quyền của một người trên một video (F02).
 *
 * <p>Khoá chính là cặp (video_id, user_id), nên phải có {@link IdClass}. Đổi quyền
 * là UPDATE dòng đã có, không phải INSERT dòng mới — nếu INSERT thì sẽ vi phạm
 * khoá chính và câu lệnh nổ, làm hỏng cả transaction.
 */
@Entity
@Table(name = "video_access")
@IdClass(VideoAccessEntity.Key.class)
public class VideoAccessEntity {

    @Id
    @Column(name = "video_id", nullable = false)
    private Long videoId;

    @Id
    @Column(name = "user_id", nullable = false)
    private Long userId;

    @Enumerated(EnumType.STRING)
    @Column(name = "permission", length = 10, nullable = false)
    private VideoAccessRole permission;

    @Column(name = "granted_by")
    private Long grantedBy;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt = Instant.now();

    protected VideoAccessEntity() {
        // JPA
    }

    public VideoAccessEntity(Long videoId, Long userId, VideoAccessRole permission, Long grantedBy) {
        this.videoId = videoId;
        this.userId = userId;
        this.permission = permission;
        this.grantedBy = grantedBy;
        this.createdAt = Instant.now();
    }

    public Long getVideoId() { return videoId; }
    public Long getUserId() { return userId; }
    public VideoAccessRole getPermission() { return permission; }
    public void setPermission(VideoAccessRole permission) { this.permission = permission; }
    public Long getGrantedBy() { return grantedBy; }
    public void setGrantedBy(Long grantedBy) { this.grantedBy = grantedBy; }
    public Instant getCreatedAt() { return createdAt; }

    /** Khoá tổ hợp cho {@link IdClass}. Tên field phải khớp tên field của entity. */
    public static class Key implements Serializable {
        private Long videoId;
        private Long userId;

        public Key() {
        }

        public Key(Long videoId, Long userId) {
            this.videoId = videoId;
            this.userId = userId;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof Key other)) return false;
            return Objects.equals(videoId, other.videoId) && Objects.equals(userId, other.userId);
        }

        @Override
        public int hashCode() {
            return Objects.hash(videoId, userId);
        }
    }
}

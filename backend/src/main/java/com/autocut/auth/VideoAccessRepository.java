package com.autocut.auth;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;

/** Truy vấn {@code video_access} (F02). */
public interface VideoAccessRepository extends JpaRepository<VideoAccessEntity, VideoAccessEntity.Key> {

    Optional<VideoAccessEntity> findByVideoIdAndUserId(Long videoId, Long userId);

    List<VideoAccessEntity> findByVideoId(Long videoId);

    List<VideoAccessEntity> findByUserId(Long userId);

    /**
     * Id các video mà người này có quyền — dùng cho {@code GET /list} (FR-4).
     *
     * <p>Trả về id thay vì entity để không kéo cả bảng vào bộ nhớ: một giảng viên
     * có thể có hàng nghìn video, còn danh sách id chỉ là vài chục KB.
     */
    @Query("SELECT va.videoId FROM VideoAccessEntity va WHERE va.userId = :userId")
    List<Long> findVideoIdsByUserId(@Param("userId") Long userId);

    void deleteByVideoIdAndUserId(Long videoId, Long userId);
}

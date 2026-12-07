package com.autocut.repository;

import com.autocut.entity.VideoEntity;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

@Repository
public interface VideoRepository extends JpaRepository<VideoEntity, Long> {
    Optional<VideoEntity> findBySha256Hash(String sha256Hash);

    /**
     * Mọi video mang cùng một hash. F02 FR-9 cho phép hai người upload cùng tệp
     * thì mỗi người có bản video riêng, nên hash không còn duy nhất toàn cục —
     * tra theo hash phải trả về tập, rồi lọc theo quyền của người gọi.
     */
    List<VideoEntity> findAllBySha256Hash(String sha256Hash);

    /**
     * Video mồ côi — chưa có chủ. F02 FR-8 dùng để gán cho Admin ở bước khởi động.
     *
     * <p>Vì sao không làm trong migration: Flyway chạy TRƯỚC
     * {@code BootstrapAdminRunner}, lúc đó có thể chưa có Admin nào để gán. Nếu
     * migration gán cho một id không tồn tại thì khoá ngoại chặn, cả app không lên.
     */
    @Query("SELECT v FROM VideoEntity v WHERE v.ownerId IS NULL")
    List<VideoEntity> findOrphans();
}

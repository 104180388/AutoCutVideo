package com.autocut.config;

import com.autocut.auth.AccessService;
import com.autocut.entity.UserEntity;
import com.autocut.entity.VideoEntity;
import com.autocut.repository.UserRepository;
import com.autocut.repository.VideoRepository;
import com.autocut.service.ConfigService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Locale;
import java.util.Optional;

/**
 * Việc khởi động liên quan tới tài khoản Admin:
 *
 * <ol>
 *   <li>Tạo ADMIN đầu tiên từ biến môi trường nếu hệ thống chưa có ADMIN.
 *       Tuyệt đối không tạo mật khẩu mặc định trong mã nguồn.</li>
 *   <li>F02 FR-8 — gán video mồ côi ({@code owner_id IS NULL}) cho Admin có id nhỏ
 *       nhất và tạo dòng {@code video_access(OWNER)}.</li>
 * </ol>
 *
 * <p>Vì sao việc 2 nằm ở đây chứ không ở migration: Flyway chạy TRƯỚC runner. Lúc
 * migration chạy có thể chưa có Admin nào, gán cho id không tồn tại thì khoá ngoại
 * chặn và cả app không lên. Runner chạy lại mỗi lần khởi động nhưng chỉ đụng video
 * {@code owner_id IS NULL} nên chạy nhiều lần không gây hại.
 *
 * <p>Vì sao phải có việc 2 trước khi gắn kiểm quyền vào controller: trên DB thật
 * (Neon) toàn bộ video đang {@code owner_id NULL} và {@code video_access} rỗng.
 * Gắn {@code require(VIEW)} mà chưa gán chủ thì mọi người nhận 404 cho mọi video —
 * mất quyền truy cập toàn bộ dữ liệu cũ thay vì bảo vệ nó.
 */
@Component
@Profile("!test")
public class BootstrapAdminRunner implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(BootstrapAdminRunner.class);

    private final UserRepository userRepository;
    private final VideoRepository videoRepository;
    private final AccessService accessService;
    private final ConfigService configService;
    private final PasswordEncoder passwordEncoder;

    public BootstrapAdminRunner(
            UserRepository userRepository,
            VideoRepository videoRepository,
            AccessService accessService,
            ConfigService configService,
            PasswordEncoder passwordEncoder) {
        this.userRepository = userRepository;
        this.videoRepository = videoRepository;
        this.accessService = accessService;
        this.configService = configService;
        this.passwordEncoder = passwordEncoder;
    }

    @Override
    @Transactional
    public void run(ApplicationArguments args) {
        ensureBootstrapAdmin();
        adoptOrphanVideos();
    }

    private void ensureBootstrapAdmin() {
        if (userRepository.existsByRoleIgnoreCase("ADMIN")) {
            return;
        }

        String email = configService.getEnv("AUTOCUT_BOOTSTRAP_ADMIN_EMAIL", "").trim().toLowerCase(Locale.ROOT);
        String password = configService.getEnv("AUTOCUT_BOOTSTRAP_ADMIN_PASSWORD", "");
        if (email.isEmpty() || password == null || password.isEmpty()) {
            log.warn("Chưa cấu hình AUTOCUT_BOOTSTRAP_ADMIN_EMAIL / AUTOCUT_BOOTSTRAP_ADMIN_PASSWORD; bỏ qua bootstrap admin.");
            return;
        }

        if (userRepository.findByEmailIgnoreCase(email).isPresent()) {
            return;
        }

        UserEntity admin = new UserEntity(
                email,
                passwordEncoder.encode(password),
                "Quản trị viên",
                "ADMIN"
        );
        admin.setMustChangePassword(true);
        admin.setIsActive(true);
        userRepository.save(admin);
        log.info("Đã tạo tài khoản admin khởi tạo cho email: {}", email);
    }

    /**
     * F02 FR-8 — nhận nuôi video mồ côi.
     *
     * <p>Chọn Admin có id nhỏ nhất chứ không phải Admin đang đăng nhập: đây là việc
     * của hệ thống lúc khởi động, không có ai đăng nhập. Id nhỏ nhất là Admin được
     * tạo sớm nhất, tức tài khoản gốc.
     *
     * <p>Không có Admin nào thì bỏ qua và ghi cảnh báo, KHÔNG ném lỗi: việc này
     * không đủ quan trọng để chặn app khởi động. Hệ quả là video mồ côi vẫn vô hình
     * với mọi người cho tới khi có Admin — đúng hơn là mở cho tất cả.
     */
    private void adoptOrphanVideos() {
        List<VideoEntity> orphans = videoRepository.findOrphans();
        if (orphans.isEmpty()) {
            return;
        }

        Optional<UserEntity> admin = userRepository.findFirstByRoleIgnoreCaseOrderByIdAsc("ADMIN");
        if (admin.isEmpty()) {
            log.warn("Có {} video chưa có chủ nhưng chưa có ADMIN nào để gán; bỏ qua.",
                    orphans.size());
            return;
        }

        Long adminId = admin.get().getId();
        for (VideoEntity video : orphans) {
            video.setOwnerId(adminId);
        }
        videoRepository.saveAll(orphans);

        // Tạo dòng OWNER để AccessService thấy quyền. Không dựa vào owner_id một
        // mình: AccessService đọc bảng video_access, tách hai thứ đó ra thì sau này
        // chuyển quyền sở hữu không phải sửa bản ghi video.
        for (VideoEntity video : orphans) {
            accessService.grantOwner(video.getId(), adminId);
        }

        log.info("F02 FR-8: đã gán {} video chưa có chủ cho admin id={} và tạo dòng OWNER.",
                orphans.size(), adminId);
    }
}

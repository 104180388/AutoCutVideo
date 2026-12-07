package com.autocut.config;

import com.autocut.auth.AccessService;
import com.autocut.auth.VideoAccessRepository;
import com.autocut.entity.UserEntity;
import com.autocut.entity.VideoEntity;
import com.autocut.repository.UserRepository;
import com.autocut.repository.VideoRepository;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.DefaultApplicationArguments;

/**
 * F02 FR-8 — nhận nuôi video mồ côi.
 *
 * <p>Đây là bước quyết định việc gắn kiểm quyền có làm mất dữ liệu cũ hay không.
 * Trên Neon, toàn bộ 18 video đang {@code owner_id NULL} và {@code video_access}
 * rỗng. Không có bước này thì sau khi bật kiểm quyền, mọi người nhận 404 cho mọi
 * video — dữ liệu còn đó nhưng không ai mở được.
 */
@SpringBootTest
class BootstrapAdminAdoptionTest {

    /**
     * Runner KHÔNG phải bean trong profile test ({@code @Profile("!test")}) — cố ý:
     * để nó chạy trong mọi @SpringBootTest sẽ gán chủ video và làm test khác không
     * xoá được users (khoá ngoại chặn). Test này tự dựng runner để kiểm hành vi.
     */
    private BootstrapAdminRunner runner;
    @Autowired private UserRepository userRepository;
    @Autowired private VideoRepository videoRepository;
    @Autowired private VideoAccessRepository videoAccessRepository;
    @Autowired private AccessService accessService;

    private UserEntity admin;
    private VideoEntity orphan;

    /**
     * Dọn SAU mỗi bài, không chỉ trước: H2 là `mem:autocut_test` dùng chung giữa các
     * @SpringBootTest, nên video còn sót lại ở đây sẽ làm test khác không xoá được
     * users (khoá ngoại videos.owner_id chặn) — đã gặp đúng lỗi này với
     * JobControllerTest.
     */
    @org.junit.jupiter.api.AfterEach
    void cleanUp() {
        videoAccessRepository.deleteAll();
        videoRepository.deleteAll();
        userRepository.deleteAll();
    }

    @BeforeEach
    void setUp() {
        videoAccessRepository.deleteAll();
        videoRepository.deleteAll();
        userRepository.deleteAll();

        admin = userRepository.saveAndFlush(
                new UserEntity("boot_admin@x.vn", "h", "Admin", "ADMIN"));

        orphan = new VideoEntity("mo_coi.mp4", "orphan_" + System.nanoTime(), "UPLOADED", 500L);
        orphan.setR2Key("k");
        orphan.setCloudUrl("http://x");
        // owner_id để NULL — đúng trạng thái 18 video trên Neon.
        orphan = videoRepository.saveAndFlush(orphan);

        runner = new BootstrapAdminRunner(
                userRepository,
                videoRepository,
                accessService,
                new com.autocut.service.ConfigService() {
                    @Override
                    public String getEnv(String key, String defaultValue) {
                        return defaultValue;
                    }
                },
                new org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder());
    }

    @Test
    @DisplayName("Video mồ côi được gán cho ADMIN và có dòng OWNER")
    void adoptsOrphan_andGrantsOwner() {
        Assertions.assertNull(orphan.getOwnerId(), "Điều kiện đầu: video phải chưa có chủ");

        runner.run(new DefaultApplicationArguments());

        VideoEntity after = videoRepository.findById(orphan.getId()).orElseThrow();
        Assertions.assertEquals(admin.getId(), after.getOwnerId(),
                "Video mồ côi phải được gán cho ADMIN");

        Assertions.assertTrue(
                videoAccessRepository.findByVideoIdAndUserId(orphan.getId(), admin.getId()).isPresent(),
                "Phải có dòng video_access(OWNER) — AccessService đọc bảng này, không đọc owner_id");
    }

    @Test
    @DisplayName("ADMIN mở được video vừa nhận nuôi — không còn 404")
    void adminCanViewAdoptedVideo() {
        runner.run(new DefaultApplicationArguments());

        com.autocut.auth.AuthPrincipal p = new com.autocut.auth.AuthPrincipal(
                admin.getId(), admin.getEmail(), "ADMIN", false, "jti");
        Assertions.assertTrue(accessService.canView(p, orphan.getId()),
                "Sau khi nhận nuôi, ADMIN phải xem được video");
    }

    @Test
    @DisplayName("Chạy hai lần không gán lại hay tạo dòng trùng")
    void runningTwice_isIdempotent() {
        runner.run(new DefaultApplicationArguments());
        runner.run(new DefaultApplicationArguments());

        VideoEntity after = videoRepository.findById(orphan.getId()).orElseThrow();
        Assertions.assertEquals(admin.getId(), after.getOwnerId());
        Assertions.assertEquals(1, videoAccessRepository.findByVideoId(orphan.getId()).size(),
                "Chạy lại không được tạo thêm dòng quyền");
    }

    @Test
    @DisplayName("Video đã có chủ thì KHÔNG bị cướp")
    void doesNotStealOwnedVideos() {
        UserEntity other = userRepository.saveAndFlush(
                new UserEntity("boot_other@x.vn", "h", "Khác", "INSTRUCTOR"));
        VideoEntity owned = new VideoEntity("co_chu.mp4", "owned_" + System.nanoTime(), "UPLOADED", 500L);
        owned.setOwnerId(other.getId());
        owned.setR2Key("k2");
        owned.setCloudUrl("http://y");
        owned = videoRepository.saveAndFlush(owned);
        Long ownedId = owned.getId();

        runner.run(new DefaultApplicationArguments());

        Assertions.assertEquals(other.getId(),
                videoRepository.findById(ownedId).orElseThrow().getOwnerId(),
                "Video đã có chủ không được bị gán lại cho ADMIN");
    }

    @Test
    @DisplayName("Không có ADMIN nào thì bỏ qua, không ném lỗi")
    void noAdmin_doesNotThrow() {
        userRepository.deleteAll();   // xoá luôn admin

        Assertions.assertDoesNotThrow(() -> runner.run(new DefaultApplicationArguments()),
                "Thiếu ADMIN không được làm app không khởi động được");
        Assertions.assertNull(videoRepository.findById(orphan.getId()).orElseThrow().getOwnerId());
    }
}

package com.autocut.plan;

import com.autocut.auth.AuthPrincipal;
import com.autocut.entity.UserEntity;
import com.autocut.repository.UserRepository;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.util.Optional;

import static org.mockito.Mockito.when;

/**
 * F02b — phân hạng người dùng, kể cả khách chưa đăng nhập.
 *
 * <p>Điểm cốt lõi: guest KHÔNG phải "không có gói". Guest có gói GUEST với hạn mức
 * riêng, để mọi nơi đọc hạn mức dùng chung một đường và không phải viết
 * {@code if (principal == null)} rải rác.
 */
class PlanServiceTest {

    private UserRepository userRepo;
    private PlanRepository planRepo;
    private PlanService service;

    @BeforeEach
    void setUp() {
        userRepo = Mockito.mock(UserRepository.class);
        planRepo = Mockito.mock(PlanRepository.class);
        service = new PlanService(userRepo, planRepo);
    }

    private static AuthPrincipal principal(long id, String role) {
        return new AuthPrincipal(id, "u" + id + "@x.vn", role, false, "jti");
    }

    private void userWithPlan(long id, String planCode) {
        UserEntity u = new UserEntity("u" + id + "@x.vn", "hash", "U" + id, "INSTRUCTOR");
        u.setPlanCode(planCode);
        when(userRepo.findById(id)).thenReturn(Optional.of(u));
    }

    // ------------------------------------------------------- khách chưa đăng nhập

    @Test
    @DisplayName("Chưa đăng nhập thì có gói GUEST, không phải null hay FREE")
    void guest_hasGuestPlan() {
        Assertions.assertEquals(PlanCode.GUEST, service.planOf(null));
    }

    @Test
    @DisplayName("GUEST bị chèn watermark — đây là thứ tính năng logo cần")
    void guest_requiresWatermark() {
        stubPlan("GUEST", true, true, false);
        Assertions.assertTrue(service.requiresWatermark(null));
    }

    @Test
    @DisplayName("GUEST được phân tích AI nhưng KHÔNG được xuất bản")
    void guest_canAnalyze_cannotExport() {
        // Hạn mức CHỈ đọc từ bảng plans, nên test phải stub đúng dòng GUEST —
        // giá trị thật lấy từ migration V202612021500__user_plans.sql.
        stubPlan("GUEST", true, true, false);

        Assertions.assertTrue(service.canAnalyze(null),
                "Khách phải thử được tính năng, nếu không thì không ai dùng thử");
        Assertions.assertFalse(service.canExport(null),
                "Khách chưa đăng nhập không được tải video về");
    }

    /** Stub một dòng trong bảng plans — nguồn sự thật duy nhất về hạn mức. */
    private void stubPlan(String code, boolean watermark, boolean aiAnalyze, boolean allowExport) {
        PlanEntity e = Mockito.mock(PlanEntity.class);
        when(e.getWatermarkEnabled()).thenReturn(watermark);
        when(e.getAllowAiAnalyze()).thenReturn(aiAnalyze);
        when(e.getAllowExport()).thenReturn(allowExport);
        when(planRepo.findById(code)).thenReturn(Optional.of(e));
    }

    @Test
    @DisplayName("principal có userId null cũng coi là guest, không nổ NullPointerException")
    void nullUserId_isGuest() {
        AuthPrincipal weird = new AuthPrincipal(null, null, null, false, null);
        Assertions.assertEquals(PlanCode.GUEST, service.planOf(weird));
    }

    // ------------------------------------------------------- người đã đăng nhập

    @Test
    @DisplayName("Người mới đăng ký mặc định là FREE")
    void newUser_defaultsToFree() {
        userWithPlan(1L, "FREE");
        Assertions.assertEquals(PlanCode.FREE, service.planOf(principal(1L, "INSTRUCTOR")));
    }

    @Test
    @DisplayName("FREE phải chèn watermark, PRO thì không")
    void free_hasWatermark_proDoesNot() {
        userWithPlan(1L, "FREE");
        userWithPlan(2L, "PRO");
        stubPlan("FREE", true, true, true);
        stubPlan("PRO", false, true, true);

        Assertions.assertTrue(service.requiresWatermark(principal(1L, "INSTRUCTOR")));
        Assertions.assertFalse(service.requiresWatermark(principal(2L, "INSTRUCTOR")));
    }

    @Test
    @DisplayName("plan_code rác trong DB thì rơi về FREE, không làm sập request")
    void garbagePlanCode_fallsBackToFree() {
        userWithPlan(1L, "KHONG_TON_TAI");
        Assertions.assertEquals(PlanCode.FREE, service.planOf(principal(1L, "INSTRUCTOR")));
    }

    @Test
    @DisplayName("User không có trong DB thì coi là guest — an toàn hơn là cấp FREE")
    void missingUser_isGuest() {
        when(userRepo.findById(999L)).thenReturn(Optional.empty());
        Assertions.assertEquals(PlanCode.GUEST, service.planOf(principal(999L, "INSTRUCTOR")),
                "Không tìm thấy user thì không được cấp hạn mức của người đã đăng nhập");
    }

    // ------------------------------------------------------- hạn mức từ bảng plans

    @Test
    @DisplayName("Đọc hạn mức từ bảng plans khi có dòng, không dùng hằng số trong enum")
    void detailsOf_readsFromTable() {
        userWithPlan(1L, "PRO");
        PlanEntity pro = Mockito.mock(PlanEntity.class);
        when(pro.getWatermarkEnabled()).thenReturn(false);
        when(pro.getAllowExport()).thenReturn(true);
        when(planRepo.findById("PRO")).thenReturn(Optional.of(pro));

        Assertions.assertFalse(service.requiresWatermark(principal(1L, "INSTRUCTOR")),
                "Phải đọc cờ từ bảng plans, không lấy từ enum");
        Assertions.assertTrue(service.canExport(principal(1L, "INSTRUCTOR")));
    }

    @Test
    @DisplayName("Bảng plans thiếu dòng: chèn watermark, nhưng TỪ CHỐI AI và xuất bản")
    void detailsOf_missingRow_failsClosed() {
        userWithPlan(1L, "GUEST");
        when(planRepo.findById("GUEST")).thenReturn(Optional.empty());

        // Thiếu dữ liệu cấu hình phải đóng cửa, không mở. Chèn watermark là
        // ngoại lệ duy nhất: thà đánh dấu thừa còn hơn lọt video không bản quyền.
        Assertions.assertTrue(service.requiresWatermark(principal(1L, "INSTRUCTOR")),
                "Thiếu hạn mức thì phải coi như cần chèn watermark");
        Assertions.assertFalse(service.canAnalyze(principal(1L, "INSTRUCTOR")),
                "Thiếu hạn mức KHÔNG được mở cửa AI");
        Assertions.assertFalse(service.canExport(principal(1L, "INSTRUCTOR")),
                "Thiếu hạn mức KHÔNG được cho xuất bản");
    }

    // ------------------------------------------------------- bảng hạng

    @Test
    @DisplayName("Thứ hạng gói tăng dần: GUEST < FREE < PRO < TEAM < ENTERPRISE")
    void planRanks_ascending() {
        Assertions.assertTrue(PlanCode.GUEST.rank() < PlanCode.FREE.rank());
        Assertions.assertTrue(PlanCode.FREE.rank() < PlanCode.PRO.rank());
        Assertions.assertTrue(PlanCode.PRO.rank() < PlanCode.TEAM.rank());
        Assertions.assertTrue(PlanCode.TEAM.rank() < PlanCode.ENTERPRISE.rank());
    }

    @Test
    @DisplayName("atLeast so sánh theo hạng, không theo tên (FREE > ENTERPRISE nếu so chuỗi)")
    void atLeast_usesRankNotName() {
        Assertions.assertTrue(PlanCode.PRO.atLeast(PlanCode.FREE));
        Assertions.assertFalse(PlanCode.FREE.atLeast(PlanCode.PRO));
        Assertions.assertTrue(PlanCode.ENTERPRISE.atLeast(PlanCode.GUEST));
        Assertions.assertTrue("FREE".compareTo("ENTERPRISE") > 0,
                "Chứng minh vì sao KHÔNG được so sánh bằng tên");
    }

    @Test
    @DisplayName("Enum KHÔNG chứa hạn mức — chỉ bảng plans là nguồn sự thật")
    void enumHoldsNoQuota() {
        // Chứng minh bằng reflection: enum chỉ có 1 field (rank). Nếu ai thêm lại
        // bản sao hạn mức vào enum thì test này đỏ, và đó là lúc phải nhớ rằng
        // hai nguồn sự thật sẽ lệch nhau.
        java.lang.reflect.Field[] fields = PlanCode.class.getDeclaredFields();
        long nonStatic = java.util.Arrays.stream(fields)
                .filter(f -> !java.lang.reflect.Modifier.isStatic(f.getModifiers()))
                .count();
        Assertions.assertEquals(1, nonStatic,
                "PlanCode chỉ được có 1 field (rank). Có " + nonStatic
                        + " field nghĩa là hạn mức đang bị sao chép khỏi bảng plans");
    }
}

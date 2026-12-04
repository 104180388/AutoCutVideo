package com.autocut.plan;

import com.autocut.auth.AuthPrincipal;
import com.autocut.entity.UserEntity;
import com.autocut.repository.UserRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Optional;

/**
 * Trả lời một câu duy nhất: người đang gọi thuộc gói nào.
 *
 * <p>Guest (chưa đăng nhập) cũng có gói — {@link PlanCode#GUEST}. Nhờ vậy nơi dùng
 * không phải viết {@code if (principal == null)} rồi tự đặt hạn mức; nếu viết rải
 * rác thì chắc chắn có chỗ quên và chỗ đó thành lỗ hổng.
 */
@Service
public class PlanService {

    private static final Logger log = LoggerFactory.getLogger(PlanService.class);

    private final UserRepository userRepository;
    private final PlanRepository planRepository;

    public PlanService(UserRepository userRepository, PlanRepository planRepository) {
        this.userRepository = userRepository;
        this.planRepository = planRepository;
    }

    /** Gói của người gọi. Chưa đăng nhập thì GUEST. */
    @Transactional(readOnly = true)
    public PlanCode planOf(AuthPrincipal principal) {
        if (principal == null || principal.userId() == null) {
            return PlanCode.guest();
        }
        return userRepository.findById(principal.userId())
                .map(UserEntity::getPlanCode)
                .map(PlanCode::fromCode)
                .orElse(PlanCode.guest());
    }

    /**
     * Hạn mức chi tiết đọc từ bảng {@code plans}.
     *
     * <p>Đọc DB mỗi lần chứ không cache: đổi hạn mức trên DB phải có hiệu lực ngay,
     * không phải khởi động lại. Bảng chỉ vài dòng và khoá chính là code nên rẻ.
     *
     * <p>Rỗng chỉ khi DB thiếu dòng seed — đó là lỗi cấu hình, không phải trạng
     * thái bình thường. Nơi gọi phải quyết định rõ, không được bịa hạn mức cao.
     */
    @Transactional(readOnly = true)
    public Optional<PlanEntity> detailsOf(AuthPrincipal principal) {
        return planRepository.findById(planOf(principal).name());
    }

    /**
     * Có phải chèn logo bản quyền không. Thiếu dòng trong bảng plans thì coi như
     * PHẢI chèn — thà chèn thừa còn hơn để lọt video không đánh dấu bản quyền.
     */
    @Transactional(readOnly = true)
    public boolean requiresWatermark(AuthPrincipal principal) {
        return detailsOf(principal)
                .map(p -> Boolean.TRUE.equals(p.getWatermarkEnabled()))
                .orElseGet(() -> {
                    log.warn("Bảng plans thiếu gói {} — mặc định coi như phải chèn watermark",
                            planOf(principal));
                    return true;
                });
    }

    /** Được dùng AI phân tích không. Thiếu dữ liệu thì TỪ CHỐI, không mở cửa. */
    @Transactional(readOnly = true)
    public boolean canAnalyze(AuthPrincipal principal) {
        return detailsOf(principal)
                .map(p -> Boolean.TRUE.equals(p.getAllowAiAnalyze()))
                .orElseGet(() -> {
                    log.warn("Bảng plans thiếu gói {} — từ chối phân tích AI", planOf(principal));
                    return false;
                });
    }

    /** Được xuất bản không. Thiếu dữ liệu thì TỪ CHỐI. */
    @Transactional(readOnly = true)
    public boolean canExport(AuthPrincipal principal) {
        return detailsOf(principal)
                .map(p -> Boolean.TRUE.equals(p.getAllowExport()))
                .orElseGet(() -> {
                    log.warn("Bảng plans thiếu gói {} — từ chối xuất bản", planOf(principal));
                    return false;
                });
    }
}

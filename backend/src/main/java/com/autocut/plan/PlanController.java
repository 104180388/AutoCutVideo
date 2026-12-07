package com.autocut.plan;

import com.autocut.auth.AuthPrincipal;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Công bố hạn mức của người đang gọi — kể cả khách CHƯA ĐĂNG NHẬP.
 *
 * <p>Đây là điểm khác biệt so với {@code /api/v1/auth/me}: endpoint đó đòi đăng
 * nhập nên không dùng được cho khách. Frontend gọi endpoint này trước khi biết
 * người dùng là ai, để ẩn/hiện nút và hiện nhãn gói.
 *
 * <p>Chỉ trả thông tin hạn mức công khai. Không trả email, không trả id.
 */
@RestController
@RequestMapping("/api/v1/plans")
public class PlanController {

    private final PlanService planService;

    public PlanController(PlanService planService) {
        this.planService = planService;
    }

    /**
     * Gói hiện tại của người gọi. Không có Authorization header thì trả GUEST.
     *
     * <p>Cố ý trả 200 cho cả guest, không trả 401: đây là thông tin công khai, và
     * frontend cần đọc được trước khi đăng nhập. Trả 401 sẽ buộc frontend phải
     * đoán hạn mức khi chưa đăng nhập, dễ đoán sai.
     */
    @GetMapping("/current")
    public ResponseEntity<Map<String, Object>> current(
            @AuthenticationPrincipal AuthPrincipal principal) {

        PlanCode code = planService.planOf(principal);

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("code", code.name());
        body.put("rank", code.rank());
        body.put("is_guest", principal == null || principal.userId() == null);

        // Đọc từ bảng plans để đổi hạn mức trên DB có hiệu lực ngay. Thiếu dòng thì
        // trả mức THẤP NHẤT, không bịa mức cao — endpoint công khai không được
        // quảng cáo quyền mà người dùng không thật sự có.
        planService.detailsOf(principal).ifPresentOrElse(p -> {
            body.put("name", p.getName());
            body.put("storage_bytes", p.getStorageBytes());
            body.put("ai_minutes_per_month", p.getAiMinutesPerMonth());
            body.put("watermark", Boolean.TRUE.equals(p.getWatermarkEnabled()));
            body.put("allow_ai_analyze", Boolean.TRUE.equals(p.getAllowAiAnalyze()));
            body.put("allow_export", Boolean.TRUE.equals(p.getAllowExport()));
        }, () -> {
            body.put("name", code.name());
            body.put("watermark", true);
            body.put("allow_ai_analyze", false);
            body.put("allow_export", false);
        });

        return ResponseEntity.ok(body);
    }
}

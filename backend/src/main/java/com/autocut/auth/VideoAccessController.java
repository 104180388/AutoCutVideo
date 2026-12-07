package com.autocut.auth;

import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Quản lý quyền trên một video (F02 §6.2). Chỉ OWNER (hoặc ADMIN hệ thống) gọi được —
 * mỗi endpoint kiểm {@link Permission#MANAGE} trước khi làm gì.
 *
 * <p>Ba endpoint ở đây là đường DUY NHẤT để chia sẻ video. Không có chúng thì
 * {@code video_access} chỉ có dòng OWNER do upload tạo ra, và tính năng phân quyền
 * trên thực tế không dùng được.
 */
@RestController
@RequestMapping("/api/v1/videos")
public class VideoAccessController {

    private final AccessService accessService;

    public VideoAccessController(AccessService accessService) {
        this.accessService = accessService;
    }

    /** Danh sách người có quyền trên video. */
    @GetMapping("/{id}/access")
    public ResponseEntity<List<Map<String, Object>>> list(
            @AuthenticationPrincipal AuthPrincipal principal,
            @PathVariable("id") Long videoId) {
        // MANAGE chứ không phải VIEW: danh sách người có quyền là thông tin quản trị,
        // người chỉ xem video không cần biết ai khác cũng xem được.
        accessService.require(principal, videoId, Permission.MANAGE);

        List<Map<String, Object>> body = accessService.listAccess(videoId).stream()
                .map(a -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("user_id", a.getUserId());
                    m.put("permission", a.getPermission().name());
                    m.put("granted_by", a.getGrantedBy());
                    return m;
                })
                .toList();
        return ResponseEntity.ok(body);
    }

    /** Cấp hoặc đổi quyền cho một người. */
    @PutMapping("/{id}/access/{userId}")
    public ResponseEntity<Map<String, Object>> grant(
            @AuthenticationPrincipal AuthPrincipal principal,
            @PathVariable("id") Long videoId,
            @PathVariable("userId") Long targetUserId,
            @RequestBody Map<String, String> body) {
        accessService.require(principal, videoId, Permission.MANAGE);

        VideoAccessRole role = parseRole(body == null ? null : body.get("permission"));
        accessService.grant(videoId, targetUserId, role, principal.userId());

        return ResponseEntity.ok(Map.of(
                "video_id", videoId,
                "user_id", targetUserId,
                "permission", role.name()));
    }

    /** Thu hồi quyền. OWNER không thu hồi được (AccessService ném lỗi). */
    @DeleteMapping("/{id}/access/{userId}")
    public ResponseEntity<Map<String, Object>> revoke(
            @AuthenticationPrincipal AuthPrincipal principal,
            @PathVariable("id") Long videoId,
            @PathVariable("userId") Long targetUserId) {
        accessService.require(principal, videoId, Permission.MANAGE);
        accessService.revoke(videoId, targetUserId);
        return ResponseEntity.ok(Map.of(
                "video_id", videoId,
                "user_id", targetUserId,
                "revoked", true));
    }

    /**
     * Đọc tên vai trò, không im lặng nhận giá trị lạ.
     *
     * <p>Không dùng {@code valueOf} trực tiếp: giá trị sai sẽ ném
     * {@link IllegalArgumentException} và người gọi nhận 500 thay vì 400, không biết
     * mình gõ sai gì.
     */
    private static VideoAccessRole parseRole(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new AuthException(org.springframework.http.HttpStatus.BAD_REQUEST,
                    "INVALID_PERMISSION",
                    "Thiếu trường 'permission'. Giá trị hợp lệ: OWNER, EDITOR, REVIEWER, VIEWER.");
        }
        try {
            return VideoAccessRole.valueOf(raw.trim().toUpperCase(java.util.Locale.ROOT));
        } catch (IllegalArgumentException ex) {
            throw new AuthException(org.springframework.http.HttpStatus.BAD_REQUEST,
                    "INVALID_PERMISSION",
                    "Quyền '" + raw + "' không hợp lệ. Giá trị hợp lệ: OWNER, EDITOR, REVIEWER, VIEWER.");
        }
    }
}

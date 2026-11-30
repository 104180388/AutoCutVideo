package com.autocut.controller;

import com.autocut.auth.AuthException;
import com.autocut.auth.AuthPrincipal;
import com.autocut.entity.UserEntity;
import com.autocut.repository.UserRepository;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Endpoints quản trị người dùng & phân quyền hệ thống (chỉ ADMIN).
 */
@RestController
@RequestMapping("/api/v1/admin/users")
public class AdminUserController {

    public static final Set<String> VALID_ROLES = Set.of("ADMIN", "INSTRUCTOR", "EDITOR", "VIEWER");

    private final UserRepository userRepository;

    public AdminUserController(UserRepository userRepository) {
        this.userRepository = userRepository;
    }

    @GetMapping
    public ResponseEntity<Map<String, Object>> listUsers(@AuthenticationPrincipal AuthPrincipal principal) {
        requireAdmin(principal);
        List<Map<String, Object>> users = userRepository.findAll().stream()
                .sorted(Comparator.comparing(UserEntity::getId, Comparator.nullsLast(Long::compareTo)))
                .map(AdminUserController::toAdminUserDto)
                .toList();
        return ResponseEntity.ok(Map.of("users", users));
    }

    @PatchMapping("/{id}/role")
    @Transactional
    public ResponseEntity<Map<String, Object>> updateUserRole(
            @AuthenticationPrincipal AuthPrincipal principal,
            @PathVariable("id") Long userId,
            @RequestBody(required = false) Map<String, Object> body) {

        requireAdmin(principal);

        String rawRole = body != null && body.get("role") != null ? String.valueOf(body.get("role")) : "";
        String normalizedRole = rawRole.trim().toUpperCase(Locale.ROOT);
        if (!VALID_ROLES.contains(normalizedRole)) {
            throw new AuthException(
                    HttpStatus.BAD_REQUEST,
                    "INVALID_ROLE",
                    "Vai trò không hợp lệ. Chỉ chấp nhận: ADMIN, INSTRUCTOR, EDITOR, VIEWER."
            );
        }

        UserEntity target = userRepository.findById(userId)
                .orElseThrow(() -> new AuthException(
                        HttpStatus.NOT_FOUND,
                        "USER_NOT_FOUND",
                        "Không tìm thấy người dùng."
                ));

        boolean currentlyAdmin = "ADMIN".equalsIgnoreCase(normalizeStoredRole(target.getRole()));
        if (currentlyAdmin && !"ADMIN".equals(normalizedRole)) {
            long activeAdmins = userRepository.findAll().stream()
                    .filter(u -> Boolean.TRUE.equals(u.getIsActive()))
                    .filter(u -> "ADMIN".equalsIgnoreCase(normalizeStoredRole(u.getRole())))
                    .count();
            if (principal.userId().equals(target.getId()) || activeAdmins <= 1) {
                throw new AuthException(
                        HttpStatus.BAD_REQUEST,
                        "CANNOT_DEMOTE_LAST_ADMIN",
                        "Không thể tự hạ quyền hoặc hạ quyền quản trị viên cuối cùng của hệ thống."
                );
            }
        }

        target.setRole(normalizedRole);
        UserEntity saved = userRepository.save(target);
        return ResponseEntity.ok(Map.of(
                "status", "SUCCESS",
                "user", toAdminUserDto(saved)
        ));
    }

    private static void requireAdmin(AuthPrincipal principal) {
        if (principal == null) {
            throw new AuthException(HttpStatus.UNAUTHORIZED, "AUTH_REQUIRED", "Chưa đăng nhập.");
        }
        if (!"ADMIN".equalsIgnoreCase(principal.role())) {
            throw new AuthException(HttpStatus.FORBIDDEN, "ACCESS_DENIED", "Chỉ quản trị viên mới có quyền truy cập.");
        }
    }

    private static String normalizeStoredRole(String role) {
        if (role == null || role.isBlank() || "MEMBER".equalsIgnoreCase(role.trim())) {
            return "INSTRUCTOR";
        }
        return role.trim().toUpperCase(Locale.ROOT);
    }

    static Map<String, Object> toAdminUserDto(UserEntity user) {
        Map<String, Object> dto = new LinkedHashMap<>();
        dto.put("id", user.getId());
        dto.put("email", user.getEmail());
        dto.put("full_name", user.getFullName() != null ? user.getFullName() : user.getEmail());
        dto.put("role", normalizeStoredRole(user.getRole()));
        dto.put("is_active", Boolean.TRUE.equals(user.getIsActive()));
        dto.put("storage_used_bytes", user.getStorageUsedBytes() != null ? user.getStorageUsedBytes() : 0L);
        dto.put("storage_limit_bytes", user.getStorageLimitBytes() != null ? user.getStorageLimitBytes() : 2147483648L);
        dto.put("last_login_at", user.getLastLoginAt());
        dto.put("created_at", user.getCreatedAt());
        return dto;
    }
}

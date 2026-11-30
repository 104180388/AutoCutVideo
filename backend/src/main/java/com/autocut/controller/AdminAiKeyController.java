package com.autocut.controller;

import com.autocut.ai.AiKeyService;
import com.autocut.auth.AuthException;
import com.autocut.auth.AuthPrincipal;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * Endpoints quản lý API key của các AI provider ngay trên giao diện Admin (F07).
 */
@RestController
@RequestMapping("/api/v1/admin/ai-keys")
public class AdminAiKeyController {

    private final AiKeyService aiKeyService;

    public AdminAiKeyController(AiKeyService aiKeyService) {
        this.aiKeyService = aiKeyService;
    }

    @GetMapping
    public ResponseEntity<Map<String, Object>> listKeys(@AuthenticationPrincipal AuthPrincipal principal) {
        requireAdmin(principal);
        return ResponseEntity.ok(Map.of(
                "canPersistToDb", aiKeyService.canPersistToDatabase(),
                "providers", aiKeyService.listProviderStatuses()
        ));
    }

    @PutMapping("/{provider}")
    public ResponseEntity<Map<String, Object>> upsertKey(
            @AuthenticationPrincipal AuthPrincipal principal,
            @PathVariable("provider") String provider,
            @RequestBody(required = false) Map<String, Object> body) {

        requireAdmin(principal);
        String apiKey = body != null && body.get("apiKey") != null ? String.valueOf(body.get("apiKey")) : "";
        String defaultModel = body != null && body.get("defaultModel") != null
                ? String.valueOf(body.get("defaultModel"))
                : null;

        AiKeyService.AiProviderStatus updated = aiKeyService.saveKey(provider, apiKey, defaultModel, principal.userId());
        return ResponseEntity.ok(Map.of(
                "status", "SUCCESS",
                "provider", updated
        ));
    }

    @DeleteMapping("/{provider}")
    public ResponseEntity<Map<String, Object>> deleteKey(
            @AuthenticationPrincipal AuthPrincipal principal,
            @PathVariable("provider") String provider) {

        requireAdmin(principal);
        boolean deleted = aiKeyService.deleteKey(provider);
        String normalized = AiKeyService.normalizeProvider(provider);
        AiKeyService.AiProviderStatus current = aiKeyService.listProviderStatuses().stream()
                .filter(p -> p.provider().equals(normalized))
                .findFirst()
                .orElse(null);

        return ResponseEntity.ok(Map.of(
                "status", "SUCCESS",
                "deleted", deleted,
                "provider", current != null ? current : Map.of("provider", normalized, "source", "NONE")
        ));
    }

    @PostMapping("/{provider}/test")
    public ResponseEntity<AiKeyService.KeyTestResult> testKey(
            @AuthenticationPrincipal AuthPrincipal principal,
            @PathVariable("provider") String provider,
            @RequestBody(required = false) Map<String, Object> body) {

        requireAdmin(principal);
        String candidateKey = body != null && body.get("apiKey") != null
                ? String.valueOf(body.get("apiKey"))
                : null;
        return ResponseEntity.ok(aiKeyService.testKey(provider, candidateKey));
    }

    private static void requireAdmin(AuthPrincipal principal) {
        if (principal == null) {
            throw new AuthException(HttpStatus.UNAUTHORIZED, "AUTH_REQUIRED", "Chưa đăng nhập.");
        }
        if (!"ADMIN".equalsIgnoreCase(principal.role())) {
            throw new AuthException(HttpStatus.FORBIDDEN, "ACCESS_DENIED", "Chỉ quản trị viên mới có quyền truy cập.");
        }
    }
}

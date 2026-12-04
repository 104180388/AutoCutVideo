package com.autocut.controller;

import com.autocut.ai.AiChatService;
import com.autocut.ai.AiKeyService;
import com.autocut.auth.AuthException;
import com.autocut.auth.AuthPrincipal;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Endpoints AI Chat & danh sách nhà cung cấp khả dụng (chỉ dành cho người dùng đã đăng nhập).
 */
@RestController
@RequestMapping("/api/v1/ai")
public class AiChatController {

    private final AiKeyService aiKeyService;
    private final AiChatService aiChatService;

    public AiChatController(AiKeyService aiKeyService, AiChatService aiChatService) {
        this.aiKeyService = aiKeyService;
        this.aiChatService = aiChatService;
    }

    @GetMapping("/providers")
    public ResponseEntity<Map<String, Object>> listProviders(@AuthenticationPrincipal AuthPrincipal principal) {
        if (principal == null) {
            throw new AuthException(HttpStatus.UNAUTHORIZED, "AUTH_REQUIRED", "Chưa đăng nhập.");
        }
        List<Map<String, Object>> items = aiKeyService.listProviderStatuses().stream()
                .map(s -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("provider", s.provider());
                    m.put("chatModelId", toChatModelId(s.provider()));
                    m.put("displayName", s.displayName());
                    m.put("available", s.configured());
                    m.put("defaultModel", s.defaultModel());
                    return m;
                })
                .toList();
        return ResponseEntity.ok(Map.of("providers", items));
    }

    @PostMapping("/chat")
    @SuppressWarnings("unchecked")
    public ResponseEntity<Map<String, Object>> chat(
            @AuthenticationPrincipal AuthPrincipal principal,
            @RequestBody(required = false) Map<String, Object> body) {

        if (principal == null) {
            throw new AuthException(HttpStatus.UNAUTHORIZED, "AUTH_REQUIRED", "Chưa đăng nhập.");
        }
        if (body == null) {
            throw new AuthException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "Thiếu nội dung hội thoại.");
        }

        Object messagesObj = body.get("messages");
        if (!(messagesObj instanceof List<?> rawMsgs) || rawMsgs.isEmpty()) {
            throw new AuthException(HttpStatus.BAD_REQUEST, "EMPTY_MESSAGES", "Tin nhắn không được để trống.");
        }

        String model = body.get("model") != null ? String.valueOf(body.get("model")) : "groq";
        Map<String, Object> videoContext = body.get("videoContext") instanceof Map<?, ?> vc
                ? (Map<String, Object>) vc
                : null;

        // Tuyệt đối bỏ qua bất kỳ trường apiKey nào client tự gửi (F07 AC-5).
        AiChatService.ChatResult result = aiChatService.chat(
                model,
                (List<Map<String, Object>>) (List<?>) rawMsgs,
                videoContext
        );

        Map<String, Object> response = new LinkedHashMap<>();
        response.put("reply", result.reply());
        response.put("provider", result.provider());
        if (result.model() != null) {
            response.put("model", result.model());
        }
        if (result.missingKey()) {
            response.put("missingKey", true);
        }
        return ResponseEntity.ok(response);
    }

    private static String toChatModelId(String provider) {
        return switch (provider) {
            case "openai" -> "chatgpt";
            case "anthropic" -> "claude";
            default -> provider;
        };
    }
}

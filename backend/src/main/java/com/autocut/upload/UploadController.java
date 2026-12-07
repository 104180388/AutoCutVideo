package com.autocut.upload;

import com.autocut.auth.AuthPrincipal;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.util.*;

/**
 * REST API cho luồng upload chia khúc trực tiếp lên R2 và resume (F11).
 */
@RestController
@RequestMapping("/api/v1/uploads")
public class UploadController {

    private final UploadService uploadService;

    public UploadController(UploadService uploadService) {
        this.uploadService = uploadService;
    }

    @PostMapping
    public ResponseEntity<?> initUpload(@RequestBody Map<String, Object> payload,
                                        @AuthenticationPrincipal AuthPrincipal principal) {
        String fileName = payload.get("fileName") != null ? String.valueOf(payload.get("fileName")) : "";
        long fileSize = payload.get("fileSize") instanceof Number n ? n.longValue() : 0L;
        String contentType = payload.get("contentType") != null ? String.valueOf(payload.get("contentType")) : "";
        String fingerprint = payload.get("fingerprint") != null ? String.valueOf(payload.get("fingerprint")) : "";

        Long ownerId = principal != null ? principal.userId() : null;
        Map<String, Object> res = uploadService.initUpload(ownerId, fileName, fileSize, contentType, fingerprint);
        boolean resumed = Boolean.TRUE.equals(res.get("resumed"));
        return ResponseEntity.status(resumed ? HttpStatus.OK : HttpStatus.CREATED).body(res);
    }

    @GetMapping("/{id}")
    public ResponseEntity<?> getStatus(@PathVariable UUID id,
                                       @AuthenticationPrincipal AuthPrincipal principal) {
        Long requesterId = principal != null ? principal.userId() : null;
        boolean isAdmin = principal != null && "ADMIN".equalsIgnoreCase(principal.role());
        return ResponseEntity.ok(uploadService.getUploadStatus(id, requesterId, isAdmin));
    }

    @PostMapping("/{id}/parts")
    public ResponseEntity<?> presignParts(@PathVariable UUID id,
                                          @RequestBody Map<String, Object> payload,
                                          @AuthenticationPrincipal AuthPrincipal principal) {
        Long requesterId = principal != null ? principal.userId() : null;
        boolean isAdmin = principal != null && "ADMIN".equalsIgnoreCase(principal.role());

        List<Integer> partNumbers = new ArrayList<>();
        Object raw = payload.get("partNumbers");
        if (raw instanceof List<?> list) {
            for (Object item : list) {
                if (item instanceof Number n) {
                    partNumbers.add(n.intValue());
                }
            }
        }
        return ResponseEntity.ok(uploadService.presignParts(id, requesterId, isAdmin, partNumbers));
    }

    @PostMapping("/{id}/complete")
    public ResponseEntity<?> complete(@PathVariable UUID id,
                                      @AuthenticationPrincipal AuthPrincipal principal) {
        Long requesterId = principal != null ? principal.userId() : null;
        boolean isAdmin = principal != null && "ADMIN".equalsIgnoreCase(principal.role());
        return ResponseEntity.ok(uploadService.completeUpload(id, requesterId, isAdmin));
    }

    @DeleteMapping("/{id}")
    public ResponseEntity<?> abort(@PathVariable UUID id,
                                   @AuthenticationPrincipal AuthPrincipal principal) {
        Long requesterId = principal != null ? principal.userId() : null;
        boolean isAdmin = principal != null && "ADMIN".equalsIgnoreCase(principal.role());
        uploadService.abortUpload(id, requesterId, isAdmin);
        return ResponseEntity.noContent().build();
    }

    @ExceptionHandler(UploadException.class)
    public ResponseEntity<Map<String, Object>> handleUploadException(UploadException ex) {
        // AD-5: lỗi trả theo dạng { "error": { "code", "message", "details" } }.
        Map<String, Object> inner = new LinkedHashMap<>();
        inner.put("code", ex.getErrorCode());
        inner.put("message", ex.getMessage());
        if (!ex.getDetails().isEmpty()) {
            inner.put("details", ex.getDetails());
        }
        return ResponseEntity.status(ex.getHttpStatus()).body(Map.of("error", inner));
    }
}

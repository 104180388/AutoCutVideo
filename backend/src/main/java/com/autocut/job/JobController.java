package com.autocut.job;

import com.autocut.auth.AuthPrincipal;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * API theo dõi và điều khiển job (F09 §6.2).
 *
 * <p>Quyền: không xem được thì trả 404 chứ không phải 403 — không để lộ job
 * có tồn tại (AD-2).
 */
@RestController
@RequestMapping("/api/v1/jobs")
public class JobController {

    private final JobService jobService;

    public JobController(JobService jobService) {
        this.jobService = jobService;
    }

    @GetMapping("/{id}")
    public ResponseEntity<Map<String, Object>> get(@AuthenticationPrincipal AuthPrincipal principal,
                                                   @PathVariable("id") UUID id) {
        AuthPrincipal p = requireLogin(principal);
        JobEntity job = jobService.getForViewer(id, p.userId(), isAdmin(p));
        return ResponseEntity.ok(toDto(job));
    }

    @GetMapping
    public ResponseEntity<Map<String, Object>> list(@AuthenticationPrincipal AuthPrincipal principal,
                                                    @RequestParam(value = "status", required = false) String status,
                                                    @RequestParam(value = "type", required = false) String type,
                                                    @RequestParam(value = "page", defaultValue = "0") int page,
                                                    @RequestParam(value = "size", defaultValue = "20") int size) {
        AuthPrincipal p = requireLogin(principal);
        boolean admin = isAdmin(p);
        JobStatus jobStatus = parseEnum(JobStatus.class, status);
        JobType jobType = parseEnum(JobType.class, type);

        // Admin xem được tất cả; người thường chỉ thấy job của mình.
        Long ownerFilter = admin ? null : p.userId();
        List<JobEntity> jobs = jobService.list(ownerFilter, jobType, jobStatus, page, size);
        List<Map<String, Object>> items = jobs.stream().map(JobController::toDto).toList();
        return ResponseEntity.ok(Map.of("jobs", items, "count", items.size(), "page", page));
    }

    @PostMapping("/{id}/cancel")
    public ResponseEntity<Map<String, Object>> cancel(@AuthenticationPrincipal AuthPrincipal principal,
                                                      @PathVariable("id") UUID id) {
        AuthPrincipal p = requireLogin(principal);
        return ResponseEntity.ok(toDto(jobService.cancel(id, p.userId(), isAdmin(p))));
    }

    @PostMapping("/{id}/retry")
    public ResponseEntity<Map<String, Object>> retry(@AuthenticationPrincipal AuthPrincipal principal,
                                                     @PathVariable("id") UUID id) {
        AuthPrincipal p = requireLogin(principal);
        return ResponseEntity.ok(toDto(jobService.retry(id, p.userId())));
    }

    // --- phân quyền ---

    private static AuthPrincipal requireLogin(AuthPrincipal principal) {
        if (principal == null) {
            throw new JobService.AuthJobException(HttpStatus.UNAUTHORIZED, "AUTH_REQUIRED",
                    "Chưa đăng nhập.");
        }
        return principal;
    }

    private static boolean isAdmin(AuthPrincipal p) {
        return "ADMIN".equalsIgnoreCase(p.role());
    }

    private static <E extends Enum<E>> E parseEnum(Class<E> type, String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return Enum.valueOf(type, raw.trim().toUpperCase(java.util.Locale.ROOT));
        } catch (IllegalArgumentException ex) {
            return null;
        }
    }

    // --- chuyển entity sang JSON trả client ---

    static Map<String, Object> toDto(JobEntity job) {
        Map<String, Object> dto = new LinkedHashMap<>();
        dto.put("id", job.getId().toString());
        dto.put("type", job.getType().name());
        dto.put("status", job.getStatus().name());
        dto.put("progress", job.getProgress());
        dto.put("message", job.getMessage());
        dto.put("attempts", job.getAttempts());
        dto.put("maxAttempts", job.getMaxAttempts());
        dto.put("videoId", job.getVideoId());
        dto.put("cancelRequested", job.getCancelRequested());
        dto.put("createdAt", job.getCreatedAt() != null ? job.getCreatedAt().toString() : null);
        dto.put("startedAt", job.getStartedAt() != null ? job.getStartedAt().toString() : null);
        dto.put("finishedAt", job.getFinishedAt() != null ? job.getFinishedAt().toString() : null);
        dto.put("result", job.getResult());

        if (job.getErrorCode() != null || job.getErrorMessage() != null) {
            Map<String, Object> error = new LinkedHashMap<>();
            error.put("code", job.getErrorCode());
            error.put("message", job.getErrorMessage());
            dto.put("error", error);
        } else {
            dto.put("error", null);
        }
        return dto;
    }

    // --- xử lý lỗi nghiệp vụ ---

    @ExceptionHandler(JobService.AuthJobException.class)
    public ResponseEntity<Map<String, Object>> handleAuth(JobService.AuthJobException ex) {
        return error(ex.getStatus(), ex.getCode(), ex.getMessage());
    }

    @ExceptionHandler(JobNotCancellableException.class)
    public ResponseEntity<Map<String, Object>> handleNotCancellable(JobNotCancellableException ex) {
        return error(HttpStatus.CONFLICT, ex.getCode(), ex.getMessage());
    }

    private static ResponseEntity<Map<String, Object>> error(HttpStatus status, String code, String message) {
        Map<String, Object> body = Map.of("error", Map.of(
                "code", code,
                "message", message != null ? message : ""
        ));
        return ResponseEntity.status(status).body(body);
    }
}

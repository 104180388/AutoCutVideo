package com.autocut.job;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.UUID;

/**
 * REST API tra cứu, huỷ và thử lại công việc trong hàng đợi F09 ({@code /api/v1/jobs}).
 */
@RestController
@RequestMapping("/api/v1/jobs")
public class JobController {

    private final JobService jobService;

    public JobController(JobService jobService) {
        this.jobService = jobService;
    }

    @GetMapping("/{id}")
    public ResponseEntity<?> getJob(@PathVariable UUID id) {
        return jobService.findById(id)
                .<ResponseEntity<?>>map(job -> ResponseEntity.ok(toDto(job)))
                .orElseGet(() -> ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of(
                        "errorCode", "JOB_NOT_FOUND",
                        "error", "Không tìm thấy công việc: " + id
                )));
    }

    @PostMapping("/{id}/cancel")
    public ResponseEntity<?> cancelJob(@PathVariable UUID id) {
        try {
            JobEntity job = jobService.cancel(id);
            return ResponseEntity.ok(toDto(job));
        } catch (NoSuchElementException e) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of(
                    "errorCode", "JOB_NOT_FOUND",
                    "error", e.getMessage()
            ));
        } catch (IllegalStateException e) {
            return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of(
                    "errorCode", "JOB_NOT_CANCELLABLE",
                    "error", e.getMessage()
            ));
        }
    }

    @PostMapping("/{id}/retry")
    public ResponseEntity<?> retryJob(@PathVariable UUID id) {
        try {
            JobEntity job = jobService.retry(id);
            return ResponseEntity.ok(toDto(job));
        } catch (NoSuchElementException e) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of(
                    "errorCode", "JOB_NOT_FOUND",
                    "error", e.getMessage()
            ));
        } catch (IllegalStateException e) {
            return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of(
                    "errorCode", "JOB_NOT_RETRYABLE",
                    "error", e.getMessage()
            ));
        }
    }

    private static Map<String, Object> toDto(JobEntity job) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("id", job.getId());
        map.put("type", job.getType());
        map.put("status", job.getStatus());
        map.put("progress", job.getProgress());
        map.put("message", job.getMessage());
        map.put("attempts", job.getAttempts());
        map.put("maxAttempts", job.getMaxAttempts());
        map.put("videoId", job.getVideoId());
        map.put("createdAt", job.getCreatedAt());
        map.put("startedAt", job.getStartedAt());
        map.put("finishedAt", job.getFinishedAt());
        map.put("result", job.getResult());
        map.put("error", job.getErrorMessage());
        return map;
    }
}

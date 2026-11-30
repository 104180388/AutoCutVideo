package com.autocut.job;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.UUID;

class JobControllerTest {

    private JobService jobService;
    private JobController controller;

    @BeforeEach
    void setUp() {
        jobService = Mockito.mock(JobService.class);
        controller = new JobController(jobService);
    }

    @Test
    @DisplayName("GET /api/v1/jobs/{id} trả 404 khi job không tồn tại")
    void getJob_notFound_returns404() {
        UUID id = UUID.randomUUID();
        Mockito.when(jobService.findById(id)).thenReturn(Optional.empty());

        ResponseEntity<?> res = controller.getJob(id);
        Assertions.assertEquals(HttpStatus.NOT_FOUND, res.getStatusCode());
    }

    @Test
    @DisplayName("POST /api/v1/jobs/{id}/cancel trả 409 khi job đã kết thúc")
    void cancel_finishedJob_returns409() {
        UUID id = UUID.randomUUID();
        Mockito.when(jobService.cancel(id)).thenThrow(new IllegalStateException("Đã hoàn tất"));

        ResponseEntity<?> res = controller.cancelJob(id);
        Assertions.assertEquals(HttpStatus.CONFLICT, res.getStatusCode());
    }

    @Test
    @DisplayName("POST /api/v1/jobs/{id}/retry trả 200 khi thử lại thành công")
    void retry_failedJob_returns200() {
        UUID id = UUID.randomUUID();
        JobEntity job = new JobEntity(JobType.CUT, 1L, 10L, "{}");
        job.setId(id);
        job.setStatus(JobStatus.QUEUED);
        Mockito.when(jobService.retry(id)).thenReturn(job);

        ResponseEntity<?> res = controller.retryJob(id);
        Assertions.assertEquals(HttpStatus.OK, res.getStatusCode());
    }

    @Test
    @DisplayName("POST /api/v1/jobs/{id}/retry trả 404 khi job không tồn tại")
    void retry_notFound_returns404() {
        UUID id = UUID.randomUUID();
        Mockito.when(jobService.retry(id)).thenThrow(new NoSuchElementException("Không thấy"));

        ResponseEntity<?> res = controller.retryJob(id);
        Assertions.assertEquals(HttpStatus.NOT_FOUND, res.getStatusCode());
    }
}

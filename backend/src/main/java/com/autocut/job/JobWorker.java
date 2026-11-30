package com.autocut.job;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;

/**
 * Worker nền lấy job từ bảng {@code jobs} ({@code FOR UPDATE SKIP LOCKED}),
 * gửi heartbeat mỗi 15 giây và xử lý thử lại theo backoff 1–2–4–8 phút (tối đa 5 lần).
 */
@Component
public class JobWorker {

    private static final Logger log = LoggerFactory.getLogger(JobWorker.class);

    private final JobRepository jobRepository;
    private final Map<JobType, JobHandler> handlers = new EnumMap<>(JobType.class);
    private final Map<JobType, ExecutorService> executors = new EnumMap<>(JobType.class);
    private final Map<JobType, Semaphore> slotLimits = new EnumMap<>(JobType.class);
    private final ConcurrentHashMap<UUID, JobContext> activeContexts = new ConcurrentHashMap<>();
    private final String workerId;
    private final int perUserRunning;

    @Autowired
    public JobWorker(JobRepository jobRepository,
                     List<JobHandler> handlerList,
                     @Value("${autocut.jobs.worker-id:${HOSTNAME:local}-worker}") String workerId,
                     @Value("${autocut.jobs.concurrency.CUT:2}") int cutConcurrency,
                     @Value("${autocut.jobs.per-user-running:2}") int perUserRunning) {
        this.jobRepository = jobRepository;
        this.workerId = (workerId != null && !workerId.isBlank()) ? workerId : "local-worker";
        this.perUserRunning = Math.max(1, perUserRunning);

        if (handlerList != null) {
            for (JobHandler h : handlerList) {
                handlers.put(h.type(), h);
                int limit = h.type() == JobType.CUT ? Math.max(1, cutConcurrency) : 1;
                executors.put(h.type(), Executors.newFixedThreadPool(limit));
                slotLimits.put(h.type(), new Semaphore(limit));
            }
        }
    }

    @Scheduled(fixedDelay = 1000)
    public void pollAndDispatch() {
        for (JobType type : handlers.keySet()) {
            Semaphore slots = slotLimits.get(type);
            ExecutorService pool = executors.get(type);
            if (slots == null || pool == null) continue;

            while (slots.tryAcquire()) {
                Optional<JobEntity> picked;
                try {
                    picked = pickOneJob(type);
                } catch (Exception e) {
                    slots.release();
                    log.debug("Không thể lấy job từ DB ({}): {}", type, e.getMessage());
                    break;
                }

                if (picked.isEmpty()) {
                    slots.release();
                    break;
                }

                JobEntity job = picked.get();
                pool.submit(() -> {
                    try {
                        executeJob(job);
                    } finally {
                        slots.release();
                    }
                });
            }
        }
    }

    private Optional<JobEntity> pickOneJob(JobType type) {
        int updated = jobRepository.pickNextQueuedJobNative(
                type.name(), workerId, perUserRunning, Instant.now()
        );
        if (updated == 0) {
            return Optional.empty();
        }
        return jobRepository.findFirstByStatusAndLockedByOrderByLockedAtDesc(JobStatus.RUNNING, workerId);
    }

    /**
     * Máy chạy báo "tôi còn sống" mỗi 15 giây cho các job đang giữ.
     */
    @Scheduled(fixedDelay = 15000)
    public void sendHeartbeats() {
        if (activeContexts.isEmpty()) return;
        Instant now = Instant.now();
        for (Map.Entry<UUID, JobContext> entry : activeContexts.entrySet()) {
            JobContext ctx = entry.getValue();
            try {
                int updated = jobRepository.updateHeartbeat(ctx.getJobId(), workerId, ctx.getAttempt(), now);
                if (updated == 0) {
                    log.warn("[F09] Heartbeat cập nhật 0 dòng cho job {} (đã bị thu hồi hoặc huỷ) -> dừng tiến trình con",
                            ctx.getJobId());
                    ctx.destroyActiveProcess();
                }
            } catch (Exception e) {
                log.warn("[F09] Lỗi gửi heartbeat cho job {}: {}", ctx.getJobId(), e.getMessage());
            }
        }
    }

    void executeJob(JobEntity job) {
        JobHandler handler = handlers.get(job.getType());
        if (handler == null) {
            jobRepository.failJobWithFencing(
                    job.getId(), workerId, job.getAttempts(),
                    "NO_HANDLER", "Không tìm thấy handler cho loại job " + job.getType(), Instant.now()
            );
            return;
        }

        JobContext ctx = new JobContext(job, workerId, jobRepository);
        activeContexts.put(job.getId(), ctx);
        try {
            String resultJson = handler.handle(ctx);
            int updated = jobRepository.completeJobWithFencing(
                    job.getId(), workerId, job.getAttempts(),
                    resultJson != null ? resultJson : "{}", "Hoàn tất", Instant.now()
            );
            if (updated == 0) {
                log.warn("[F09] Fencing chặn ghi kết quả cho job {} (worker={}, attempt={})",
                        job.getId(), workerId, job.getAttempts());
            }
        } catch (RetryableJobException retryEx) {
            handleRetryableFailure(job, retryEx);
        } catch (Exception fatalEx) {
            log.error("[F09] Job {} lỗi vĩnh viễn ở lần {}: {}", job.getId(), job.getAttempts(), fatalEx.getMessage(), fatalEx);
            jobRepository.failJobWithFencing(
                    job.getId(), workerId, job.getAttempts(),
                    "JOB_FAILED", abbreviate(fatalEx.getMessage()), Instant.now()
            );
        } finally {
            activeContexts.remove(job.getId());
            ctx.destroyActiveProcess();
        }
    }

    private void handleRetryableFailure(JobEntity job, RetryableJobException ex) {
        short attempt = job.getAttempts();
        short maxAttempts = job.getMaxAttempts() != null ? job.getMaxAttempts() : JobService.DEFAULT_MAX_ATTEMPTS;
        String code = ex.getErrorCode() != null ? ex.getErrorCode() : "RETRYABLE_ERROR";
        Instant now = Instant.now();

        if (attempt >= maxAttempts) {
            log.error("[F09] Job {} đã thử {}/{} lần vẫn lỗi -> dừng và báo FAILED: {}",
                    job.getId(), attempt, maxAttempts, ex.getMessage());
            jobRepository.failJobWithFencing(
                    job.getId(), workerId, attempt, code, abbreviate(ex.getMessage()), now
            );
            return;
        }

        Duration delay = JobService.calculateBackoffDuration(attempt);
        Instant runAfter = now.plus(delay);
        log.warn("[F09] Job {} lỗi tạm thời ở lần {}/{} -> chờ {} phút rồi thử lại: {}",
                job.getId(), attempt, maxAttempts, delay.toMinutes(), ex.getMessage());
        jobRepository.requeueForRetryWithFencing(
                job.getId(), workerId, attempt, runAfter, code, abbreviate(ex.getMessage()), now
        );
    }

    void registerActiveContext(UUID jobId, JobContext ctx) {
        activeContexts.put(jobId, ctx);
    }

    void unregisterActiveContext(UUID jobId) {
        activeContexts.remove(jobId);
    }

    private static String abbreviate(String msg) {
        if (msg == null) return "Lỗi không xác định";
        return msg.length() <= 1000 ? msg : msg.substring(0, 1000);
    }
}

package com.autocut.job;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.Instant;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Nhịp tim của hàng đợi: mỗi giây hỏi DB xem có job nào chờ và còn slot không,
 * rồi giao cho handler chạy trên executor riêng của từng loại.
 *
 * <p>Worker chạy <b>tuần tự trong một luồng</b> khi lấy job, nên phép đếm
 * "chủ này đang có bao nhiêu job RUNNING" không bị tranh chấp khi chỉ có một
 * backend instance.
 *
 * <p><b>Cờ {@code autocut.jobs.enabled} (mặc định bật):</b> profile test đặt
 * {@code false} để worker KHÔNG chạy nền. Không có cờ này thì worker thật (poll
 * 1 giây/lần) tranh claim job với chính test: test vừa enqueue, worker nền lấy
 * mất trước khi test kịp {@code claimNext()} -> {@code Optional.empty()} ->
 * {@code NoSuchElementException} ngẫu nhiên tuỳ thời điểm. Đã tái hiện bằng probe:
 * job QUEUED thành FAILED sau 2 giây, {@code claimNext} của test trả rỗng.
 */
@Component
@ConditionalOnProperty(name = "autocut.jobs.enabled", havingValue = "true", matchIfMissing = true)
public class JobWorker {

    private static final Logger log = LoggerFactory.getLogger(JobWorker.class);

    /** Giữ tiến trình con để dừng khi người dùng huỷ. */
    private final Map<UUID, JobContext> running = new java.util.concurrent.ConcurrentHashMap<>();

    private final JobQueue queue;
    private final JobRepository repository;
    private final QuotaService quotaService;
    private final Map<JobType, JobHandler> handlers = new EnumMap<>(JobType.class);
    private final Map<JobType, ExecutorService> executors = new EnumMap<>(JobType.class);

    private final String workerId;
    private final int perUserRunning;

    public JobWorker(JobQueue queue,
                     JobRepository repository,
                     QuotaService quotaService,
                     List<JobHandler> handlerList,
                     @Value("${autocut.jobs.worker-id:local}") String workerId,
                     @Value("${autocut.jobs.per-user-running:2}") int perUserRunning,
                     @Value("${autocut.jobs.concurrency.CUT:2}") int cutConcurrency,
                     @Value("${autocut.jobs.concurrency.TRANSCRIBE:1}") int transcribeConcurrency,
                     @Value("${autocut.jobs.concurrency.ANALYZE:2}") int analyzeConcurrency) {
        this.queue = queue;
        this.repository = repository;
        this.quotaService = quotaService;
        this.workerId = workerId;
        this.perUserRunning = perUserRunning;

        for (JobHandler h : handlerList) {
            handlers.put(h.type(), h);
        }

        // Chỉ mở pool cho loại có handler — tránh tốn luồng vô ích.
        putIfHandled(JobType.CUT, cutConcurrency);
        putIfHandled(JobType.TRANSCRIBE, transcribeConcurrency);
        putIfHandled(JobType.ANALYZE, analyzeConcurrency);

        log.info("JobWorker '{}' sẵn sàng. Handler: {}, per-user-running={}",
                workerId, handlers.keySet(), perUserRunning);
    }

    private void putIfHandled(JobType type, int limit) {
        if (handlers.containsKey(type)) {
            executors.put(type, Executors.newFixedThreadPool(Math.max(1, limit), named(type)));
        }
    }

    private static java.util.concurrent.ThreadFactory named(JobType type) {
        AtomicInteger n = new AtomicInteger();
        return r -> {
            Thread t = new Thread(r, "job-" + type.name().toLowerCase() + "-" + n.incrementAndGet());
            t.setDaemon(true);
            return t;
        };
    }

    /**
     * Gia hạn heartbeat cho mọi job đang chạy.
     *
     * <p>Bắt buộc phải có: {@link JobReaper} coi job RUNNING có heartbeat cũ hơn
     * {@code autocut.jobs.heartbeat-stale-seconds} (mặc định 120s) là mồ côi và
     * thu hồi. Không có nhịp này thì mọi job dài hơn 2 phút đều bị cướp giữa
     * chừng, dù worker hoàn toàn khoẻ.
     *
     * <p>Chu kỳ {@code fixedDelay} chứ không phải {@code fixedRate}: nếu DB chậm
     * thì lần sau chạy cách lần trước một khoảng, không dồn hàng đợi.
     */
    @Scheduled(fixedDelayString = "${autocut.jobs.heartbeat-interval-ms:30000}")
    public void renewHeartbeats() {
        for (JobContext ctx : running.values()) {
            try {
                int updated = queue.heartbeat(ctx.getJobId(), workerId, ctx.getAttempt());
                if (updated == 0) {
                    // Job đã bị reaper thu hồi hoặc bị huỷ — dừng tiến trình con
                    // để không đốt CPU cho kết quả sẽ bị vứt.
                    log.warn("Job {} không còn thuộc worker này — dừng tiến trình con", ctx.getJobId());
                    ctx.requestCancel();
                    abort(ctx);
                }
            } catch (Exception ex) {
                log.warn("Không gia hạn được heartbeat cho job {}: {}", ctx.getJobId(), ex.getMessage());
            }
        }
    }

    /** Nhịp lấy job: 1 giây/lần theo FR-2 và yêu cầu độ trễ ≤ 3 giây. */
    @Scheduled(fixedDelay = 1000)
    public void poll() {
        for (Map.Entry<JobType, ExecutorService> entry : executors.entrySet()) {
            JobType type = entry.getKey();
            if (!hasFreeSlot(type)) {
                continue;
            }
            try {
                queue.claimNext(type, workerId, perUserRunning)
                        .ifPresent(job -> submit(type, job));
            } catch (Exception ex) {
                log.warn("Lỗi khi lấy job loại {}: {}", type, ex.getMessage());
            }
        }
    }

    private boolean hasFreeSlot(JobType type) {
        long busy = running.values().stream().filter(c -> c.getType() == type).count();
        int limit = concurrencyOf(type);
        return busy < limit;
    }

    private int concurrencyOf(JobType type) {
        ExecutorService pool = executors.get(type);
        if (pool instanceof java.util.concurrent.ThreadPoolExecutor tpe) {
            return tpe.getCorePoolSize();
        }
        return 1;
    }

    private void submit(JobType type, JobEntity job) {
        JobContext ctx = new JobContext(job.getId(), job.getVideoId(), workerId, job.getAttempts(),
                type, job.getPayload(), this::writeProgress);
        running.put(job.getId(), ctx);
        executors.get(type).submit(() -> run(ctx));
    }

    private void writeProgress(JobContext ctx, int percent, String message) {
        int updated = queue.updateProgress(ctx.getJobId(), workerId, ctx.getAttempt(), percent, message);
        if (updated == 0) {
            log.warn("Job {} đã bị thu hồi hoặc huỷ — dừng handler", ctx.getJobId());
            ctx.requestCancel();
            ctx.destroyProcesses();
            return;
        }
        // JobService.cancel chỉ set cancel_requested = true mà KHÔNG đổi status,
        // nên updateProgress vẫn trả 1 và worker không có tín hiệu nào khác.
        // Phải đọc riêng cột này thì handler mới biết người dùng đã bấm huỷ.
        if (queue.isCancelRequested(ctx.getJobId(), workerId, ctx.getAttempt())) {
            log.info("Job {} nhận yêu cầu huỷ từ DB — dừng handler", ctx.getJobId());
            ctx.requestCancel();
            ctx.destroyProcesses();
        }
    }

    /**
     * Chạy handler và ghi kết quả có fencing. Mọi lỗi đều quy về một trong
     * hai nhánh: thử lại được (về QUEUED với backoff) hoặc thất bại hẳn.
     */
    private void run(JobContext ctx) {
        UUID id = ctx.getJobId();
        JobHandler handler = handlers.get(ctx.getType());
        try {
            if (handler == null) {
                throw new IllegalStateException("Không có handler cho loại " + ctx.getType());
            }
            String result = handler.handle(ctx);

            // Handler dừng vì người dùng bấm huỷ: phải ghi CANCELLED và TRẢ LẠI
            // hạn mức. Trước đây nhánh này rơi vào COMPLETED, tức là chốt chỗ
            // hạn mức như một lần chạy thành công trong khi chẳng có gì xong.
            if (ctx.isCancelRequested()) {
                int written = queue.finishCancelled(id, workerId, ctx.getAttempt(), result,
                        "Đã huỷ theo yêu cầu của người dùng");
                if (written == 0) {
                    log.warn("Job {} đã bị worker khác tiếp quản — bỏ kết quả huỷ", id);
                } else {
                    quotaService.release(id);
                    log.info("Job {} đã huỷ", id);
                }
                return;
            }

            int written = queue.finishJob(id, workerId, ctx.getAttempt(),
                    JobStatus.COMPLETED, result, null, null);
            if (written == 0) {
                log.warn("Job {} đã bị worker khác tiếp quản — bỏ kết quả của lần chạy này", id);
            } else {
                // FR-9b: fencing thắng thì mới chốt chỗ hạn mức. Worker cũ ghi
                // trượt (written == 0) không được commit hộ lần chạy mới.
                quotaService.commit(id);
                log.info("Job {} xong", id);
            }
        } catch (RetryableJobException ex) {
            handleRetryable(id, ctx, ex.getCode(), ex.getMessage());
        } catch (Exception ex) {
            String code = ex.getClass().getSimpleName();
            int written = queue.finishJob(id, workerId, ctx.getAttempt(),
                    JobStatus.FAILED, null, code, ex.getMessage());
            log.error("Job {} lỗi không thử lại được: {}", id, ex.getMessage());
            if (written == 0) {
                log.warn("Job {} đã bị tiếp quản, không ghi lỗi", id);
            } else {
                quotaService.release(id);
            }
        } finally {
            running.remove(id);
            ctx.destroyProcesses();
        }
    }

    private void handleRetryable(UUID id, JobContext ctx, String code, String message) {
        JobEntity job = repository.findById(id).orElse(null);
        if (job == null) {
            return;
        }
        int attempts = ctx.getAttempt();
        if (attempts >= job.getMaxAttempts()) {
            int written = queue.finishJob(id, workerId, attempts,
                    JobStatus.FAILED, null, code, message);
            log.warn("Job {} hết {} lượt thử, đánh dấu FAILED ({})", id, attempts, code);
            if (written == 0) {
                log.warn("Job {} đã bị tiếp quản, không ghi lỗi", id);
            } else {
                // Phải trả lại chỗ hạn mức, giống nhánh catch(Exception). Thiếu
                // lời gọi này thì job hỏng hẳn vẫn ăn phút hạn mức của người dùng.
                quotaService.release(id);
            }
            return;
        }

        // Backoff 30s * 2^(attempts-1): 30s, 60s, 120s...
        long delaySeconds = 30L * (1L << Math.max(0, attempts - 1));
        Instant runAfter = Instant.now().plus(Duration.ofSeconds(delaySeconds));

        // Phải ghi có điều kiện (fencing), không đọc-rồi-ghi: worker cũ có thể đã
        // bị reaper thu hồi và job đã sang worker khác. Ghi mù sẽ kéo job của
        // worker mới về QUEUED, xoá locked_by, làm hỏng cả hai lượt chạy.
        int written = queue.requeueForRetry(id, workerId, attempts, runAfter, code, message);
        if (written == 0) {
            log.warn("Job {} đã bị tiếp quản — không đưa về hàng đợi hộ", id);
            return;
        }
        log.info("Job {} lỗi tạm thời ({}), thử lại sau {}s", id, code, delaySeconds);
    }

    /** Cho reaper hoặc API huỷ gọi: dừng tiến trình con của job đang chạy. */
    public void abort(JobContext ctx) {
        if (ctx != null) {
            ctx.destroyProcesses();
        }
    }

    public JobContext contextOf(UUID id) {
        return running.get(id);
    }
}

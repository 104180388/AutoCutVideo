package com.autocut.job;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Tạo, đọc, huỷ, thử lại job. Không chứa logic chạy job — phần đó ở {@link JobWorker}.
 *
 * <p>Mọi thao tác đều kiểm quyền theo AD-1/AD-2: không xem được thì trả 404
 * (không để lộ job có tồn tại), xem được nhưng không thao tác được thì 403.
 * Ở bản này chưa có {@code AccessService} nên quyền dựa trên chủ job + role ADMIN.
 */
@Service
public class JobService {

    private static final Logger log = LoggerFactory.getLogger(JobService.class);

    private final JobRepository repository;
    private final JobQueue queue;
    private final QuotaService quotaService;

    public JobService(JobRepository repository, JobQueue queue, QuotaService quotaService) {
        this.repository = repository;
        this.queue = queue;
        this.quotaService = quotaService;
    }

    /** Tạo job ở trạng thái QUEUED và trả về ngay để client theo dõi. */
    @Transactional
    public JobEntity enqueue(JobType type, Long ownerId, Long videoId, String payload, int estimatedMinutes) {
        // FR-9b: giữ chỗ hạn mức TRONG CÙNG transaction với INSERT job. Ném
        // QuotaExceededException ở đây thì cả hai cùng rollback, không sinh job
        // mồ côi đã ăn hạn mức.
        quotaService.reserveForJob(ownerId, type, estimatedMinutes);

        JobEntity job = new JobEntity();
        job.setType(type);
        job.setStatus(JobStatus.QUEUED);
        job.setOwnerId(ownerId);
        job.setVideoId(videoId);
        job.setPayload(payload == null ? "{}" : payload);
        job.setRunAfter(nowForDb());

        JobEntity saved = repository.save(job);
        log.info("Đã tạo job {} loại {} cho chủ {} (ước tính {} phút)",
                saved.getId(), type, ownerId, estimatedMinutes);
        return saved;
    }

    /** Đọc job kèm kiểm quyền xem. */
    public JobEntity getForViewer(UUID id, Long viewerId, boolean isAdmin) {
        JobEntity job = repository.findById(id)
                .orElseThrow(() -> notFound(id));
        if (!isAdmin && job.getOwnerId() != null && !job.getOwnerId().equals(viewerId)) {
            throw notFound(id);
        }
        return job;
    }

    /** Danh sách job của một chủ. Admin truyền {@code ownerId = null} để xem tất cả. */
    public List<JobEntity> list(Long ownerId, JobType type, JobStatus status, int page, int size) {
        return repository.search(ownerId, type, status, PageRequest.of(Math.max(0, page), Math.max(1, size)));
    }

    /**
     * Huỷ job. Job đang chờ thì chuyển CANCELLED ngay; job đang chạy thì chỉ
     * đặt cờ để handler tự dừng ở bước kế tiếp (giữa hai clip).
     */
    @Transactional
    public JobEntity cancel(UUID id, Long actorId, boolean isAdmin) {
        JobEntity job = repository.findById(id).orElseThrow(() -> notFound(id));
        requireAction(job, actorId, isAdmin);

        if (job.getStatus().isTerminal()) {
            throw new JobNotCancellableException("JOB_NOT_CANCELLABLE",
                    "Tác vụ đã kết thúc nên không huỷ được nữa.");
        }
        if (job.getStatus() == JobStatus.RUNNING) {
            job.setCancelRequested(true);
            log.info("Đã yêu cầu huỷ job {} đang chạy", id);
            return repository.save(job);
        }
        job.setStatus(JobStatus.CANCELLED);
        job.setCancelRequested(true);
        job.setFinishedAt(Instant.now());
        log.info("Đã huỷ job {} đang chờ", id);
        return repository.save(job);
    }

    /** Chạy lại job đã FAILED: xoá lỗi, đặt attempts về 0. */
    @Transactional
    public JobEntity retry(UUID id, Long actorId) {
        JobEntity job = repository.findById(id).orElseThrow(() -> notFound(id));
        requireAction(job, actorId, false);

        if (job.getStatus() != JobStatus.FAILED) {
            throw new JobNotCancellableException("JOB_NOT_RETRYABLE",
                    "Chỉ thử lại được tác vụ đang ở trạng thái lỗi.");
        }
        job.setStatus(JobStatus.QUEUED);
        job.setAttempts((short) 0);
        job.setProgress((short) 0);
        job.setErrorCode(null);
        job.setErrorMessage(null);
        job.setFinishedAt(null);
        job.setLockedBy(null);
        job.setCancelRequested(false);
        job.setRunAfter(nowForDb());
        log.info("Đã đưa job {} về hàng đợi để chạy lại", id);
        return repository.save(job);
    }

    /**
     * {@code Instant.now()} có tới nano giây; cột {@code TIMESTAMP WITH TIME ZONE}
     * chỉ giữ micro giây và <b>làm tròn</b>. Nếu phần lẻ nano bị làm tròn LÊN thì giá
     * trị đọc lại từ DB lớn hơn thời điểm gọi — job vừa tạo mang {@code run_after}
     * trong tương lai ~1 micro giây, và {@code claimNext()} (điều kiện
     * {@code run_after <= :now}) trả rỗng ngay sau khi tạo. Lỗi chỉ hiện ~50% số lần
     * nên rất dễ bị nhầm là test chập chờn.
     *
     * <p>Cắt xuống micro giây trước khi lưu để giá trị trong DB không bao giờ vượt
     * quá thời điểm tạo.
     */
    private static Instant nowForDb() {
        Instant now = Instant.now();
        return now.truncatedTo(java.time.temporal.ChronoUnit.MICROS);
    }

    /** Reaper gọi: job mồ côi về hàng đợi, không tăng attempts. */
    @Transactional
    public void requeueOrphaned(UUID id) {
        queue.requeueOrphaned(id);
    }

    private void requireAction(JobEntity job, Long actorId, boolean isAdmin) {
        if (!isAdmin && job.getOwnerId() != null && !job.getOwnerId().equals(actorId)) {
            throw new AuthJobException("FORBIDDEN_ACTION",
                    "Bạn không có quyền thao tác trên tác vụ này.");
        }
    }

    private static AuthJobException notFound(UUID id) {
        return new AuthJobException("JOB_NOT_FOUND", "Không tìm thấy tác vụ " + id + ".");
    }

    /** Lỗi nghiệp vụ mang mã và HTTP status, để controller trả đúng. */
    public static class AuthJobException extends RuntimeException {
        private final HttpStatus status;
        private final String code;

        public AuthJobException(String code, String message) {
            this(code.equals("JOB_NOT_FOUND") ? HttpStatus.NOT_FOUND : HttpStatus.FORBIDDEN, code, message);
        }

        public AuthJobException(HttpStatus status, String code, String message) {
            super(message);
            this.status = status;
            this.code = code;
        }

        public HttpStatus getStatus() { return status; }
        public String getCode() { return code; }
    }
}

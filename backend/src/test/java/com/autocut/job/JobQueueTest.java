package com.autocut.job;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

import com.autocut.entity.UserEntity;
import com.autocut.repository.UserRepository;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * F09 — kiểm tra phần dễ sai nhất: chỉ một worker được lấy một job, và
 * worker cũ không ghi đè được kết quả sau khi bị reaper thu hồi.
 *
 * <p>Chạy trên H2 ở chế độ PostgreSQL. H2 không có {@code FOR UPDATE SKIP LOCKED}
 * nên {@link JobQueue} tự bỏ mệnh đề đó; phần còn lại của câu lệnh vẫn nguyên tử
 * nên vẫn kiểm chứng được "một job chỉ thuộc một worker" mà không cần Docker.
 */
@SpringBootTest
@ActiveProfiles("test")
class JobQueueTest {

    @Autowired
    private JobRepository repository;

    @Autowired
    private JobQueue queue;

    @Autowired
    private JobService jobService;

    @Autowired
    private UserRepository userRepository;

    /** F02: can don video truoc users — xem chu thich trong clean(). */
    @Autowired
    private com.autocut.repository.VideoRepository videoRepository;

    @Autowired
    private com.autocut.auth.VideoAccessRepository videoAccessRepository;

    /** jobs.owner_id có khoá ngoại tới users, nên phải có user thật. */
    private Long owner1;
    private Long owner2;

    @BeforeEach
    void clean() {
        // Từ F02, videos.owner_id trỏ tới users nên xoá users khi còn video sẽ bị
        // khoá ngoại chặn. H2 dùng chung giữa các @SpringBootTest, video của test
        // khác còn sót lại là đủ để bài này đỏ.
        videoAccessRepository.deleteAll();
        videoRepository.deleteAll();
        repository.deleteAll();
        userRepository.deleteAll();
        owner1 = userRepository.save(new UserEntity("job-owner1@test.local", "x", "Chủ 1", "INSTRUCTOR")).getId();
        owner2 = userRepository.save(new UserEntity("job-owner2@test.local", "x", "Chủ 2", "INSTRUCTOR")).getId();
    }

    private JobEntity enqueue(JobType type, Long ownerId) {
        return jobService.enqueue(type, ownerId, null, "{\"k\":1}", 1);
    }

    private JobEntity claim(JobType type, String worker, int perUser) {
        return queue.claimNext(type, worker, perUser).orElseThrow();
    }

    private JobEntity reload(JobEntity job) {
        return repository.findById(job.getId()).orElseThrow();
    }

    @Test
    @DisplayName("Job tạo ra ở trạng thái QUEUED, attempts = 0, chưa bị khoá")
    void enqueue_persistsQueuedJob() {
        JobEntity job = enqueue(JobType.CUT, owner1);

        assertNotNull(job.getId(), "Phải có id ngay khi enqueue để trả về client");
        assertEquals(JobStatus.QUEUED, job.getStatus());
        assertEquals(0, job.getAttempts().intValue(), "Job mới chưa chạy lần nào");
        assertNull(job.getLockedBy());
        assertEquals(JobType.CUT, job.getType());
        assertEquals(owner1, job.getOwnerId());
        assertEquals(0, job.getProgress().intValue());
    }

    @Test
    @DisplayName("Worker lấy được job: chuyển RUNNING, ghi lockedBy, tăng attempts đúng 1")
    void claimJob_marksRunning_andIncrementsAttemptsOnce() {
        JobEntity job = enqueue(JobType.CUT, owner1);

        JobEntity claimed = claim(JobType.CUT, "worker-A", 2);

        assertEquals(job.getId(), claimed.getId());
        assertEquals(JobStatus.RUNNING, claimed.getStatus());
        assertEquals("worker-A", claimed.getLockedBy());
        assertEquals(1, claimed.getAttempts().intValue(), "attempts chỉ được tăng ở chỗ lấy job");
        assertNotNull(claimed.getStartedAt());
        assertNotNull(claimed.getHeartbeatAt());
    }

    @Test
    @DisplayName("Hai worker không bao giờ nhận cùng một job")
    void claimJob_twice_secondGetsNothing() {
        enqueue(JobType.CUT, owner1);

        var first = queue.claimNext(JobType.CUT, "worker-A", 2);
        var second = queue.claimNext(JobType.CUT, "worker-B", 2);

        assertTrue(first.isPresent(), "Worker đầu phải lấy được");
        assertTrue(second.isEmpty(), "Job đã bị worker đầu giữ, worker sau phải trượt");
    }

    @Test
    @DisplayName("Job chưa tới run_after thì chưa được lấy (backoff)")
    void claimJob_respectsRunAfter() {
        JobEntity job = enqueue(JobType.CUT, owner1);
        job.setRunAfter(Instant.now().plus(Duration.ofMinutes(5)));
        repository.save(job);

        assertTrue(queue.claimNext(JobType.CUT, "worker-A", 2).isEmpty(),
                "Job đang chờ backoff không được lấy sớm");
    }

    @Test
    @DisplayName("Lấy job theo loại: TRANSCRIBE không lấy nhầm job CUT")
    void claimJob_filtersByType() {
        enqueue(JobType.CUT, owner1);

        assertTrue(queue.claimNext(JobType.TRANSCRIBE, "w", 2).isEmpty());
        assertTrue(queue.claimNext(JobType.CUT, "w", 2).isPresent());
    }

    @Test
    @DisplayName("Ưu tiên cao chạy trước, cùng mức thì job cũ trước")
    void claimJob_ordersByPriorityThenCreatedAt() {
        JobEntity low = enqueue(JobType.CUT, owner1);
        JobEntity high = enqueue(JobType.CUT, owner1);
        high.setPriority((short) 10);
        repository.save(high);

        JobEntity first = claim(JobType.CUT, "w", 5);
        JobEntity second = claim(JobType.CUT, "w", 5);

        assertEquals(high.getId(), first.getId(), "Ưu tiên 10 phải chạy trước ưu tiên 0");
        assertEquals(low.getId(), second.getId());
    }

    @Test
    @DisplayName("Giới hạn theo user: chủ đã có 2 job RUNNING thì job thứ 3 bị bỏ qua")
    void claimJob_skipsOwnerAtPerUserLimit() {
        Long busy = owner1;
        Long free = owner2;
        enqueue(JobType.CUT, busy);
        enqueue(JobType.CUT, busy);
        JobEntity backlog = enqueue(JobType.CUT, busy);
        JobEntity other = enqueue(JobType.CUT, free);

        // busy đã chạm trần 2 job RUNNING
        claim(JobType.CUT, "w", 2);
        claim(JobType.CUT, "w", 2);

        // Job kế tiếp phải là của user rảnh, không phải job thứ 3 của busy
        JobEntity third = claim(JobType.CUT, "w", 2);
        assertEquals(other.getId(), third.getId(),
                "User đã đủ 2 job RUNNING thì phải nhường cho người khác");
        assertEquals(JobStatus.QUEUED, reload(backlog).getStatus());
    }

    @Test
    @DisplayName("Fencing: worker cũ ghi kết quả thì 0 dòng, kết quả của worker mới được giữ")
    void finishJob_staleWorkerCannotOverwriteResult() {
        JobEntity job = enqueue(JobType.CUT, owner1);

        // Worker A lấy job ở attempt 1
        JobEntity a = claim(JobType.CUT, "worker-A", 2);
        int attemptA = a.getAttempts().intValue();
        assertEquals(1, attemptA);

        // Reaper thu hồi: về QUEUED, KHÔNG tăng attempts
        jobService.requeueOrphaned(job.getId());
        JobEntity afterReap = reload(job);
        assertEquals(JobStatus.QUEUED, afterReap.getStatus());
        assertEquals(attemptA, afterReap.getAttempts().intValue(), "Reaper không được tăng attempts");

        // Worker B lấy lại, attempts = 2
        JobEntity b = claim(JobType.CUT, "worker-B", 2);
        assertEquals("worker-B", b.getLockedBy());
        assertEquals(2, b.getAttempts().intValue());

        // Worker A tỉnh dậy, tưởng mình vẫn giữ job -> phải ghi 0 dòng
        int writtenByA = queue.finishJob(job.getId(), "worker-A", attemptA,
                JobStatus.COMPLETED, "{\"by\":\"A\"}", null, null);
        assertEquals(0, writtenByA, "Worker cũ không được ghi kết quả");

        // Worker B ghi kết quả thật
        int writtenByB = queue.finishJob(job.getId(), "worker-B", b.getAttempts().intValue(),
                JobStatus.COMPLETED, "{\"by\":\"B\"}", null, null);
        assertEquals(1, writtenByB);

        JobEntity done = reload(job);
        assertEquals(JobStatus.COMPLETED, done.getStatus());
        assertEquals("{\"by\":\"B\"}", done.getResult(), "Kết quả phải là của worker mới");
        assertEquals(100, done.getProgress().intValue());
        assertNull(done.getLockedBy(), "Job kết thúc phải nhả khoá");
    }

    @Test
    @DisplayName("Heartbeat cũng có fencing: worker bị thu hồi không gia hạn được")
    void heartbeat_staleWorkerCannotExtend() {
        enqueue(JobType.CUT, owner1);
        JobEntity a = claim(JobType.CUT, "worker-A", 2);
        int attemptA = a.getAttempts().intValue();

        assertEquals(1, queue.heartbeat(a.getId(), "worker-A", attemptA));
        assertEquals(0, queue.heartbeat(a.getId(), "worker-B", attemptA),
                "Worker không giữ job thì không được gia hạn heartbeat");
    }

    @Test
    @DisplayName("Tiến độ ghi theo fencing; job kết thúc rồi thì không ghi được nữa")
    void updateProgress_ignoredAfterJobFinished() {
        enqueue(JobType.CUT, owner1);
        JobEntity a = claim(JobType.CUT, "w", 2);
        int attempt = a.getAttempts().intValue();

        assertEquals(1, queue.updateProgress(a.getId(), "w", attempt, 40, "đang cắt"));
        assertEquals(40, reload(a).getProgress().intValue());

        queue.finishJob(a.getId(), "w", attempt, JobStatus.COMPLETED, "{}", null, null);

        assertEquals(0, queue.updateProgress(a.getId(), "w", attempt, 90, "muộn"),
                "Job đã xong thì không nhận tiến độ nữa");
    }

    @Test
    @DisplayName("Huỷ job đang chờ: CANCELLED ngay, huỷ job đã xong thì báo lỗi")
    void cancel_queuedImmediately_finishedThrows() {
        JobEntity queued = enqueue(JobType.CUT, owner1);
        JobEntity cancelled = jobService.cancel(queued.getId(), owner1, false);
        assertEquals(JobStatus.CANCELLED, cancelled.getStatus());
        assertNotNull(cancelled.getFinishedAt());

        JobEntity done = enqueue(JobType.CUT, owner1);
        claim(JobType.CUT, "w", 2);
        queue.finishJob(done.getId(), "w", 1, JobStatus.COMPLETED, "{}", null, null);

        assertThrows(JobNotCancellableException.class,
                () -> jobService.cancel(done.getId(), owner1, false));
    }

    @Test
    @DisplayName("Huỷ job đang chạy: chỉ đặt cờ, handler tự dừng ở bước kế tiếp")
    void cancel_runningJob_setsFlagOnly() {
        JobEntity job = enqueue(JobType.CUT, owner1);
        claim(JobType.CUT, "w", 2);

        JobEntity after = jobService.cancel(job.getId(), owner1, false);

        assertEquals(JobStatus.RUNNING, after.getStatus(), "Job đang chạy chưa dừng ngay");
        assertTrue(after.getCancelRequested(), "Phải đặt cờ để handler thấy");
    }

    @Test
    @DisplayName("Thử lại job FAILED: về QUEUED, attempts về 0")
    void retry_failedJob_resetsAttempts() {
        JobEntity job = enqueue(JobType.CUT, owner1);
        claim(JobType.CUT, "w", 2);
        queue.finishJob(job.getId(), "w", 1, JobStatus.FAILED, null, "SRC", "lỗi");

        JobEntity retried = jobService.retry(job.getId(), owner1);

        assertEquals(JobStatus.QUEUED, retried.getStatus());
        assertEquals(0, retried.getAttempts().intValue());
        assertNull(retried.getErrorCode());
        assertNull(retried.getFinishedAt());
    }

    @Test
    @DisplayName("Danh sách job lọc theo trạng thái và loại")
    void list_filtersByStatusAndType() {
        enqueue(JobType.CUT, owner1);
        enqueue(JobType.TRANSCRIBE, owner1);

        List<JobEntity> cuts = jobService.list(owner1, JobType.CUT, null, 0, 20);
        assertEquals(1, cuts.size());
        assertEquals(JobType.CUT, cuts.get(0).getType());
    }

    @Test
    @DisplayName("Người khác không xem được job: trả 404 chứ không phải 403")
    void getForViewer_otherUser_gets404() {
        JobEntity job = enqueue(JobType.CUT, owner1);

        var ex = assertThrows(JobService.AuthJobException.class,
                () -> jobService.getForViewer(job.getId(), owner2, false));
        assertEquals("JOB_NOT_FOUND", ex.getCode(), "Không được để lộ job có tồn tại");

        // Admin xem được
        assertNotNull(jobService.getForViewer(job.getId(), owner2, true));
    }

    @Test
    @DisplayName("Reaper: job mồ côi quá trần attempts thì FAILED / WORKER_LOST")
    void requeueOrphaned_atMaxAttempts_marksWorkerLost() {
        JobEntity job = enqueue(JobType.CUT, owner1);
        job.setMaxAttempts((short) 1);
        repository.save(job);

        // Lấy job -> attempts = 1 = trần
        JobEntity claimed = claim(JobType.CUT, "w", 2);
        assertEquals(1, claimed.getAttempts().intValue());

        jobService.requeueOrphaned(job.getId());

        JobEntity after = reload(job);
        assertEquals(JobStatus.FAILED, after.getStatus());
        assertEquals("WORKER_LOST", after.getErrorCode());
    }

    @Test
    @DisplayName("Job đã CANCELLED không bị reaper đụng tới")
    void requeueOrphaned_cancelledJobUntouched() {
        JobEntity job = enqueue(JobType.CUT, owner1);
        jobService.cancel(job.getId(), owner1, false);

        jobService.requeueOrphaned(job.getId());

        assertEquals(JobStatus.CANCELLED, reload(job).getStatus());
    }
}

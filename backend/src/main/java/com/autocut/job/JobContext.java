package com.autocut.job;

import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Ngữ cảnh thực thi được truyền cho {@link JobHandler} để báo tiến độ,
 * kiểm tra cờ huỷ và quản lý tiến trình con (F09).
 */
public class JobContext {

    private final JobEntity job;
    private final String workerId;
    private final JobRepository jobRepository;
    private final AtomicLong lastProgressWriteMs = new AtomicLong(0);
    private final AtomicReference<Process> activeProcess = new AtomicReference<>();

    public JobContext(JobEntity job, String workerId, JobRepository jobRepository) {
        this.job = job;
        this.workerId = workerId;
        this.jobRepository = jobRepository;
    }

    public UUID getJobId() {
        return job.getId();
    }

    public String getPayload() {
        return job.getPayload();
    }

    public short getAttempt() {
        return job.getAttempts();
    }

    public String getWorkerId() {
        return workerId;
    }

    /**
     * Cập nhật tiến độ (0-100) kèm thông điệp, giới hạn tối đa 1 lần/giây trừ khi đạt 100%.
     */
    public void updateProgress(int progress, String message) {
        int clamped = Math.max(0, Math.min(100, progress));
        long nowMs = System.currentTimeMillis();
        long prev = lastProgressWriteMs.get();
        if (clamped < 100 && (nowMs - prev) < 1000L) {
            return;
        }
        if (lastProgressWriteMs.compareAndSet(prev, nowMs) || clamped == 100) {
            jobRepository.updateProgressWithFencing(
                    job.getId(), workerId, job.getAttempts(), (short) clamped, message, Instant.now()
            );
        }
    }

    public boolean isCancelRequested() {
        return jobRepository.findById(job.getId())
                .map(j -> Boolean.TRUE.equals(j.getCancelRequested()) || j.getStatus() == JobStatus.CANCELLED)
                .orElse(true);
    }

    public void registerProcess(Process process) {
        activeProcess.set(process);
    }

    public void destroyActiveProcess() {
        Process p = activeProcess.getAndSet(null);
        if (p != null && p.isAlive()) {
            p.descendants().forEach(ProcessHandle::destroyForcibly);
            p.destroyForcibly();
        }
    }
}

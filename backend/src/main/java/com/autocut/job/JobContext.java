package com.autocut.job;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Bối cảnh một lần chạy job: handler dùng để báo tiến độ, kiểm cờ huỷ và
 * đăng ký tiến trình con (để huỷ được ffmpeg/Python đang chạy).
 *
 * <p>Handler không bao giờ tự ghi DB — mọi lệnh ghi đi qua {@link JobWorker}
 * để fencing (workerId + attempts) được áp ở một chỗ duy nhất.
 */
public class JobContext {

    private final UUID jobId;
    private final Long videoId;
    private final String workerId;
    private final int attempt;
    private final JobType type;
    private final String payload;

    private final List<Process> processes = java.util.Collections.synchronizedList(new ArrayList<>());
    private volatile boolean cancelRequested;
    private volatile int lastPercent = -1;
    private volatile long lastWriteAt;
    private volatile String lastMessage;

    /** Ghi tiến độ, tối đa 1 lần/giây để không dội DB (FR-3). */
    private final ProgressSink sink;

    /** Đầu ra ghi tiến độ — do worker cung cấp. */
    public interface ProgressSink {
        void write(JobContext ctx, int percent, String message);
    }

    public JobContext(UUID jobId, Long videoId, String workerId, int attempt, JobType type,
                      String payload, ProgressSink sink) {
        this.jobId = jobId;
        this.videoId = videoId;
        this.workerId = workerId;
        this.attempt = attempt;
        this.type = type;
        this.payload = payload;
        this.sink = sink;
    }

    public UUID getJobId() { return jobId; }

    /** Video mà job này thao tác; {@code null} với job không gắn video. */
    public Long getVideoId() { return videoId; }
    public String getWorkerId() { return workerId; }
    public int getAttempt() { return attempt; }
    public JobType getType() { return type; }
    public String getPayload() { return payload; }

    /**
     * Cập nhật tiến độ. Tự lọc theo giây để không ghi quá dày, và không bao
     * giờ lùi (AC-2: percent không được giảm).
     */
    public void updateProgress(int percent, String message) {
        int clamped = Math.max(0, Math.min(100, percent));
        if (clamped < lastPercent) {
            return;
        }
        long now = System.currentTimeMillis();
        boolean sameMessage = message != null && message.equals(lastMessage);
        if (lastPercent >= 0 && now - lastWriteAt < 1000 && clamped == lastPercent && sameMessage) {
            return;
        }
        lastPercent = clamped;
        lastWriteAt = now;
        lastMessage = message;
        if (sink != null) {
            sink.write(this, clamped, message);
        }
    }

    /** Đặt cờ khi người dùng bấm huỷ; handler kiểm tra giữa các bước. */
    public void markCancelRequested() {
        this.cancelRequested = true;
    }

    /**
     * Nhận cờ huỷ từ bên ngoài (worker đọc thấy {@code cancel_requested} trong
     * DB, hoặc heartbeat trả 0 vì job đã bị thu hồi).
     */
    public void requestCancel() {
        this.cancelRequested = true;
    }

    public boolean isCancelRequested() {
        return cancelRequested;
    }

    /** Đăng ký tiến trình con để lúc huỷ có thể destroy. */
    public void registerProcess(Process process) {
        if (process != null) {
            processes.add(process);
        }
    }

    /** Dừng mọi tiến trình con đang chạy (dùng khi nhận cờ huỷ). */
    public void destroyProcesses() {
        for (Process p : processes) {
            try {
                p.descendants().forEach(ProcessHandle::destroyForcibly);
                p.destroyForcibly();
            } catch (Exception ignored) {
                // Tiến trình có thể đã chết — không cần làm gì.
            }
        }
        processes.clear();
    }
}

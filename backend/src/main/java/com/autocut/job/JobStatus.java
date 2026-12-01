package com.autocut.job;

/**
 * Vòng đời của một job.
 *
 * <pre>
 * QUEUED ──claim──▶ RUNNING ──┬──▶ COMPLETED
 *   ▲                         ├──▶ FAILED
 *   │                         └──▶ CANCELLED
 *   └──reaper (mồ côi)────────┘
 * </pre>
 */
public enum JobStatus {
    /** Đang chờ worker lấy. */
    QUEUED,
    /** Có worker đang chạy. */
    RUNNING,
    /** Xong, kết quả nằm ở cột {@code result}. */
    COMPLETED,
    /** Lỗi, {@code error_code} cho biết lý do. */
    FAILED,
    /** Người dùng huỷ. */
    CANCELLED;

    /** Trạng thái kết thúc — không chuyển tiếp được nữa. */
    public boolean isTerminal() {
        return this == COMPLETED || this == FAILED || this == CANCELLED;
    }
}

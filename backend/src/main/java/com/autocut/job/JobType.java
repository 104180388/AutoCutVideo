package com.autocut.job;

/**
 * Loại tác vụ chạy nền. Mọi tác vụ nặng đều phải đi qua hàng đợi này —
 * không spec nào được tự mở {@code ExecutorService} riêng.
 *
 * <p>Thêm loại mới thì: thêm giá trị ở đây, viết một {@link JobHandler},
 * và (tuỳ chọn) thêm khoá {@code autocut.jobs.concurrency.<TÊN>}.
 */
public enum JobType {
    /** Cắt video thành nhiều clip theo phân đoạn. */
    CUT,
    /** Bóc băng bằng Whisper. */
    TRANSCRIBE,
    /** Phân đoạn và tìm điểm cắt bằng LLM. */
    ANALYZE
}

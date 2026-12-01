package com.autocut.job;

/**
 * Cài đặt cho một loại job. Spring tự gom mọi bean {@code JobHandler} lại.
 */
public interface JobHandler {

    JobType type();

    /**
     * Chạy job. Trả về JSON kết quả (lưu vào {@code jobs.result}).
     *
     * @throws RetryableJobException lỗi tạm thời — sẽ được thử lại
     * @throws Exception             lỗi vĩnh viễn — đánh FAILED ngay
     */
    String handle(JobContext ctx) throws Exception;
}

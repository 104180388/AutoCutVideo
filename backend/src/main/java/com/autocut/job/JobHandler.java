package com.autocut.job;

/**
 * Hợp đồng xử lý cho từng loại công việc trong hàng đợi F09.
 */
public interface JobHandler {

    JobType type();

    /**
     * Thực thi công việc và trả về chuỗi JSON kết quả (lưu vào cột {@code result}).
     */
    String handle(JobContext ctx) throws Exception;
}

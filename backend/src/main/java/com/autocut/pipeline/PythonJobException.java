package com.autocut.pipeline;

/**
 * Lỗi vĩnh viễn từ module AI: chạy lại cũng hỏng y như vậy nên không thử lại.
 *
 * <p>Khác {@link com.autocut.job.RetryableJobException} ở chỗ worker sẽ đánh
 * FAILED ngay thay vì đẩy lại hàng đợi. Ví dụ: tệp không có kênh âm thanh
 * (AC-4), transcript quá dài (F28), {@code @@ERROR} có mã.
 */
public class PythonJobException extends RuntimeException {

    private final String code;

    public PythonJobException(String code, String message) {
        super(message);
        this.code = code;
    }

    public String getCode() {
        return code;
    }
}

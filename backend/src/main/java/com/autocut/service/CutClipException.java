package com.autocut.service;

/**
 * Cắt một clip thất bại.
 *
 * <p>Vì sao không ném thẳng {@code RetryableJobException}: lớp đó nằm trong package
 * {@code job}, còn service cố ý không phụ thuộc package đó (nó còn phục vụ luồng
 * batch cũ không có khái niệm job). {@code CutJobHandler} bắt lỗi này rồi dịch sang
 * {@code RetryableJobException} để worker biết là lỗi tạm thời và thử lại.
 */
public class CutClipException extends RuntimeException {

    private final String code;

    public CutClipException(String code, String message) {
        super(message);
        this.code = code;
    }

    public CutClipException(String code, String message, Throwable cause) {
        super(message, cause);
        this.code = code;
    }

    public String getCode() {
        return code;
    }
}

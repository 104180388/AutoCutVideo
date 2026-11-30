package com.autocut.job;

/**
 * Đánh dấu lỗi tạm thời có thể thử lại với exponential backoff (F09).
 */
public class RetryableJobException extends RuntimeException {

    private final String errorCode;

    public RetryableJobException(String errorCode, String message) {
        super(message);
        this.errorCode = errorCode;
    }

    public RetryableJobException(String errorCode, String message, Throwable cause) {
        super(message, cause);
        this.errorCode = errorCode;
    }

    public String getErrorCode() {
        return errorCode;
    }
}

package com.autocut.job;

/** Lỗi tạm thời — được phép thử lại theo backoff. */
public class RetryableJobException extends RuntimeException {

    private final String code;

    public RetryableJobException(String code, String message) {
        super(message);
        this.code = code;
    }

    public RetryableJobException(String code, String message, Throwable cause) {
        super(message, cause);
        this.code = code;
    }

    public String getCode() {
        return code;
    }
}

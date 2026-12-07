package com.autocut.upload;

import org.springframework.http.HttpStatus;

import java.util.Map;

/**
 * Ngoại lệ nghiệp vụ cho luồng upload chia khúc F11.
 */
public class UploadException extends RuntimeException {

    private final HttpStatus httpStatus;
    private final String errorCode;
    private final Map<String, Object> details;

    public UploadException(HttpStatus httpStatus, String errorCode, String message) {
        this(httpStatus, errorCode, message, Map.of());
    }

    public UploadException(HttpStatus httpStatus, String errorCode, String message, Map<String, Object> details) {
        super(message);
        this.httpStatus = httpStatus;
        this.errorCode = errorCode;
        this.details = details != null ? details : Map.of();
    }

    public HttpStatus getHttpStatus() {
        return httpStatus;
    }

    public String getErrorCode() {
        return errorCode;
    }

    public Map<String, Object> getDetails() {
        return details;
    }
}

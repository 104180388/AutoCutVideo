package com.autocut.job;

/** Ném ra khi job không huỷ được vì đã ở trạng thái kết thúc. */
public class JobNotCancellableException extends RuntimeException {

    private final String code;

    public JobNotCancellableException(String code, String message) {
        super(message);
        this.code = code;
    }

    public String getCode() {
        return code;
    }
}

package com.autocut.job;

/**
 * Trạng thái vòng đời của một job trong hàng đợi F09.
 */
public enum JobStatus {
    QUEUED,
    RUNNING,
    COMPLETED,
    FAILED,
    CANCELLED
}

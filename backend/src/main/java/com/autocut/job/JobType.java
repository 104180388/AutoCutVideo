package com.autocut.job;

/**
 * Loại tác vụ chạy nền trong hàng đợi F09.
 */
public enum JobType {
    CUT,
    TRANSCRIBE,
    ANALYZE,
    MEDIA_PREVIEW,
    HLS,
    THUMBNAIL,
    SUBTITLE_BURN,
    TRANSLATE,
    QUIZ,
    CLEANUP_DETECT,
    DATA_EXPORT,
    AGGREGATE_VIEWS
}

package com.autocut.auth;

/**
 * Quyền trên một video cụ thể (F02 FR-2).
 *
 * <p>Cố ý KHÔNG có thứ tự bao hàm: REVIEW và EDIT không lồng nhau — REVIEWER có
 * REVIEW nhưng không có EDIT, EDITOR có EDIT nhưng không có REVIEW. Vì vậy tập
 * quyền của từng vai trò được khai báo tường minh trong {@link VideoAccessRole},
 * không suy ra từ {@code ordinal()} của enum này.
 */
public enum Permission {

    /** Xem, phát, đọc transcript. Thiếu quyền này thì trả 404 chứ không 403 (AD-2). */
    VIEW,

    /** Tải clip, tải ZIP. */
    DOWNLOAD,

    /** Bình luận theo mốc giờ (F35). */
    COMMENT,

    /** Duyệt / yêu cầu sửa (F35). */
    REVIEW,

    /** Analyze, sửa phân đoạn, save, cut, render. */
    EDIT,

    /** Xoá video, cấp/thu hồi quyền. Chỉ OWNER (và ADMIN hệ thống). */
    MANAGE
}

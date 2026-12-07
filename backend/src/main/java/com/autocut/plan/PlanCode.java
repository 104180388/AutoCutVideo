package com.autocut.plan;

import java.util.Locale;

/**
 * Tên gói người dùng (F02b).
 *
 * <p><b>Enum này KHÔNG chứa hạn mức.</b> Hạn mức (dung lượng, phút AI, có chèn
 * watermark, có được xuất bản) chỉ nằm ở bảng {@code plans}. Nếu enum giữ thêm
 * một bản sao thì khi đổi hạn mức trên DB, nhánh dự phòng vẫn trả giá trị cũ —
 * hai nguồn sự thật lệch nhau mà không ai biết. Enum chỉ giữ thứ hạng, vì đó là
 * thứ duy nhất code cần so sánh.
 *
 * <p>Khách CHƯA ĐĂNG NHẬP cũng có gói ({@link #GUEST}), để mọi nơi đọc hạn mức
 * dùng chung một đường thay vì rẽ nhánh {@code if (principal == null)} rải rác.
 */
public enum PlanCode {

    /** Chưa đăng nhập. */
    GUEST(0),

    /** Mặc định cho mọi tài khoản mới. */
    FREE(1),

    PRO(2),

    TEAM(3),

    ENTERPRISE(4);

    private final int rank;

    PlanCode(int rank) {
        this.rank = rank;
    }

    /**
     * Thứ hạng để so sánh. Cố ý không so sánh bằng tên: theo alphabet
     * {@code "FREE" > "ENTERPRISE"}, ngược hoàn toàn với ý nghĩa.
     */
    public int rank() {
        return rank;
    }

    /** Gói này cao hơn hoặc bằng {@code other} không. */
    public boolean atLeast(PlanCode other) {
        return rank >= other.rank();
    }

    /** Gói của khách chưa đăng nhập — mặc định khi không có danh tính. */
    public static PlanCode guest() {
        return GUEST;
    }

    /** Đọc an toàn từ chuỗi trong DB; dữ liệu lạ thì coi như FREE, không nổ. */
    public static PlanCode fromCode(String raw) {
        if (raw == null || raw.isBlank()) {
            return FREE;
        }
        try {
            return PlanCode.valueOf(raw.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ex) {
            return FREE;
        }
    }
}

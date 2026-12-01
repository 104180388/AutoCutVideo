package com.autocut.job;

/**
 * Điểm chèn giữ chỗ hạn mức cho job — F09 FR-9b.
 *
 * <p>Spec F09 yêu cầu {@link JobService#enqueue} gọi {@code reserveForJob} trong
 * <b>cùng transaction</b> với lệnh INSERT job, và worker gọi {@code commit} /
 * {@code release} trong cùng transaction với lệnh kết thúc có fencing. Nhờ vậy
 * giữ chỗ thất bại thì cả job lẫn chỗ đã giữ cùng rollback, không sinh job mồ côi
 * ăn hạn mức.
 *
 * <p>Ở bản này F16 (hạn mức dung lượng) và F49 (gói cước tổ chức) chưa có, nên
 * đây là bản <b>no-op</b> đúng như spec ghi: "Trước khi có F16/F49, {@code QuotaService}
 * là bản no-op, nên F09 không phụ thuộc hai spec này." Khi F16/F49 merge, chỉ cần
 * thay lớp triển khai — {@link JobService} và {@link JobWorker} không phải sửa.
 *
 * <p>Ba hàm cố ý khai báo {@code throws} để bản thật (F16/F49) có thể ném
 * {@code QUOTA_EXCEEDED} mà không phải đổi chữ ký ở phía gọi. Bản no-op không ném.
 */
public interface QuotaService {

    /**
     * Giữ chỗ {@code estimatedMinutes} phút xử lý cho job sắp tạo.
     *
     * <p>Phải chạy trong cùng transaction với INSERT job. Vượt hạn mức thì ném
     * {@link QuotaExceededException} để cả hai cùng rollback.
     *
     * @param ownerId          chủ job; {@code null} nghĩa là job hệ thống, miễn giữ chỗ
     * @param type             loại job, để F16/F49 phân biệt hạn mức theo loại
     * @param estimatedMinutes số phút ước tính; với video thì là {@code ceil(duration/60)}
     */
    void reserveForJob(Long ownerId, JobType type, int estimatedMinutes);

    /** Job xong thành công: chuyển chỗ đã giữ thành đã dùng thật. */
    void commit(java.util.UUID jobId);

    /** Job lỗi hoặc bị huỷ: trả lại chỗ đã giữ. */
    void release(java.util.UUID jobId);

    /** Bản mặc định khi F16/F49 chưa có mặt: cho qua mọi job. */
    QuotaService NO_OP = new QuotaService() {
        @Override
        public void reserveForJob(Long ownerId, JobType type, int estimatedMinutes) {
            // Không có hạn mức thì không có gì để giữ chỗ.
        }

        @Override
        public void commit(java.util.UUID jobId) {
            // Không có gì đã giữ thì không có gì để chốt.
        }

        @Override
        public void release(java.util.UUID jobId) {
            // Không có gì đã giữ thì không có gì để trả.
        }
    };

    /** Vượt hạn mức — F16/F49 ném lớp này để controller trả 402 {@code QUOTA_EXCEEDED}. */
    class QuotaExceededException extends RuntimeException {
        private final String code;

        public QuotaExceededException(String code, String message) {
            super(message);
            this.code = code == null ? "QUOTA_EXCEEDED" : code;
        }

        public String getCode() {
            return code;
        }
    }
}

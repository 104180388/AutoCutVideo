package com.autocut.job;

import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Các thao tác nguyên tử trên bảng {@code jobs}: giành job, gia hạn heartbeat,
 * ghi tiến độ, ghi kết quả.
 *
 * <p><b>Fencing.</b> Mọi lệnh ghi của worker đều kèm điều kiện
 * {@code status='RUNNING' AND locked_by=:worker AND attempts=:attempt}.
 * Nếu trả về 0 dòng nghĩa là job đã bị reaper thu hồi hoặc bị huỷ — worker cũ
 * phải bỏ kết quả và dừng tiến trình con, nhờ vậy không ghi đè lên lần chạy mới.
 *
 * <p><b>Vì sao không dùng thẳng {@code FOR UPDATE SKIP LOCKED}?</b> H2 (dùng
 * trong test) không hiểu cú pháp đó. Ở đây dùng {@code UPDATE ... WHERE id = (SELECT ...)}
 * — bản thân lệnh UPDATE đã là nguyên tử trên cả hai hệ, nên hai worker không
 * bao giờ lấy trùng một job. Khi chạy Postgres thật thì bổ sung
 * {@code FOR UPDATE SKIP LOCKED} để tránh hai worker chờ khoá của nhau.
 */
@Component
public class JobQueue {

    private static final Logger log = LoggerFactory.getLogger(JobQueue.class);

    @PersistenceContext
    private EntityManager em;

    private volatile Boolean dialectProbed;

    /**
     * Dò dialect thật của {@link EntityManager}: Postgres hỗ trợ
     * {@code FOR UPDATE SKIP LOCKED} và {@code RETURNING}, H2 thì không.
     * Chỉ dò một lần rồi ghi nhớ.
     */
    private boolean isPostgres() {
        Boolean cached = dialectProbed;
        if (cached != null) {
            return cached;
        }
        boolean postgres;
        try {
            Object dialect = em.getEntityManagerFactory().getProperties().get("hibernate.dialect");
            String name = dialect != null ? dialect.toString().toLowerCase() : "";
            if (name.isEmpty()) {
                // Không có cấu hình tường minh: dò qua JDBC URL.
                String url = em.getEntityManagerFactory().getProperties()
                        .getOrDefault("hibernate.connection.url", "").toString().toLowerCase();
                name = url;
            }
            postgres = name.contains("postgres");
        } catch (Exception ex) {
            postgres = false;
        }
        dialectProbed = postgres;
        return postgres;
    }

    /**
     * Giành một job thuộc loại cho trước. Đây là <b>chỗ duy nhất</b> tăng
     * {@code attempts}.
     *
     * <p>Trên Postgres dùng {@code RETURNING id} để lấy id vừa cập nhật trong
     * một lệnh. Trên H2 (chỉ dùng cho test) {@code RETURNING} không tồn tại nên
     * tách thành hai bước: chọn id rồi UPDATE theo id đó — vẫn nguyên tử vì cả
     * hai nằm trong cùng transaction và câu UPDATE có điều kiện {@code status='QUEUED'}.
     *
     * @param perUserRunning bỏ qua job của chủ đang có từng này job RUNNING trở lên
     */
    @Transactional
    @SuppressWarnings("unchecked")
    public Optional<JobEntity> claimNext(JobType type, String workerId, int perUserRunning) {
        Instant now = Instant.now();
        boolean postgres = isPostgres();
        String skipLocked = postgres ? " FOR UPDATE SKIP LOCKED" : "";
        String returning = postgres ? " RETURNING id" : "";

        String selectSql = """
                SELECT j.id FROM jobs j
                WHERE j.status = 'QUEUED'
                  AND j.run_after <= :now
                  AND j.type = :type
                  AND (j.owner_id IS NULL OR
                       (SELECT COUNT(*) FROM jobs r
                         WHERE r.owner_id = j.owner_id AND r.status = 'RUNNING') < :perUser)
                ORDER BY j.priority DESC, j.created_at ASC
                LIMIT 1%s
                """.formatted(skipLocked);

        String updateSql = """
                UPDATE jobs SET status = 'RUNNING',
                       locked_by = :workerId,
                       locked_at = :now,
                       heartbeat_at = :now,
                       started_at = COALESCE(started_at, :now),
                       attempts = attempts + 1,
                       updated_at = :now
                WHERE id = :id AND status = 'QUEUED'
                %s
                """.formatted(returning);

        UUID claimedId;
        if (postgres) {
            List<UUID> ids = em.createNativeQuery(
                            "WITH picked AS (" + selectSql + ") " + updateSql)
                    .setParameter("workerId", workerId)
                    .setParameter("now", now)
                    .setParameter("type", type.name())
                    .setParameter("perUser", perUserRunning)
                    .getResultList();
            if (ids.isEmpty()) {
                return Optional.empty();
            }
            claimedId = ids.get(0);
        } else {
            List<?> ids = em.createNativeQuery(selectSql)
                    .setParameter("now", now)
                    .setParameter("type", type.name())
                    .setParameter("perUser", perUserRunning)
                    .getResultList();
            if (ids.isEmpty()) {
                return Optional.empty();
            }
            Object raw = ids.get(0);
            claimedId = toUuid(raw);

            int updated = em.createNativeQuery(updateSql)
                    .setParameter("workerId", workerId)
                    .setParameter("now", now)
                    .setParameter("id", claimedId)
                    .executeUpdate();
            if (updated == 0) {
                // Một transaction khác vừa lấy mất — coi như trượt.
                return Optional.empty();
            }
        }

        em.flush();
        em.clear();
        return Optional.ofNullable(em.find(JobEntity.class, claimedId));
    }


    /** Gia hạn heartbeat. Trả 0 nếu worker không còn giữ job. */
    @Transactional
    public int heartbeat(UUID id, String workerId, int attempt) {
        return em.createNativeQuery("""
                        UPDATE jobs SET heartbeat_at = :now, updated_at = :now
                        WHERE id = :id AND status = 'RUNNING'
                          AND locked_by = :workerId AND attempts = :attempt
                        """)
                .setParameter("now", Instant.now())
                .setParameter("id", id)
                .setParameter("workerId", workerId)
                .setParameter("attempt", attempt)
                .executeUpdate();
    }

    /** Ghi tiến độ. Trả 0 nếu job đã kết thúc hoặc đã bị worker khác tiếp quản. */
    @Transactional
    public int updateProgress(UUID id, String workerId, int attempt, int percent, String message) {
        int clamped = Math.max(0, Math.min(100, percent));
        return em.createNativeQuery("""
                        UPDATE jobs SET progress = :percent, message = :message, updated_at = :now
                        WHERE id = :id AND status = 'RUNNING'
                          AND locked_by = :workerId AND attempts = :attempt
                        """)
                .setParameter("percent", clamped)
                .setParameter("message", truncate(message, 500))
                .setParameter("now", Instant.now())
                .setParameter("id", id)
                .setParameter("workerId", workerId)
                .setParameter("attempt", attempt)
                .executeUpdate();
    }

    /**
     * Kết thúc job. Trả 0 dòng nghĩa là worker cũ đã bị thu hồi — bỏ kết quả.
     */
    @Transactional
    public int finishJob(UUID id, String workerId, int attempt, JobStatus finalStatus,
                         String result, String errorCode, String errorMessage) {
        return em.createNativeQuery("""
                        UPDATE jobs SET status = :status,
                               result = :result,
                               error_code = :errorCode,
                               error_message = :errorMessage,
                               progress = CASE WHEN :status = 'COMPLETED' THEN 100 ELSE progress END,
                               finished_at = :now,
                               locked_by = NULL,
                               updated_at = :now
                        WHERE id = :id AND status = 'RUNNING'
                          AND locked_by = :workerId AND attempts = :attempt
                        """)
                .setParameter("status", finalStatus.name())
                .setParameter("result", result)
                .setParameter("errorCode", errorCode)
                .setParameter("errorMessage", errorMessage)
                .setParameter("now", Instant.now())
                .setParameter("id", id)
                .setParameter("workerId", workerId)
                .setParameter("attempt", attempt)
                .executeUpdate();
    }

    /**
     * Đưa job về hàng đợi để thử lại sau backoff — có fencing.
     *
     * <p>Phải là lệnh UPDATE có điều kiện, không phải đọc-rồi-ghi: worker cũ có
     * thể bị reaper thu hồi và job đã được giao cho worker khác, lúc đó
     * {@code locked_by} và {@code attempts} đã đổi. Ghi mù sẽ kéo job của worker
     * mới về QUEUED và xoá {@code locked_by}, làm hỏng cả hai lượt chạy.
     *
     * @return 1 nếu ghi được, 0 nếu job đã bị tiếp quản hoặc đã kết thúc
     */
    @Transactional
    public int requeueForRetry(UUID id, String workerId, int attempt, Instant runAfter,
                               String errorCode, String errorMessage) {
        return em.createNativeQuery("""
                        UPDATE jobs SET status = 'QUEUED',
                               locked_by = NULL,
                               locked_at = NULL,
                               heartbeat_at = NULL,
                               run_after = :runAfter,
                               error_code = :errorCode,
                               error_message = :errorMessage,
                               updated_at = :now
                        WHERE id = :id AND status = 'RUNNING'
                          AND locked_by = :workerId AND attempts = :attempt
                        """)
                .setParameter("runAfter", runAfter)
                .setParameter("errorCode", errorCode)
                .setParameter("errorMessage", errorMessage)
                .setParameter("now", Instant.now())
                .setParameter("id", id)
                .setParameter("workerId", workerId)
                .setParameter("attempt", attempt)
                .executeUpdate();
    }

    /**
     * Ghi nhận yêu cầu huỷ vào kết quả job đang chạy, có fencing.
     *
     * <p>Dùng khi handler tự phát hiện {@code cancel_requested} và dừng giữa
     * chừng. Không dùng {@link #finishJob} với {@code COMPLETED} — làm vậy sẽ
     * chốt chỗ hạn mức như một lần chạy thành công, trong khi người dùng đã huỷ.
     */
    @Transactional
    public int finishCancelled(UUID id, String workerId, int attempt, String result, String message) {
        return em.createNativeQuery("""
                        UPDATE jobs SET status = 'CANCELLED',
                               result = :result,
                               error_code = 'CANCELLED_BY_USER',
                               error_message = :message,
                               finished_at = :now,
                               locked_by = NULL,
                               updated_at = :now
                        WHERE id = :id AND status = 'RUNNING'
                          AND locked_by = :workerId AND attempts = :attempt
                        """)
                .setParameter("result", result)
                .setParameter("message", message)
                .setParameter("now", Instant.now())
                .setParameter("id", id)
                .setParameter("workerId", workerId)
                .setParameter("attempt", attempt)
                .executeUpdate();
    }

    /**
     * Đọc cờ huỷ từ DB. Cần thiết vì {@code JobService.cancel} chỉ set
     * {@code cancel_requested = true} mà không đổi {@code status} (job vẫn
     * RUNNING), nên {@link #updateProgress} trả 1 và worker không có tín hiệu
     * nào khác để biết người dùng đã bấm huỷ.
     */
    @Transactional(readOnly = true)
    public boolean isCancelRequested(UUID id, String workerId, int attempt) {
        Object v = em.createNativeQuery("""
                        SELECT cancel_requested FROM jobs
                        WHERE id = :id AND status = 'RUNNING'
                          AND locked_by = :workerId AND attempts = :attempt
                        """)
                .setParameter("id", id)
                .setParameter("workerId", workerId)
                .setParameter("attempt", attempt)
                .getResultList().stream().findFirst().orElse(null);
        return v instanceof Boolean b ? b : Boolean.TRUE.equals(v);
    }

    /**
     * Đưa job mồ côi về hàng đợi. <b>Không</b> tăng {@code attempts} — lần lấy
     * kế tiếp mới tăng. Nếu đã chạm trần thì đánh FAILED / WORKER_LOST.
     */
    @Transactional
    public void requeueOrphaned(UUID id) {
        JobEntity job = em.find(JobEntity.class, id);
        if (job == null || job.getStatus() != JobStatus.RUNNING) {
            return;
        }
        if (job.getAttempts() >= job.getMaxAttempts()) {
            em.createNativeQuery("""
                            UPDATE jobs SET status = 'FAILED', error_code = 'WORKER_LOST',
                                   error_message = 'Máy chủ mất liên lạc với worker đang chạy job này.',
                                   finished_at = :now, locked_by = NULL, updated_at = :now
                            WHERE id = :id AND status = 'RUNNING'
                            """)
                    .setParameter("now", Instant.now())
                    .setParameter("id", id)
                    .executeUpdate();
            log.warn("Job {} mất worker và đã hết lượt thử ({}), đánh dấu FAILED", id, job.getAttempts());
            return;
        }
        em.createNativeQuery("""
                        UPDATE jobs SET status = 'QUEUED', locked_by = NULL, locked_at = NULL,
                               heartbeat_at = NULL, updated_at = :now
                        WHERE id = :id AND status = 'RUNNING'
                        """)
                .setParameter("now", Instant.now())
                .setParameter("id", id)
                .executeUpdate();
        log.info("Thu hồi job {} về hàng đợi (attempts giữ nguyên = {})", id, job.getAttempts());
    }

    /** H2 trả UUID dạng byte[], Postgres trả java.util.UUID — chuẩn hoá cả hai. */
    private static UUID toUuid(Object raw) {
        if (raw instanceof UUID u) {
            return u;
        }
        if (raw instanceof byte[] bytes) {
            java.nio.ByteBuffer bb = java.nio.ByteBuffer.wrap(bytes);
            return new UUID(bb.getLong(), bb.getLong());
        }
        return UUID.fromString(raw.toString());
    }

    private static String truncate(String s, int max) {
        if (s == null) {
            return null;
        }
        return s.length() <= max ? s : s.substring(0, max);
    }
}

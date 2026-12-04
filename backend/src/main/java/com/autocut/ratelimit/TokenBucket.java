package com.autocut.ratelimit;

import java.time.Clock;
import java.time.Duration;
import java.util.Objects;

/**
 * F06 FR-1 / FR-2 / FR-3 / FR-6 / FR-7 — một bucket đếm lượt theo thời gian.
 *
 * <p>Nạp token <b>liên tục</b> theo tốc độ {@code capacity / window}, không phải
 * theo cửa sổ cứng. Nhờ vậy người dùng bị chặn ở giây thứ 59 của phút không phải
 * chờ hết phút mới gọi lại được, và {@code retryAfterSeconds} luôn là con số có
 * nghĩa thay vì cả một cửa sổ.
 *
 * <p>Đồng hồ tiêm từ ngoài: test dùng {@code Clock} nhích tay, production dùng
 * {@link Clock#systemUTC()}. Không có {@code Thread.sleep} trong test.
 *
 * <p>An toàn đa luồng bằng {@code synchronized} trên toàn bộ phép tính. Phép tính
 * chỉ là vài phép cộng/nhân nên tranh chấp không đáng kể so với yêu cầu
 * overhead &lt; 0,5 ms mỗi request ở spec mục 5.
 */
public final class TokenBucket {

    /** Kết quả một lần xin lượt. Bất biến. */
    public record ConsumeResult(
            boolean allowed,
            int remaining,
            long resetEpochSeconds,
            long retryAfterSeconds
    ) {
    }

    /**
     * Sai số khi so token với 1 hoặc với capacity. Phép chia số thực khiến "chờ
     * đúng một cửa sổ" ra 0.9999999999999999 token; thiếu 1e-16 mà vẫn bị coi là
     * chưa đủ một lượt thì người dùng bị chặn oan ngay sau khi vừa đầy lại.
     */
    private static final double EPSILON = 1e-9;

    private final int capacity;
    private final long windowNanos;
    private final Clock clock;

    /** Số token còn lại, là số thực để nạp dần theo thời gian. */
    private double tokens;

    /** Mốc thời gian (nano) của lần nạp gần nhất. */
    private long lastRefillNanos;

    /** Mốc thời gian (milli) lần cuối bucket được dùng, phục vụ dọn theo LRU. */
    private long lastUsedMillis;

    public TokenBucket(int capacity, Duration window, Clock clock) {
        if (capacity <= 0) {
            throw new IllegalArgumentException("capacity phải > 0, nhận: " + capacity);
        }
        if (window == null || window.isZero() || window.isNegative()) {
            throw new IllegalArgumentException("window phải > 0, nhận: " + window);
        }
        if (clock == null) {
            throw new IllegalArgumentException("clock không được null");
        }
        this.capacity = capacity;
        this.windowNanos = window.toNanos();
        this.clock = clock;
        this.tokens = capacity;
        this.lastRefillNanos = nanoTime(clock);
        this.lastUsedMillis = clock.millis();
    }

    /**
     * Xin một lượt. Bị từ chối thì <b>không</b> trừ thêm token (FR-6) — nếu trừ,
     * kẻ spam sẽ tự khoá mình vĩnh viễn và không bao giờ hồi được.
     */
    public synchronized ConsumeResult tryConsume() {
        refill();

        long nowMillis = clock.millis();
        lastUsedMillis = nowMillis;

        if (tokens < 1.0 - EPSILON) {
            long retryAfter = secondsUntilNextToken();
            return new ConsumeResult(false, 0, secondsUntilFull(), retryAfter);
        }

        tokens -= 1.0;
        int remaining = (int) Math.floor(tokens + EPSILON);
        return new ConsumeResult(true, remaining, secondsUntilFull(), 0);
    }

    /** Số lượt còn lại, không làm thay đổi trạng thái. */
    public synchronized int remaining() {
        refill();
        return (int) Math.floor(tokens + EPSILON);
    }

    /**
     * Sức chứa của bucket. {@code RateLimitRegistry} cần để dựng header
     * {@code X-RateLimit-Limit}; với ADMIN bucket đã được nhân sẵn.
     */
    public int capacity() {
        return capacity;
    }

    /**
     * Số mili giây kể từ lần dùng cuối. {@code RateLimitRegistry} dùng để dọn
     * bucket rảnh quá 10 phút (FR-7).
     */
    public synchronized long idleMillis() {
        return clock.millis() - lastUsedMillis;
    }

    // ------------------------------------------------------------- nội bộ

    private void refill() {
        long now = nanoTime(clock);
        long elapsed = now - lastRefillNanos;
        if (elapsed <= 0) {
            return;
        }
        double perNano = (double) capacity / (double) windowNanos;
        tokens = Math.min(capacity, tokens + elapsed * perNano);
        // Chờ đủ một cửa sổ trọn vẹn thì phải đầy lại, dù phép chia số thực có
        // thể để lại sai số ở hàng 1e-16.
        if (capacity - tokens < EPSILON) {
            tokens = capacity;
        }
        lastRefillNanos = now;
    }

    /** {@link Clock} không có {@code nanos()}, nên quy đổi từ {@link java.time.Instant}. */
    private static long nanoTime(Clock clock) {
        java.time.Instant i = clock.instant();
        return i.getEpochSecond() * 1_000_000_000L + i.getNano();
    }

    /** Giây tới khi có ít nhất 1 token, làm tròn lên, tối thiểu 1. */
    private long secondsUntilNextToken() {
        double missing = 1.0 - tokens;
        if (missing <= 0) {
            return 0;
        }
        double perNano = (double) capacity / (double) windowNanos;
        double nanos = missing / perNano;
        long seconds = (long) Math.ceil(nanos / 1_000_000_000.0);
        return Math.max(1, seconds);
    }

    /** Mốc epoch (giây) khi bucket đầy lại hoàn toàn — dùng cho X-RateLimit-Reset. */
    private long secondsUntilFull() {
        double missing = capacity - tokens;
        if (missing <= 0) {
            return clock.instant().getEpochSecond();
        }
        double perNano = (double) capacity / (double) windowNanos;
        double nanos = missing / perNano;
        long secs = (long) Math.ceil(nanos / 1_000_000_000.0);
        return clock.instant().getEpochSecond() + secs;
    }
}

package com.autocut.ratelimit;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * F06 FR-1 / FR-2 / FR-6 / FR-7 / AC-7 — Lõi đếm lượt.
 *
 * <p>Đồng hồ được tiêm từ ngoài nên test không phải {@code Thread.sleep}, và
 * chạy được trên CI mà không phụ thuộc tốc độ máy.
 */
class TokenBucketTest {

    // ------------------------------------------------------------- đồng hồ giả

    /** Đồng hồ chỉ nhích khi test gọi {@link #advance(Duration)}. */
    static final class MutableClock extends Clock {
        private Instant now = Instant.parse("2026-11-30T00:00:00Z");

        void advance(Duration d) {
            now = now.plus(d);
        }

        @Override
        public Instant instant() {
            return now;
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }
    }

    private static final Duration ONE_HOUR = Duration.ofHours(1);

    // ----------------------------------------------------------- AC-1 nền tảng

    @Test
    @DisplayName("Dùng hết capacity thì lần sau bị từ chối")
    void consumesUntilEmpty() {
        MutableClock clock = new MutableClock();
        TokenBucket bucket = new TokenBucket(3, ONE_HOUR, clock);

        for (int i = 0; i < 3; i++) {
            TokenBucket.ConsumeResult r = bucket.tryConsume();
            assertTrue(r.allowed(), "lần " + (i + 1) + " phải được phép");
            assertEquals(2 - i, r.remaining(), "remaining sau lần " + (i + 1));
        }

        TokenBucket.ConsumeResult denied = bucket.tryConsume();
        assertFalse(denied.allowed(), "lần thứ 4 phải bị từ chối");
        assertEquals(0, denied.remaining());
    }

    @Test
    @DisplayName("FR-6 — bị từ chối thì không trừ thêm lượt")
    void deniedDoesNotConsume() {
        MutableClock clock = new MutableClock();
        TokenBucket bucket = new TokenBucket(1, ONE_HOUR, clock);

        assertTrue(bucket.tryConsume().allowed());

        // Gọi 50 lần khi đã cạn: vẫn phải cạn đúng 1 lượt, không âm.
        for (int i = 0; i < 50; i++) {
            assertFalse(bucket.tryConsume().allowed());
        }

        // Nạp lại đúng 1 token sau 1 giờ, không bị trừ dồn bởi 50 lần bị chối.
        clock.advance(ONE_HOUR);
        TokenBucket.ConsumeResult r = bucket.tryConsume();
        assertTrue(r.allowed(), "sau 1 giờ phải có lại đúng 1 lượt");
        assertEquals(0, r.remaining());
    }

    // ------------------------------------------------------------ nạp lại token

    @Test
    @DisplayName("Nạp lại theo thời gian, không phải theo cửa sổ cứng")
    void refillsAfterWindow() {
        MutableClock clock = new MutableClock();
        TokenBucket bucket = new TokenBucket(10, ONE_HOUR, clock);

        for (int i = 0; i < 10; i++) {
            assertTrue(bucket.tryConsume().allowed());
        }
        assertFalse(bucket.tryConsume().allowed());

        // Nửa cửa sổ trôi qua: nạp lại một nửa capacity.
        clock.advance(Duration.ofMinutes(30));
        for (int i = 0; i < 5; i++) {
            assertTrue(bucket.tryConsume().allowed(), "lượt " + (i + 1) + " sau khi nạp nửa");
        }
        assertFalse(bucket.tryConsume().allowed(), "chỉ được nạp đúng 5 lượt");
    }

    @Test
    @DisplayName("Không nạp quá capacity dù chờ rất lâu")
    void refillNeverExceedsCapacity() {
        MutableClock clock = new MutableClock();
        TokenBucket bucket = new TokenBucket(5, ONE_HOUR, clock);

        clock.advance(Duration.ofDays(30));

        TokenBucket.ConsumeResult first = bucket.tryConsume();
        assertTrue(first.allowed());
        assertEquals(4, first.remaining(), "chờ 30 ngày vẫn chỉ có 5 lượt");
    }

    // ------------------------------------------------------------- Retry-After

    @Test
    @DisplayName("FR-3 — retryAfterSeconds đúng bằng thời gian tới lượt kế tiếp")
    void retryAfterIsAccurate() {
        MutableClock clock = new MutableClock();
        // 60 lượt/phút = 1 lượt/giây.
        TokenBucket bucket = new TokenBucket(60, Duration.ofMinutes(1), clock);

        for (int i = 0; i < 60; i++) {
            bucket.tryConsume();
        }

        TokenBucket.ConsumeResult denied = bucket.tryConsume();
        assertFalse(denied.allowed());
        assertEquals(1, denied.retryAfterSeconds(), "1 lượt/giây nên chờ 1 giây");

        // Đúng 1 giây sau phải gọi lại được — không sớm hơn.
        clock.advance(Duration.ofMillis(999));
        assertFalse(bucket.tryConsume().allowed(), "999 ms chưa đủ");
        clock.advance(Duration.ofMillis(1));
        assertTrue(bucket.tryConsume().allowed(), "đúng 1000 ms phải được");
    }

    @Test
    @DisplayName("FR-3 — retryAfterSeconds làm tròn LÊN, không bao giờ trả 0 khi đang bị chặn")
    void retryAfterRoundsUp() {
        MutableClock clock = new MutableClock();
        // 1 lượt/giờ: sau khi cạn, phải chờ gần 1 giờ.
        TokenBucket bucket = new TokenBucket(1, ONE_HOUR, clock);
        bucket.tryConsume();

        long retry = bucket.tryConsume().retryAfterSeconds();
        assertTrue(retry >= 1, "không được trả 0 giây, được: " + retry);
        assertTrue(retry <= 3600, "không được vượt quá cửa sổ, được: " + retry);
    }

    @Test
    @DisplayName("FR-2 — resetEpoch là mốc bucket đầy lại hoàn toàn")
    void resetEpochIsFullRefill() {
        MutableClock clock = new MutableClock();
        TokenBucket bucket = new TokenBucket(4, ONE_HOUR, clock);

        bucket.tryConsume();
        TokenBucket.ConsumeResult r = bucket.tryConsume();

        // Còn 2/4 lượt. Tốc độ nạp 4 lượt/giờ nên cần 30 phút để đầy lại.
        long expected = clock.instant().plus(Duration.ofMinutes(30)).getEpochSecond();
        assertEquals(expected, r.resetEpochSeconds(), "còn 2 lượt thì đầy lại sau 30 phút");
        assertEquals(2, r.remaining());
    }

    // -------------------------------------------------------------- AC-7 đa luồng

    @Test
    @DisplayName("AC-7 — 100 luồng tranh giới hạn 50 thì đúng 50 luồng thắng")
    void concurrentConsume_neverExceedsCapacity() throws Exception {
        MutableClock clock = new MutableClock();
        TokenBucket bucket = new TokenBucket(50, ONE_HOUR, clock);

        int threads = 100;
        AtomicInteger allowedCount = new AtomicInteger();
        CountDownLatch startGate = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(threads);
        ExecutorService pool = Executors.newFixedThreadPool(threads);

        try {
            for (int i = 0; i < threads; i++) {
                pool.submit(() -> {
                    try {
                        startGate.await();
                        if (bucket.tryConsume().allowed()) {
                            allowedCount.incrementAndGet();
                        }
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    } finally {
                        done.countDown();
                    }
                });
            }
            startGate.countDown();
            assertTrue(done.await(30, TimeUnit.SECONDS), "các luồng phải chạy xong");
        } finally {
            pool.shutdownNow();
        }

        assertEquals(50, allowedCount.get(), "đúng 50 luồng được phép, không hơn không kém");
        assertEquals(0, bucket.remaining(), "bucket phải cạn đúng mức");
    }

    // --------------------------------------------------------------- FR-7 rò bộ nhớ

    @Test
    @DisplayName("FR-7 — bucket nêu được thời điểm dùng gần nhất để dọn theo LRU")
    void tracksLastUsedForEviction() {
        MutableClock clock = new MutableClock();
        TokenBucket bucket = new TokenBucket(5, ONE_HOUR, clock);

        assertEquals(0, bucket.idleMillis(), "vừa tạo coi như đang hoạt động");

        clock.advance(Duration.ofMinutes(10));
        assertEquals(600_000, bucket.idleMillis());

        bucket.tryConsume();
        assertEquals(0, bucket.idleMillis(), "dùng xong thì hết rảnh");
    }

    // ------------------------------------------------------------------ tham số sai

    @Test
    @DisplayName("Không cho tạo bucket vô nghĩa")
    void rejectsInvalidConstruction() {
        MutableClock clock = new MutableClock();
        assertThrows(IllegalArgumentException.class, () -> new TokenBucket(0, ONE_HOUR, clock));
        assertThrows(IllegalArgumentException.class, () -> new TokenBucket(-1, ONE_HOUR, clock));
        assertThrows(IllegalArgumentException.class, () -> new TokenBucket(5, Duration.ZERO, clock));
        assertThrows(IllegalArgumentException.class, () -> new TokenBucket(5, ONE_HOUR, null));
    }
}

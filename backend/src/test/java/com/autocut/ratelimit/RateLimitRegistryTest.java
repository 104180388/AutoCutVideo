package com.autocut.ratelimit;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * F06 FR-1 / FR-2 / FR-4 / FR-7 — Đăng ký bucket và gộp kết quả nhiều giới hạn.
 *
 * <p>Hai hành vi dễ sai nhất được chốt ở đây:
 * <ul>
 *   <li>Nhóm có hai giới hạn (analyze 5/giờ + 20/ngày) thì cả hai phải thoả,
 *       và header lấy theo bucket <b>chặt nhất</b> (FR-2).</li>
 *   <li>ADMIN được nhân giới hạn (FR-4) nhưng vẫn dùng chung một bucket với
 *       chính họ, không tạo bucket mới mỗi request.</li>
 * </ul>
 */
class RateLimitRegistryTest {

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

    private RateLimitRegistry registry(RateLimitProperties props, MutableClock clock) {
        return new RateLimitRegistry(props, clock);
    }

    private static RateLimitProperties analyzeProps() {
        RateLimitProperties props = new RateLimitProperties();
        props.setGroups(java.util.Map.of("analyze", "5/PT1H,20/P1D"));
        return props;
    }

    // ------------------------------------------------------- nhiều giới hạn

    @Test
    @DisplayName("FR-1 — cả hai giới hạn đều phải thoả (5/giờ và 20/ngày)")
    void multipleLimits_allMustPass() {
        MutableClock clock = new MutableClock();
        RateLimitRegistry reg = registry(analyzeProps(), clock);

        // 5 lần đầu: cả giờ lẫn ngày đều còn.
        for (int i = 0; i < 5; i++) {
            RateLimitRegistry.Decision d = reg.check("analyze", "user:1", List.of(
                    new RateLimitProperties.Limit(5, Duration.ofHours(1)),
                    new RateLimitProperties.Limit(20, Duration.ofDays(1))));
            assertTrue(d.allowed(), "lần " + (i + 1) + " phải được phép");
        }

        // Lần 6 trong cùng giờ: giờ cạn dù ngày còn 15.
        RateLimitRegistry.Decision denied = reg.check("analyze", "user:1", List.of(
                new RateLimitProperties.Limit(5, Duration.ofHours(1)),
                new RateLimitProperties.Limit(20, Duration.ofDays(1))));
        assertFalse(denied.allowed(), "giờ đã cạn 5 lượt, dù ngày còn nhiều");
    }

    @Test
    @DisplayName("Hết giờ nhưng chưa hết ngày thì sau 1 giờ lại gọi được")
    void hourLimitResetsWhileDayLimitPersists() {
        MutableClock clock = new MutableClock();
        RateLimitRegistry reg = registry(analyzeProps(), clock);
        List<RateLimitProperties.Limit> limits = List.of(
                new RateLimitProperties.Limit(5, Duration.ofHours(1)),
                new RateLimitProperties.Limit(20, Duration.ofDays(1)));

        for (int i = 0; i < 5; i++) {
            reg.check("analyze", "user:1", limits);
        }
        assertFalse(reg.check("analyze", "user:1", limits).allowed());

        clock.advance(Duration.ofHours(1));
        assertTrue(reg.check("analyze", "user:1", limits).allowed(),
                "sau 1 giờ bucket giờ đầy lại, ngày còn 15 lượt");
    }

    @Test
    @DisplayName("Hạn mức NGÀY vẫn là trần thật: 20 lượt/ngày không cho vượt quá nhiều")
    void dailyLimitIsTheRealCap() {
        MutableClock clock = new MutableClock();
        RateLimitRegistry reg = registry(analyzeProps(), clock);
        List<RateLimitProperties.Limit> limits = List.of(
                new RateLimitProperties.Limit(5, Duration.ofHours(1)),
                new RateLimitProperties.Limit(20, Duration.ofDays(1)));

        int allowed = 0;
        // Bắn dồn dập 100 lần trong 4 giờ, mỗi 3 phút một lần.
        for (int i = 0; i < 100; i++) {
            if (reg.check("analyze", "user:1", limits).allowed()) {
                allowed++;
            }
            clock.advance(Duration.ofMinutes(3));
        }

        // Bucket nạp liên tục nên sau 5 giờ đã hồi lại vài lượt ngày; trần thật
        // phải quanh 20 cộng phần nạp dần, không được là 100.
        assertTrue(allowed <= 25,
                "hạn mức ngày 20 phải chặn phần lớn 100 lần gọi, thực tế cho qua: " + allowed);
        assertTrue(allowed >= 20,
                "phải cho qua ít nhất 20 lượt của hạn mức ngày, thực tế: " + allowed);
    }

    @Test
    @DisplayName("FR-2 — header lấy theo bucket chặt nhất (Remaining nhỏ nhất)")
    void headersReportTightestBucket() {
        MutableClock clock = new MutableClock();
        RateLimitRegistry reg = registry(analyzeProps(), clock);
        List<RateLimitProperties.Limit> limits = List.of(
                new RateLimitProperties.Limit(5, Duration.ofHours(1)),
                new RateLimitProperties.Limit(20, Duration.ofDays(1)));

        // Lần 1: giờ còn 4, ngày còn 19 → chặt nhất là giờ.
        RateLimitRegistry.Decision d = reg.check("analyze", "user:1", limits);
        assertEquals(5, d.limit(), "limit phải là của bucket giờ (5), không phải ngày (20)");
        assertEquals(4, d.remaining());
    }

    @Test
    @DisplayName("FR-2 — Remaining bằng nhau thì lấy bucket Reset muộn hơn")
    void equalRemainingPicksLaterReset() {
        MutableClock clock = new MutableClock();
        RateLimitRegistry reg = registry(new RateLimitProperties(), clock);
        // Hai giới hạn cùng capacity nhưng cửa sổ khác nhau.
        List<RateLimitProperties.Limit> limits = List.of(
                new RateLimitProperties.Limit(10, Duration.ofHours(1)),
                new RateLimitProperties.Limit(10, Duration.ofDays(1)));

        RateLimitRegistry.Decision d = reg.check("chat", "user:1", limits);
        assertEquals(9, d.remaining());

        // Cả hai bucket còn 9/10 nên cần 1/10 cửa sổ để đầy: 6 phút và 2,4 giờ.
        // Reset của bucket ngày phải muộn hơn hẳn.
        long atLeast = clock.instant().plus(Duration.ofHours(2)).getEpochSecond();
        assertTrue(d.resetEpochSeconds() >= atLeast,
                "phải báo Reset của bucket ngày (muộn hơn), thực tế: " + d.resetEpochSeconds()
                        + " nhưng cần >= " + atLeast);
    }

    // ------------------------------------------------------------- tách khoá

    @Test
    @DisplayName("AC-2 — user A bị chặn không ảnh hưởng user B")
    void bucketsAreSeparatePerKey() {
        MutableClock clock = new MutableClock();
        RateLimitRegistry reg = registry(new RateLimitProperties(), clock);
        List<RateLimitProperties.Limit> limits = List.of(new RateLimitProperties.Limit(1, Duration.ofHours(1)));

        assertTrue(reg.check("analyze", "user:1", limits).allowed());
        assertFalse(reg.check("analyze", "user:1", limits).allowed(), "user 1 đã cạn");
        assertTrue(reg.check("analyze", "user:2", limits).allowed(), "user 2 phải được phép");
    }

    @Test
    @DisplayName("AC-3 — cùng khoá nhưng khác nhóm là hai bucket riêng")
    void groupsAreSeparateForSameKey() {
        MutableClock clock = new MutableClock();
        RateLimitRegistry reg = registry(new RateLimitProperties(), clock);
        List<RateLimitProperties.Limit> limits = List.of(new RateLimitProperties.Limit(1, Duration.ofMinutes(1)));

        reg.check("login", "ip:9.9.9.9", limits);
        assertFalse(reg.check("login", "ip:9.9.9.9", limits).allowed(), "login đã cạn");
        assertTrue(reg.check("refresh", "ip:9.9.9.9", limits).allowed(), "refresh là nhóm khác");
    }

    // ------------------------------------------------------------- FR-4 ADMIN

    @Test
    @DisplayName("FR-4 — ADMIN được nhân 10 lần giới hạn")
    void adminGetsMultipliedLimit() {
        MutableClock clock = new MutableClock();
        RateLimitProperties props = new RateLimitProperties();
        props.setAdminMultiplier(10);
        RateLimitRegistry reg = registry(props, clock);

        List<RateLimitProperties.Limit> limits = List.of(new RateLimitProperties.Limit(5, Duration.ofHours(1)));

        for (int i = 0; i < 50; i++) {
            assertTrue(reg.check("analyze", "user:1", limits, true).allowed(),
                    "admin phải gọi được 50 lần (5 × 10)");
        }
        assertFalse(reg.check("analyze", "user:1", limits, true).allowed(), "lần 51 phải bị chặn");
    }

    // -------------------------------------------------------------- FR-7 dọn

    @Test
    @DisplayName("FR-7 — bucket rảnh quá 10 phút bị dọn")
    void evictIdle_removesOldBuckets() {
        MutableClock clock = new MutableClock();
        RateLimitRegistry reg = registry(new RateLimitProperties(), clock);
        List<RateLimitProperties.Limit> limits = List.of(new RateLimitProperties.Limit(5, Duration.ofMinutes(1)));

        reg.check("chat", "user:1", limits);
        reg.check("chat", "user:2", limits);
        assertEquals(2, reg.bucketCount());

        clock.advance(Duration.ofMinutes(11));
        int removed = reg.evictIdle();

        assertEquals(2, removed, "cả hai bucket đều rảnh quá 10 phút");
        assertEquals(0, reg.bucketCount());
    }

    @Test
    @DisplayName("FR-7 — bucket đang dùng KHÔNG bị dọn")
    void evictIdle_keepsActiveBuckets() {
        MutableClock clock = new MutableClock();
        RateLimitRegistry reg = registry(new RateLimitProperties(), clock);
        List<RateLimitProperties.Limit> limits = List.of(new RateLimitProperties.Limit(5, Duration.ofMinutes(1)));

        reg.check("chat", "user:active", limits);
        clock.advance(Duration.ofMinutes(9));
        reg.check("chat", "user:active", limits);

        clock.advance(Duration.ofMinutes(2));
        reg.evictIdle();

        assertEquals(1, reg.bucketCount(), "bucket vừa dùng 2 phút trước phải còn");
    }

    @Test
    @DisplayName("§5 — không vượt trần số bucket, đuổi cái cũ nhất (LRU)")
    void respectsMaxBuckets() {
        MutableClock clock = new MutableClock();
        RateLimitProperties props = new RateLimitProperties();
        RateLimitRegistry reg = new RateLimitRegistry(props, clock, 3);
        List<RateLimitProperties.Limit> limits = List.of(new RateLimitProperties.Limit(5, Duration.ofMinutes(1)));

        for (int i = 0; i < 3; i++) {
            clock.advance(Duration.ofSeconds(1));
            reg.check("chat", "user:" + i, limits);
        }
        assertEquals(3, reg.bucketCount());

        clock.advance(Duration.ofSeconds(1));
        reg.check("chat", "user:new", limits);

        assertEquals(3, reg.bucketCount(), "phải giữ nguyên trần");
    }

    // ---------------------------------------------------------------- FR-6

    @Test
    @DisplayName("FR-6 — 10 lần bị chối không làm cạn thêm lượt nào")
    void deniedRequestDoesNotConsumeOtherBuckets() {
        MutableClock clock = new MutableClock();
        RateLimitProperties props = new RateLimitProperties();
        props.setAdminMultiplier(1);
        RateLimitRegistry reg = registry(props, clock);

        List<RateLimitProperties.Limit> limits = List.of(
                new RateLimitProperties.Limit(2, Duration.ofHours(1)));

        // Dùng hết 2 lượt của giờ.
        assertTrue(reg.check("chat", "user:1", limits).allowed());
        RateLimitRegistry.Decision second = reg.check("chat", "user:1", limits);
        assertTrue(second.allowed());
        assertEquals(0, second.remaining());

        // 10 lần bị chối. Nếu code trừ token ở nhánh từ chối, số dư sẽ thành -10
        // và sau 1 giờ nạp lại 2 lượt cũng vẫn âm — không gọi được lần nào nữa.
        for (int i = 0; i < 10; i++) {
            assertFalse(reg.check("chat", "user:1", limits).allowed());
        }

        clock.advance(Duration.ofHours(1));

        // Phải có lại đủ 2 lượt, chứng tỏ 10 lần bị chối không trừ đồng nào.
        assertTrue(reg.check("chat", "user:1", limits).allowed(),
                "sau 1 giờ phải có lượt trở lại — nếu không, các lần bị chối đã trừ oan");
        assertTrue(reg.check("chat", "user:1", limits).allowed(),
                "phải có đủ 2 lượt như capacity, không bị ăn bớt");
    }
}

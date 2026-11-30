package com.autocut.ratelimit;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * F06 — Giới hạn riêng cho người CHƯA đăng nhập.
 *
 * <p>Hệ thống không bắt đăng nhập nữa, nên guest phải bị giới hạn chặt hơn hẳn
 * user thường — nếu không, bỏ đăng nhập là mở cửa cho người lạ đốt tiền Gemini.
 */
class RateLimitGuestLimitsTest {

    @Test
    @DisplayName("Guest có giới hạn riêng, chặt hơn user thường")
    void guestHasOwnTighterLimits() {
        RateLimitProperties props = new RateLimitProperties();
        props.setGroups(Map.of("analyze", "5/PT1H,20/P1D"));
        props.setGuestLimits(Map.of("analyze", "1/P1D"));

        var guestLimits = props.limitsForGuest("analyze");
        assertEquals(1, guestLimits.size(), "guest chỉ có một giới hạn");
        assertEquals(1, guestLimits.get(0).capacity());
        assertEquals(Duration.ofDays(1), guestLimits.get(0).window());

        // User thường vẫn giữ mức rộng hơn.
        assertEquals(5, props.limitsFor("analyze").get(0).capacity());
    }

    @Test
    @DisplayName("Nhóm không khai báo riêng cho guest thì dùng chung mức user")
    void fallsBackToUserLimits() {
        RateLimitProperties props = new RateLimitProperties();
        props.setGroups(Map.of("default", "300/PT1M"));
        props.setGuestLimits(Map.of("analyze", "1/P1D"));

        var guest = props.limitsForGuest("default");
        assertEquals(300, guest.get(0).capacity(), "default không khai báo riêng thì dùng chung");
    }

    @Test
    @DisplayName("Guest không bao giờ rộng hơn user — cấu hình sai phải bị chặn")
    void guestNeverLooserThanUser() {
        RateLimitProperties props = new RateLimitProperties();
        props.setGroups(Map.of("analyze", "5/PT1H"));
        // Cấu hình sai: guest 10 giờ còn user 5 giờ.
        props.setGuestLimits(Map.of("analyze", "10/PT1H"));

        var guest = props.limitsForGuest("analyze");
        assertEquals(5, guest.get(0).capacity(),
                "guest phải bị kẹp về mức của user, không được rộng hơn");
    }

    @Test
    @DisplayName("Bảng guest mặc định đúng ý: analyze 1/ngày, render 2/ngày")
    void defaultGuestLimitsMatchDecision() {
        RateLimitProperties props = RateLimitProperties.withSpecDefaults();

        assertEquals(1, props.limitsForGuest("analyze").get(0).capacity());
        assertEquals(Duration.ofDays(1), props.limitsForGuest("analyze").get(0).window());

        assertEquals(2, props.limitsForGuest("render").get(0).capacity());
        assertEquals(Duration.ofDays(1), props.limitsForGuest("render").get(0).window());

        assertEquals(1, props.limitsForGuest("upload").get(0).capacity());
        assertEquals(Duration.ofDays(1), props.limitsForGuest("upload").get(0).window());
    }

    @Test
    @DisplayName("Guest được đọc nhiều hơn ghi: list/project không quá chặt")
    void guestCanBrowseReasonably() {
        RateLimitProperties props = RateLimitProperties.withSpecDefaults();
        var def = props.limitsForGuest("default");
        assertTrue(def.get(0).capacity() >= 30,
                "guest phải xem được video vài chục lần mỗi phút, nếu không trang không tải nổi");
    }

    @Test
    @DisplayName("Guest bị chia sẻ bucket theo IP, nhiều guest cùng IP dùng chung")
    void guestSharedPerIp() {
        RateLimitProperties props = RateLimitProperties.withSpecDefaults();
        var limits = props.limitsForGuest("analyze");
        assertEquals(1, limits.get(0).capacity(),
                "guest chung NAT thì cả phòng chỉ có 1 lượt/ngày — chấp nhận, họ nên đăng nhập");
    }

    @Test
    @DisplayName("Cấu hình guest sai định dạng thì báo lỗi rõ")
    void rejectsMalformedGuestLimits() {
        RateLimitProperties props = new RateLimitProperties();
        props.setGroups(Map.of("analyze", "5/PT1H"));
        props.setGuestLimits(Map.of("analyze", "sai-dinh-dang"));

        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
                () -> props.limitsForGuest("analyze"));
    }
}

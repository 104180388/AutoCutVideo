package com.autocut.ratelimit;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * F06 §6.2 — Cấu hình được bằng properties, không viết cứng trong code.
 *
 * <p>Định dạng giá trị là {@code <số lượt>/<Duration ISO-8601>}, ví dụ
 * {@code 5/PT1H,20/P1D}. Định dạng này chọn vì {@link Duration#parse} đọc được
 * trực tiếp, không phải viết bộ phân tích thời gian riêng.
 */
class RateLimitPropertiesTest {

    @Test
    @DisplayName("Đọc được một giới hạn")
    void parsesSingleLimit() {
        RateLimitProperties props = new RateLimitProperties();
        props.setGroups(java.util.Map.of("analyze", "5/PT1H"));

        var limits = props.limitsFor("analyze");

        assertEquals(1, limits.size());
        assertEquals(5, limits.get(0).capacity());
        assertEquals(Duration.ofHours(1), limits.get(0).window());
    }

    @Test
    @DisplayName("FR-1 — analyze có HAI giới hạn: 5/giờ và 20/ngày")
    void parsesMultipleLimits() {
        RateLimitProperties props = new RateLimitProperties();
        props.setGroups(java.util.Map.of("analyze", "5/PT1H,20/P1D"));

        var limits = props.limitsFor("analyze");

        assertEquals(2, limits.size(), "phải đọc được cả hai giới hạn");
        assertEquals(5, limits.get(0).capacity());
        assertEquals(Duration.ofHours(1), limits.get(0).window());
        assertEquals(20, limits.get(1).capacity());
        assertEquals(Duration.ofDays(1), limits.get(1).window());
    }

    @Test
    @DisplayName("Khoảng trắng thừa không làm hỏng cấu hình")
    void ignoresWhitespace() {
        RateLimitProperties props = new RateLimitProperties();
        props.setGroups(java.util.Map.of("chat", " 30 / PT1M , 300 / P1D "));

        var limits = props.limitsFor("chat");

        assertEquals(2, limits.size());
        assertEquals(30, limits.get(0).capacity());
        assertEquals(300, limits.get(1).capacity());
    }

    @Test
    @DisplayName("Nhóm chưa khai báo thì trả về rỗng, không nổ")
    void unknownGroupReturnsEmpty() {
        RateLimitProperties props = new RateLimitProperties();
        props.setGroups(java.util.Map.of("analyze", "5/PT1H"));

        assertTrue(props.limitsFor("khong-ton-tai").isEmpty());
    }

    @Test
    @DisplayName("Cấu hình sai phải báo lỗi rõ ràng, không im lặng bỏ qua")
    void rejectsMalformedValues() {
        RateLimitProperties props = new RateLimitProperties();

        props.setGroups(java.util.Map.of("a", "5"));
        assertThrows(IllegalArgumentException.class, () -> props.limitsFor("a"),
                "thiếu dấu / thì phải báo lỗi");

        props.setGroups(java.util.Map.of("b", "nam/PT1H"));
        assertThrows(IllegalArgumentException.class, () -> props.limitsFor("b"),
                "số lượt không phải số thì phải báo lỗi");

        props.setGroups(java.util.Map.of("c", "5/khong-phai-duration"));
        assertThrows(IllegalArgumentException.class, () -> props.limitsFor("c"),
                "khoảng thời gian sai định dạng thì phải báo lỗi");

        props.setGroups(java.util.Map.of("d", "0/PT1H"));
        assertThrows(IllegalArgumentException.class, () -> props.limitsFor("d"),
                "0 lượt là cấu hình vô nghĩa");

        props.setGroups(java.util.Map.of("e", "5/PT0S"));
        assertThrows(IllegalArgumentException.class, () -> props.limitsFor("e"),
                "cửa sổ 0 giây là cấu hình vô nghĩa");
    }

    @Test
    @DisplayName("FR-4 — ADMIN được nhân giới hạn, mặc định 10 lần")
    void adminMultiplierDefaultsToTen() {
        RateLimitProperties props = new RateLimitProperties();
        assertEquals(10, props.getAdminMultiplier());
    }

    @Test
    @DisplayName("FR-1 — nhóm exempt mặc định là hooks thanh toán")
    void hooksExemptByDefault() {
        RateLimitProperties props = new RateLimitProperties();
        assertTrue(props.isExempt("/api/v1/hooks/vnpay"),
                "callback VNPay không được nhận 429, vì bên gọi sẽ thử lại và làm chậm xác nhận");
        assertTrue(props.isExempt("/api/v1/hooks/stripe"));
        assertTrue(props.isExempt("/api/v1/hooks/telegram"));
    }

    @Test
    @DisplayName("Đường dẫn không nằm trong exempt thì không được miễn")
    void nonExemptPathsAreLimited() {
        RateLimitProperties props = new RateLimitProperties();
        assertTrue(!props.isExempt("/api/video/analyze"));
        assertTrue(!props.isExempt("/api/v1/auth/login"));
        assertTrue(!props.isExempt("/api/v1/hooks-khong-phai"));
    }

    @Test
    @DisplayName("Mặc định bật, và đọc được công tắc tắt")
    void enabledFlag() {
        RateLimitProperties props = new RateLimitProperties();
        assertTrue(props.isEnabled(), "mặc định phải bật");

        props.setEnabled(false);
        assertTrue(!props.isEnabled());
    }

    @Test
    @DisplayName("FR-1 — bảng giới hạn mặc định khớp spec")
    void defaultGroupsMatchSpec() {
        RateLimitProperties props = RateLimitProperties.withSpecDefaults();

        assertEquals(30, props.limitsFor("login").get(0).capacity());
        assertEquals(Duration.ofMinutes(1), props.limitsFor("login").get(0).window());

        assertEquals(120, props.limitsFor("refresh").get(0).capacity());

        assertEquals(10, props.limitsFor("upload").get(0).capacity());
        assertEquals(Duration.ofHours(1), props.limitsFor("upload").get(0).window());

        assertEquals(2, props.limitsFor("analyze").size(), "analyze có cả giờ và ngày");
        assertEquals(5, props.limitsFor("analyze").get(0).capacity());
        assertEquals(20, props.limitsFor("analyze").get(1).capacity());

        assertEquals(2, props.limitsFor("chat").size());
        assertEquals(30, props.limitsFor("chat").get(0).capacity());
        assertEquals(300, props.limitsFor("chat").get(1).capacity());

        assertEquals(20, props.limitsFor("render").get(0).capacity());
        assertEquals(300, props.limitsFor("default").get(0).capacity());
    }
}

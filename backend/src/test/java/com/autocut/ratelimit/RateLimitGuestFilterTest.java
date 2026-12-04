package com.autocut.ratelimit;

import com.autocut.auth.AuthPrincipal;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * F06 — Guest (chưa đăng nhập) bị giới hạn chặt hơn hẳn user đã đăng nhập.
 *
 * <p>Hệ thống không bắt đăng nhập nữa, nên đây là hàng rào duy nhất giữa người
 * lạ và hoá đơn Gemini.
 */
class RateLimitGuestFilterTest {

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

    private MutableClock clock;
    private RateLimitProperties props;
    private RateLimitRegistry registry;
    private RateLimitFilter filter;

    @BeforeEach
    void setUp() {
        clock = new MutableClock();
        props = new RateLimitProperties();
        Map<String, String> groups = new LinkedHashMap<>();
        groups.put("analyze", "5/PT1H");
        groups.put("render", "20/PT1H");
        groups.put("default", "300/PT1M");
        props.setGroups(groups);

        Map<String, String> guest = new LinkedHashMap<>();
        guest.put("analyze", "1/P1D");
        guest.put("render", "2/P1D");
        props.setGuestLimits(guest);

        registry = new RateLimitRegistry(props, clock);
        filter = new RateLimitFilter(props, registry, new RateLimitGroupResolver(), clock);
    }

    @AfterEach
    void clear() {
        SecurityContextHolder.clearContext();
    }

    private MockHttpServletResponse anon(String method, String uri) throws Exception {
        SecurityContextHolder.clearContext();
        MockHttpServletRequest req = new MockHttpServletRequest(method, uri);
        req.setRemoteAddr("203.0.113.50");
        MockHttpServletResponse res = new MockHttpServletResponse();
        filter.doFilter(req, res, new MockFilterChain());
        return res;
    }

    private MockHttpServletResponse asUser(String method, String uri, long uid) throws Exception {
        AuthPrincipal p = new AuthPrincipal(uid, "u" + uid + "@x.vn", "INSTRUCTOR", false, "jti" + uid);
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(
                        p, null, List.of(new SimpleGrantedAuthority("ROLE_INSTRUCTOR"))));
        MockHttpServletRequest req = new MockHttpServletRequest(method, uri);
        req.setRemoteAddr("203.0.113.50");
        MockHttpServletResponse res = new MockHttpServletResponse();
        filter.doFilter(req, res, new MockFilterChain());
        return res;
    }

    @Test
    @DisplayName("Guest gọi analyze lần thứ 2 trong ngày thì bị chặn (1/ngày)")
    void guestAnalyzeBlockedOnSecondCall() throws Exception {
        assertEquals(200, anon("POST", "/api/video/analyze").getStatus(),
                "lần đầu của guest phải qua");

        MockHttpServletResponse denied = anon("POST", "/api/video/analyze");
        assertEquals(429, denied.getStatus(), "lần thứ 2 phải bị chặn");
    }

    @Test
    @DisplayName("Guest bị chặn nhưng user đăng nhập vẫn được — bucket tách riêng")
    void loggedInUserNotAffectedByGuestLimit() throws Exception {
        anon("POST", "/api/video/analyze");
        assertEquals(429, anon("POST", "/api/video/analyze").getStatus(), "guest đã cạn");

        // Cùng IP, nhưng đã đăng nhập.
        assertEquals(200, asUser("POST", "/api/video/analyze", 1).getStatus(),
                "user đăng nhập phải có bucket riêng, không bị guest ăn hết");
    }

    @Test
    @DisplayName("User đăng nhập được 5/giờ, không phải 1/ngày")
    void loggedInUserGetsUserLimits() throws Exception {
        for (int i = 0; i < 5; i++) {
            assertEquals(200, asUser("POST", "/api/video/analyze", 7).getStatus(),
                    "user phải gọi được 5 lần theo mức của mình");
        }
        assertEquals(429, asUser("POST", "/api/video/analyze", 7).getStatus());
    }

    @Test
    @DisplayName("Guest render 2/ngày: lần 3 bị chặn")
    void guestRenderBlockedOnThirdCall() throws Exception {
        assertEquals(200, anon("POST", "/api/video/render").getStatus());
        assertEquals(200, anon("POST", "/api/video/render").getStatus());
        assertEquals(429, anon("POST", "/api/video/render").getStatus(),
                "guest chỉ được 2 lượt render mỗi ngày");
    }

    @Test
    @DisplayName("Guest vẫn đọc được vài trăm lần mỗi phút để trang tải nổi")
    void guestCanStillBrowse() throws Exception {
        for (int i = 0; i < 50; i++) {
            assertEquals(200, anon("GET", "/api/video/list").getStatus(),
                    "lượt " + (i + 1) + ": guest phải xem được, nếu không trang trắng");
        }
    }

    @Test
    @DisplayName("429 của guest nói rõ là hết lượt trong ngày")
    void guestMessageMentionsTimeout() throws Exception {
        anon("POST", "/api/video/analyze");
        MockHttpServletResponse res = anon("POST", "/api/video/analyze");

        assertEquals(429, res.getStatus());
        String body = res.getContentAsString();
        assertTrue(body.contains("RATE_LIMITED"), "phải có mã lỗi, thực tế: " + body);
        assertTrue(Long.parseLong(res.getHeader("Retry-After")) > 3600,
                "hết lượt ngày thì phải chờ hàng giờ, thực tế: " + res.getHeader("Retry-After"));
    }

    @Test
    @DisplayName("Đăng nhập xong thì thoát khỏi giới hạn guest ngay")
    void loginLiftsGuestLimit() throws Exception {
        anon("POST", "/api/video/analyze");
        assertEquals(429, anon("POST", "/api/video/analyze").getStatus(), "guest đã cạn");

        // Đăng nhập, cùng IP: chuyển sang bucket theo userId.
        assertEquals(200, asUser("POST", "/api/video/analyze", 42).getStatus(),
                "đăng nhập là hết bị giới hạn guest");
    }
}

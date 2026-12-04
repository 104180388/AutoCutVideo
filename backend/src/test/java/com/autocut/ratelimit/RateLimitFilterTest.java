package com.autocut.ratelimit;

import com.autocut.auth.AuthPrincipal;
import jakarta.servlet.FilterChain;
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
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * F06 FR-1…FR-7 — hành vi qua đúng tầng HTTP của filter.
 *
 * <p>Dùng {@code MockHttpServletRequest} + {@code MockFilterChain} thật, không
 * mock filter, để chắc chắn header, status và việc dừng chuỗi filter đều đúng.
 */
class RateLimitFilterTest {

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
    private RateLimitGroupResolver resolver;
    private RateLimitFilter filter;

    @BeforeEach
    void setUp() {
        clock = new MutableClock();
        props = new RateLimitProperties();
        props.setGroups(Map.of(
                "analyze", "5/PT1H,20/P1D",
                "chat", "3/PT1M",
                "login", "30/PT1M",
                "refresh", "120/PT1M"
        ));
        props.setExemptPaths(List.of("/api/v1/hooks/**"));
        registry = new RateLimitRegistry(props, clock);
        resolver = new RateLimitGroupResolver();
        filter = new RateLimitFilter(props, registry, resolver, clock);
    }

    @AfterEach
    void clearContext() {
        SecurityContextHolder.clearContext();
    }

    private void authenticateAs(String role, long userId) {
        AuthPrincipal principal = new AuthPrincipal(userId, "u" + userId + "@x.vn", role, false, "jti-" + userId);
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(
                        principal, null, List.of(new SimpleGrantedAuthority("ROLE_" + role))));
    }

    private MockHttpServletResponse run(String method, String uri) throws Exception {
        MockHttpServletRequest req = new MockHttpServletRequest(method, uri);
        req.setRemoteAddr("203.0.113.7");
        MockHttpServletResponse res = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();
        filter.doFilter(req, res, chain);
        // Ghi lại chuỗi có bị dừng hay không để test kiểm tra được.
        res.setHeader("X-Test-Chain-Ran", chain.getRequest() != null ? "yes" : "no");
        return res;
    }

    // ------------------------------------------------------------- AC-1

    @Test
    @DisplayName("AC-1 — analyze lần thứ 6 trong 1 giờ nhận 429 và Retry-After > 0")
    void analyzeSixthCallIsRejected() throws Exception {
        authenticateAs("INSTRUCTOR", 1);

        for (int i = 0; i < 5; i++) {
            MockHttpServletResponse res = run("POST", "/api/video/analyze");
            assertEquals(200, res.getStatus(), "lần " + (i + 1) + " phải qua");
        }

        MockHttpServletResponse denied = run("POST", "/api/video/analyze");
        assertEquals(429, denied.getStatus());
        assertTrue(Long.parseLong(denied.getHeader("Retry-After")) > 0,
                "phải có Retry-After > 0");
    }

    @Test
    @DisplayName("AC-1 — 429 có body đúng FR-3")
    void rejectedBodyMatchesSpec() throws Exception {
        authenticateAs("INSTRUCTOR", 1);
        for (int i = 0; i < 5; i++) {
            run("POST", "/api/video/analyze");
        }

        MockHttpServletResponse res = run("POST", "/api/video/analyze");
        String body = res.getContentAsString();

        assertTrue(body.contains("\"code\":\"RATE_LIMITED\"") || body.contains("\"code\" : \"RATE_LIMITED\""),
                "body phải có mã RATE_LIMITED, thực tế: " + body);
        assertTrue(body.contains("analyze"), "body phải nêu nhóm, thực tế: " + body);
        assertTrue(body.contains("retryAfterSeconds"), "body phải có retryAfterSeconds, thực tế: " + body);
    }

    @Test
    @DisplayName("FR-2 — response được phép vẫn có header X-RateLimit-*")
    void allowedResponseHasHeaders() throws Exception {
        authenticateAs("INSTRUCTOR", 1);

        MockHttpServletResponse res = run("POST", "/api/video/analyze");

        assertEquals("5", res.getHeader("X-RateLimit-Limit"));
        assertEquals("4", res.getHeader("X-RateLimit-Remaining"));
        assertTrue(Long.parseLong(res.getHeader("X-RateLimit-Reset")) > 0);
    }

    // ------------------------------------------------------------- AC-2

    @Test
    @DisplayName("AC-2 — user A bị chặn, user B vẫn được 200")
    void otherUserUnaffected() throws Exception {
        authenticateAs("INSTRUCTOR", 1);
        for (int i = 0; i < 6; i++) {
            run("POST", "/api/video/analyze");
        }

        authenticateAs("INSTRUCTOR", 2);
        assertEquals(200, run("POST", "/api/video/analyze").getStatus());
    }

    // ------------------------------------------------------------- AC-3

    @Test
    @DisplayName("AC-3 — login cạn nhưng refresh vẫn qua (khác nhóm)")
    void loginAndRefreshAreSeparate() throws Exception {
        // Chưa đăng nhập: khoá theo IP.
        for (int i = 0; i < 30; i++) {
            assertEquals(200, run("POST", "/api/v1/auth/login").getStatus());
        }
        assertEquals(429, run("POST", "/api/v1/auth/login").getStatus());

        assertEquals(200, run("POST", "/api/v1/auth/refresh").getStatus(),
                "refresh phải khác bucket với login");
    }

    // ------------------------------------------------------------- AC-6

    @Test
    @DisplayName("AC-6 — tắt thì không 429 và không có header rate limit")
    void disabledMeansNoLimits() throws Exception {
        props.setEnabled(false);
        authenticateAs("INSTRUCTOR", 1);

        for (int i = 0; i < 20; i++) {
            MockHttpServletResponse res = run("POST", "/api/video/analyze");
            assertEquals(200, res.getStatus());
            assertEquals(null, res.getHeader("X-RateLimit-Limit"), "không được gắn header");
        }
    }

    // ------------------------------------------------------------- AC-9

    @Test
    @DisplayName("AC-9 — hooks không bao giờ 429 và không có header")
    void hooksAreNeverLimited() throws Exception {
        for (int i = 0; i < 500; i++) {
            MockHttpServletResponse res = run("POST", "/api/v1/hooks/vnpay");
            assertEquals(200, res.getStatus());
        }
        MockHttpServletResponse res = run("POST", "/api/v1/hooks/vnpay");
        assertEquals(null, res.getHeader("X-RateLimit-Limit"));
    }

    // ------------------------------------------------------------- AC-5

    @Test
    @DisplayName("AC-5 — không tin X-Forwarded-For khi chưa cấu hình proxy tin cậy")
    void spoofedForwardedForIgnored() throws Exception {
        // Bắn 40 lần, mỗi lần một X-Forwarded-For khác nhau. Nếu filter tin header
        // thì mỗi lần là một IP mới và không bao giờ bị chặn.
        int limited = 0;
        for (int i = 0; i < 40; i++) {
            MockHttpServletRequest req = new MockHttpServletRequest("POST", "/api/v1/auth/login");
            req.setRemoteAddr("203.0.113.7");
            req.addHeader("X-Forwarded-For", "1.2.3." + i);
            MockHttpServletResponse res = new MockHttpServletResponse();
            filter.doFilter(req, res, new MockFilterChain());
            if (res.getStatus() == 429) limited++;
        }

        assertTrue(limited > 0,
                "phải có request bị chặn, nghĩa là header giả KHÔNG được tin");
    }

    @Test
    @DisplayName("Bật proxy tin cậy thì đọc X-Forwarded-For")
    void trustedProxyReadsForwardedFor() throws Exception {
        props.setTrustForwardedFor(true);

        int allowed = 0;
        for (int i = 0; i < 30; i++) {
            MockHttpServletRequest req = new MockHttpServletRequest("POST", "/api/v1/auth/login");
            req.setRemoteAddr("10.0.0.1"); // IP của proxy, dùng chung cho mọi người
            req.addHeader("X-Forwarded-For", "198.51.100." + i);
            MockHttpServletResponse res = new MockHttpServletResponse();
            filter.doFilter(req, res, new MockFilterChain());
            if (res.getStatus() == 200) allowed++;
        }

        assertEquals(30, allowed, "mỗi IP thật có 30 lượt, tất cả phải qua");
    }

    // ------------------------------------------------------------- FR-4

    @Test
    @DisplayName("FR-4 — ADMIN được nhân 10 lần")
    void adminGetsTenTimesLimit() throws Exception {
        authenticateAs("ADMIN", 99);

        for (int i = 0; i < 50; i++) {
            assertEquals(200, run("POST", "/api/video/analyze").getStatus(),
                    "admin phải gọi được 50 lần (5 × 10)");
        }
        assertEquals(429, run("POST", "/api/video/analyze").getStatus());
    }

    // ------------------------------------------------------------- FR-6

    @Test
    @DisplayName("FR-6 — bị chối nhiều lần không làm mất lượt sau khi hồi")
    void deniedDoesNotConsume() throws Exception {
        authenticateAs("INSTRUCTOR", 1);
        for (int i = 0; i < 5; i++) {
            run("POST", "/api/video/analyze");
        }
        for (int i = 0; i < 20; i++) {
            assertEquals(429, run("POST", "/api/video/analyze").getStatus());
        }

        clock.advance(Duration.ofHours(1));

        assertEquals(200, run("POST", "/api/video/analyze").getStatus(),
                "sau 1 giờ phải có lượt trở lại");
    }

    // ---------------------------------------------------------- chuỗi filter

    @Test
    @DisplayName("Bị chặn thì KHÔNG chạy tiếp chuỗi filter")
    void deniedStopsChain() throws Exception {
        authenticateAs("INSTRUCTOR", 1);
        for (int i = 0; i < 5; i++) {
            run("POST", "/api/video/analyze");
        }

        MockHttpServletRequest req = new MockHttpServletRequest("POST", "/api/video/analyze");
        req.setRemoteAddr("203.0.113.7");
        MockHttpServletResponse res = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        filter.doFilter(req, res, chain);

        assertEquals(429, res.getStatus());
        assertEquals(null, chain.getRequest(),
                "chuỗi filter không được chạy tiếp khi đã trả 429");
    }

    @Test
    @DisplayName("Được phép thì chạy tiếp chuỗi filter")
    void allowedContinuesChain() throws Exception {
        authenticateAs("INSTRUCTOR", 1);

        MockHttpServletRequest req = new MockHttpServletRequest("POST", "/api/video/analyze");
        req.setRemoteAddr("203.0.113.7");
        MockHttpServletResponse res = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        filter.doFilter(req, res, chain);

        assertTrue(res.getStatus() == 200);
        assertTrue(chain.getRequest() != null, "chuỗi filter phải được chạy tiếp");
    }

    // ---------------------------------------------------------- OPTIONS

    @Test
    @DisplayName("Preflight OPTIONS không bị đếm lượt")
    void optionsIsNotCounted() throws Exception {
        // Trình duyệt gửi preflight cho mỗi request POST; đếm nó sẽ khiến người
        // dùng thật bị chặn sớm gấp đôi.
        for (int i = 0; i < 50; i++) {
            run("OPTIONS", "/api/video/analyze");
        }
        authenticateAs("INSTRUCTOR", 1);
        assertEquals(200, run("POST", "/api/video/analyze").getStatus(),
                "OPTIONS không được ăn vào hạn mức analyze");
    }

    @Test
    @DisplayName("Nhóm default áp cho đường dẫn không khai báo")
    void defaultGroupApplies() throws Exception {
        props.setGroups(Map.of("default", "2/PT1M"));
        registry = new RateLimitRegistry(props, clock);
        filter = new RateLimitFilter(props, registry, resolver, clock);
        authenticateAs("INSTRUCTOR", 1);

        assertEquals(200, run("GET", "/api/video/list").getStatus());
        assertEquals(200, run("GET", "/api/video/list").getStatus());
        assertEquals(429, run("GET", "/api/video/list").getStatus());
    }

    @Test
    @DisplayName("Nhóm có trong cấu hình nhưng chưa khai báo giới hạn thì cho qua")
    void groupWithoutLimitsPasses() throws Exception {
        props.setGroups(Map.of("chat", "3/PT1M"));
        registry = new RateLimitRegistry(props, clock);
        filter = new RateLimitFilter(props, registry, resolver, clock);
        authenticateAs("INSTRUCTOR", 1);

        // analyze không có trong cấu hình -> không giới hạn.
        for (int i = 0; i < 20; i++) {
            assertEquals(200, run("POST", "/api/video/analyze").getStatus());
        }
    }

    @Test
    @DisplayName("IP trong allowlist được bỏ qua giới hạn theo IP")
    void allowlistedIpBypassesIpLimits() throws Exception {
        props.setIpAllowlist(List.of("203.0.113.7"));
        registry = new RateLimitRegistry(props, clock);
        filter = new RateLimitFilter(props, registry, resolver, clock);

        for (int i = 0; i < 50; i++) {
            assertEquals(200, run("POST", "/api/v1/auth/login").getStatus(),
                    "IP trong allowlist không bị giới hạn ở nhóm login");
        }
    }
}

package com.autocut.ratelimit;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * F06 FR-1 / §8 — Xác định nhóm của một request.
 *
 * <p>Tách khỏi filter để test không cần MockMvc và để ba cái bẫy dưới đây có chỗ
 * chốt riêng, vì sai một cái là người dùng thật bị chặn oan:
 * <ul>
 *   <li>{@code /refresh} KHÔNG được gộp vào nhóm {@code login} — mỗi tab đang mở
 *       đều refresh, gộp lại thì đầu giờ học cả lớp chung một IP NAT bị đá ra.</li>
 *   <li>{@code /hooks/**} phải được miễn hoàn toàn — trả 429 cho VNPay chỉ làm
 *       chậm xác nhận thanh toán.</li>
 *   <li>{@code /share/**} khoá theo IP vì người xem là ẩn danh.</li>
 * </ul>
 */
class RateLimitGroupResolverTest {

    private final RateLimitGroupResolver resolver = new RateLimitGroupResolver();

    @Test
    @DisplayName("AC-3 — /refresh không thuộc nhóm login")
    void refreshNotInLoginGroup() {
        assertEquals("login", resolver.resolve("POST", "/api/v1/auth/login"));
        assertEquals("refresh", resolver.resolve("POST", "/api/v1/auth/refresh"));
    }

    @Test
    @DisplayName("AC-3 — /refresh và /login khoá khác nhau nên không chặn lẫn nhau")
    void loginAndRefreshAreIndependentGroups() {
        String loginGroup = resolver.resolve("POST", "/api/v1/auth/login");
        String refreshGroup = resolver.resolve("POST", "/api/v1/auth/refresh");

        assertEquals(false, loginGroup.equals(refreshGroup),
                "gộp hai nhóm này sẽ khiến cả lớp chung IP NAT bị đá ra khi mở nhiều tab");
    }

    @Test
    @DisplayName("FR-1 — /auth/tickets cũng tách riêng, khoá theo user")
    void ticketsAreOwnGroup() {
        assertEquals("ticket", resolver.resolve("POST", "/api/v1/auth/tickets"));
    }

    @Test
    @DisplayName("FR-1 — upload-sample thuộc nhóm upload")
    void uploadSampleIsUploadGroup() {
        assertEquals("upload", resolver.resolve("POST", "/api/video/upload-sample"));
    }

    @Test
    @DisplayName("FR-1 — analyze và render là hai nhóm riêng")
    void analyzeAndRender() {
        assertEquals("analyze", resolver.resolve("POST", "/api/video/analyze"));
        assertEquals("render", resolver.resolve("POST", "/api/video/render"));
        assertEquals("render", resolver.resolve("POST", "/api/video/cut"));
        assertEquals("render", resolver.resolve("POST", "/api/video/concat"));
        assertEquals("render", resolver.resolve("POST", "/api/video/merge-clips"));
    }

    @Test
    @DisplayName("AC-9 — hooks được miễn, không thuộc nhóm nào")
    void hooksExempt() {
        assertNull(resolver.resolve("POST", "/api/v1/hooks/vnpay"));
        assertNull(resolver.resolve("POST", "/api/v1/hooks/stripe"));
        assertNull(resolver.resolve("POST", "/api/v1/hooks/telegram"));
    }

    @Test
    @DisplayName("FR-1 — share khoá theo IP vì người xem ẩn danh")
    void sharePrefixIsIpKeyed() {
        assertEquals("share", resolver.resolve("GET", "/api/v1/share/abc123"));
        assertEquals(RateLimitGroupResolver.KeyType.IP, resolver.keyTypeFor("share"));
    }

    @Test
    @DisplayName("FR-1 — ext khoá theo API key")
    void extIsApiKeyed() {
        assertEquals("ext", resolver.resolve("GET", "/api/ext/v1/projects"));
        assertEquals(RateLimitGroupResolver.KeyType.API_KEY, resolver.keyTypeFor("ext"));
    }

    @Test
    @DisplayName("Nhóm còn lại rơi vào default")
    void everythingElseIsDefault() {
        assertEquals("default", resolver.resolve("GET", "/api/video/list"));
        assertEquals("default", resolver.resolve("GET", "/api/video/project"));
        assertEquals("default", resolver.resolve("POST", "/api/video/save"));
    }

    @Test
    @DisplayName("AC-8 — request xin URL từng khúc của phiên upload tính vào default, không phải upload")
    void uploadPartsInDefaultGroup() {
        // F11 chưa làm, nhưng chốt trước hành vi: một tệp 5 GB có hàng trăm khúc,
        // nếu tính vào nhóm upload 10/giờ thì upload hợp lệ sẽ bị chặn giữa đường.
        assertEquals("default", resolver.resolve("POST", "/api/v1/uploads/abc/parts"));
        assertEquals("default", resolver.resolve("PUT", "/api/v1/uploads/abc/parts/1"));
        assertEquals("default", resolver.resolve("POST", "/api/v1/uploads/abc/complete"));
    }

    @Test
    @DisplayName("Path có đuôi /// hoặc query không làm sai nhóm")
    void normalizesTrailingSlashAndQuery() {
        assertEquals("analyze", resolver.resolve("POST", "/api/video/analyze/"));
        assertEquals("analyze", resolver.resolve("POST", "/api/video/analyze?x=1"));
        assertEquals("default", resolver.resolve("POST", ""), "uri rỗng phải về default");
        assertEquals("default", resolver.resolve("POST", null), "uri null phải về default");
    }

    @Test
    @DisplayName("Method không đúng thì không rơi vào nhóm POST")
    void methodMatters() {
        assertEquals("default", resolver.resolve("GET", "/api/video/analyze"),
                "analyze là POST, GET cùng đường dẫn không phải analyze");
    }

    @Test
    @DisplayName("FR-1 — nhóm login chỉ áp cho POST, OAuth authorize là GET")
    void oauthAuthorizeIsLoginGroup() {
        assertEquals("login", resolver.resolve("GET", "/api/v1/auth/oauth2/authorize/google"));
    }

    @Test
    @DisplayName("Nhóm không xác định được key type thì mặc định theo user")
    void unknownGroupDefaultsToUser() {
        assertEquals(RateLimitGroupResolver.KeyType.USER, resolver.keyTypeFor("analyze"));
        assertEquals(RateLimitGroupResolver.KeyType.USER, resolver.keyTypeFor("khong-ton-tai"));
    }
}

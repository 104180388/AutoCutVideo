package com.autocut.ratelimit;

import com.autocut.auth.AuthPrincipal;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * F06 — áp giới hạn tần suất cho mọi request API.
 *
 * <p>Đặt <b>sau</b> {@code JwtAuthFilter} và {@code TicketAuthFilter} trong chuỗi
 * của Spring Security, vì cần biết người gọi là ai mới chọn được khoá theo userId;
 * đặt trước thì mọi request đều bị coi là ẩn danh và khoá theo IP.
 *
 * <p>Khoá theo nhóm:
 * <ul>
 *   <li>{@code login}, {@code refresh}, {@code share} → theo IP (người gọi có thể
 *       chưa đăng nhập).</li>
 *   <li>{@code ext} → theo API key.</li>
 *   <li>còn lại → theo userId, chưa đăng nhập thì theo IP.</li>
 * </ul>
 */
@Component
public class RateLimitFilter extends OncePerRequestFilter {

    static final String HEADER_LIMIT = "X-RateLimit-Limit";
    static final String HEADER_REMAINING = "X-RateLimit-Remaining";
    static final String HEADER_RESET = "X-RateLimit-Reset";
    static final String HEADER_RETRY_AFTER = "Retry-After";

    /** Thông báo tiếng Việt theo nhóm, để người dùng hiểu mình vừa hết cái gì. */
    private static final Map<String, String> GROUP_MESSAGES = Map.of(
            "analyze", "Bạn đã dùng hết lượt phân tích AI. Thử lại sau %s.",
            "chat", "Bạn đã gửi quá nhiều tin nhắn. Thử lại sau %s.",
            "upload", "Bạn đã tải lên quá nhiều video. Thử lại sau %s.",
            "render", "Bạn đã dùng hết lượt xuất video. Thử lại sau %s.",
            "login", "Bạn đã thử đăng nhập quá nhiều lần. Thử lại sau %s.",
            "refresh", "Phiên đang được làm mới quá thường xuyên. Thử lại sau %s.",
            "default", "Bạn đã gửi quá nhiều yêu cầu. Thử lại sau %s."
    );

    private final RateLimitProperties properties;
    private final RateLimitRegistry registry;
    private final RateLimitGroupResolver resolver;
    private final Clock clock;
    private final ObjectMapper json = new ObjectMapper();

    public RateLimitFilter(
            RateLimitProperties properties,
            RateLimitRegistry registry,
            RateLimitGroupResolver resolver,
            Clock clock) {
        this.properties = properties;
        this.registry = registry;
        this.resolver = resolver;
        this.clock = clock;
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain) throws ServletException, IOException {

        if (!properties.isEnabled()) {
            filterChain.doFilter(request, response);
            return;
        }

        // Trình duyệt gửi preflight OPTIONS trước mỗi POST. Đếm nó thì người dùng
        // thật bị chặn sớm gấp đôi, và nó không tốn tài nguyên gì của máy chủ.
        if ("OPTIONS".equalsIgnoreCase(request.getMethod())) {
            filterChain.doFilter(request, response);
            return;
        }

        String uri = normalize(request);
        if (properties.isExempt(uri)) {
            filterChain.doFilter(request, response);
            return;
        }

        String group = resolver.resolve(request.getMethod(), uri);
        if (group == null) {
            filterChain.doFilter(request, response);
            return;
        }

        RateLimitGroupResolver.KeyType keyType = resolver.keyTypeFor(group);
        String ip = clientIp(request);
        if (keyType == RateLimitGroupResolver.KeyType.IP && properties.isIpAllowed(ip)) {
            filterChain.doFilter(request, response);
            return;
        }

        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        AuthPrincipal principal = principalOf(auth);
        boolean admin = principal != null && "ADMIN".equalsIgnoreCase(principal.role());

        // Người chưa đăng nhập dùng bảng giới hạn RIÊNG, chặt hơn hẳn (analyze 1/ngày,
        // render 2/ngày). Hệ thống không bắt đăng nhập nên đây là hàng rào duy nhất
        // giữa người lạ và hoá đơn Gemini.
        boolean guest = principal == null && keyType == RateLimitGroupResolver.KeyType.USER;
        List<RateLimitProperties.Limit> limits =
                guest ? properties.limitsForGuest(group) : properties.limitsFor(group);
        if (limits.isEmpty()) {
            filterChain.doFilter(request, response);
            return;
        }

        String key = buildKey(keyType, principal, ip);

        RateLimitRegistry.Decision decision = registry.check(group, key, limits, admin);

        if (!decision.allowed()) {
            writeRateLimited(request, response, group, decision);
            return;
        }

        // Header phải gắn TRƯỚC khi controller chạy, vì controller có thể tự đặt
        // header riêng; đặt ở đây để mọi response của nhóm đều có ba header này.
        response.setHeader(HEADER_LIMIT, String.valueOf(decision.limit()));
        response.setHeader(HEADER_REMAINING, String.valueOf(decision.remaining()));
        response.setHeader(HEADER_RESET, String.valueOf(decision.resetEpochSeconds()));

        filterChain.doFilter(request, response);
    }

    // --------------------------------------------------------------- nội bộ

    /**
     * Đường dẫn không có context path và không có query. Repository/RSQL dùng
     * {@code ;} cũng bị cắt vì nó không đổi nhóm.
     */
    private static String normalize(HttpServletRequest request) {
        String uri = request.getRequestURI();
        String ctx = request.getContextPath();
        if (ctx != null && !ctx.isEmpty() && uri.startsWith(ctx)) {
            uri = uri.substring(ctx.length());
        }
        return RateLimitGroupResolver.normalize(uri);
    }

    private static AuthPrincipal principalOf(Authentication auth) {
        if (auth == null || !auth.isAuthenticated()) {
            return null;
        }
        Object p = auth.getPrincipal();
        return p instanceof AuthPrincipal ap ? ap : null;
    }

    private static String buildKey(RateLimitGroupResolver.KeyType type, AuthPrincipal principal, String ip) {
        return switch (type) {
            case USER -> principal != null ? "user:" + principal.userId() : "ip:" + ip;
            case IP -> "ip:" + ip;
            case API_KEY -> "ext:" + (principal != null ? String.valueOf(principal.userId()) : ip);
        };
    }

    /**
     * Lấy IP người gọi.
     *
     * <p>Chỉ đọc {@code X-Forwarded-For} khi {@code autocut.ratelimit.trust-forwarded-for=true}.
     * Mặc định KHÔNG tin: tin mà cấu hình sai thì client tự đặt header và vượt
     * giới hạn bằng cách đổi giá trị mỗi request (AC-5).
     */
    private String clientIp(HttpServletRequest request) {
        if (properties.isTrustForwardedFor()) {
            String forwarded = request.getHeader("X-Forwarded-For");
            if (forwarded != null) {
                for (String part : forwarded.split(",")) {
                    String candidate = part.trim();
                    if (!candidate.isEmpty()) {
                        return candidate;
                    }
                }
            }
        }
        String remote = request.getRemoteAddr();
        return remote == null || remote.isBlank() ? "unknown" : remote;
    }

    private void writeRateLimited(
            HttpServletRequest request,
            HttpServletResponse response,
            String group,
            RateLimitRegistry.Decision decision) throws IOException {

        long retry = Math.max(1, decision.retryAfterSeconds());
        response.setStatus(HttpStatus.TOO_MANY_REQUESTS.value());
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setHeader(HEADER_RETRY_AFTER, String.valueOf(retry));
        response.setHeader(HEADER_LIMIT, String.valueOf(decision.limit()));
        response.setHeader(HEADER_REMAINING, "0");
        response.setHeader(HEADER_RESET, String.valueOf(decision.resetEpochSeconds()));
        // Cho phép trình duyệt đọc các header này khi gọi cross-origin.
        response.setHeader("Access-Control-Expose-Headers",
                HEADER_LIMIT + ", " + HEADER_REMAINING + ", " + HEADER_RESET + ", " + HEADER_RETRY_AFTER);

        Map<String, Object> details = new LinkedHashMap<>();
        details.put("group", group);
        details.put("retryAfterSeconds", retry);

        Map<String, Object> error = new LinkedHashMap<>();
        error.put("code", "RATE_LIMITED");
        error.put("message", messageFor(group, retry));
        error.put("details", details);

        json.writeValue(response.getWriter(), Map.of("error", error));
    }

    private static String messageFor(String group, long retrySeconds) {
        String template = GROUP_MESSAGES.getOrDefault(group,
                GROUP_MESSAGES.get("default"));
        return String.format(template, humanize(retrySeconds));
    }

    /** "23 phút", "2 giây", "1 giờ 5 phút" — đọc được thay vì chỉ một con số. */
    static String humanize(long seconds) {
        if (seconds < 60) {
            return seconds + " giây";
        }
        if (seconds < 3600) {
            long minutes = seconds / 60;
            long rest = seconds % 60;
            return rest == 0 ? minutes + " phút" : minutes + " phút " + rest + " giây";
        }
        long hours = seconds / 3600;
        long minutes = (seconds % 3600) / 60;
        return minutes == 0 ? hours + " giờ" : hours + " giờ " + minutes + " phút";
    }
}

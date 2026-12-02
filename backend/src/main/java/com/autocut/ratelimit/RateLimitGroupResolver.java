package com.autocut.ratelimit;

/**
 * F06 FR-1 — Gán nhóm giới hạn cho một request.
 *
 * <p>Tách khỏi filter để test được không cần MockMvc, và để ba quyết định dễ sai
 * có chỗ chốt riêng:
 * <ul>
 *   <li>{@code /refresh} là nhóm riêng, không gộp {@code /login}.</li>
 *   <li>{@code /hooks/**} trả {@code null} nghĩa là miễn hoàn toàn.</li>
 *   <li>{@code /share/**} khoá theo IP vì người xem ẩn danh.</li>
 * </ul>
 */
public class RateLimitGroupResolver {

    /** Khoá định danh người gọi: theo user đã đăng nhập, theo IP, hay theo API key. */
    public enum KeyType {
        USER,
        IP,
        API_KEY
    }

    public static final String LOGIN = "login";
    public static final String REFRESH = "refresh";
    public static final String TICKET = "ticket";
    public static final String UPLOAD = "upload";
    public static final String ANALYZE = "analyze";
    public static final String CHAT = "chat";
    public static final String RENDER = "render";
    public static final String SHARE = "share";
    public static final String EXT = "ext";
    public static final String DEFAULT = "default";

    private static final String AUTH_PREFIX = "/api/v1/auth";
    private static final String HOOKS_PREFIX = "/api/v1/hooks";
    private static final String SHARE_PREFIX = "/api/v1/share";
    private static final String EXT_PREFIX = "/api/ext/v1";
    private static final String VIDEO_PREFIX = "/api/video";

    /**
     * Trả tên nhóm, hoặc {@code null} nếu request được miễn hoàn toàn.
     *
     * @param method HTTP method, không phân biệt hoa thường
     * @param uri    đường dẫn đã bỏ context path
     */
    public String resolve(String method, String uri) {
        String path = normalize(uri);
        String verb = method == null ? "" : method.toUpperCase();

        // Callback thanh toán: bên gọi tự thử lại, trả 429 chỉ làm chậm xác nhận.
        if (under(path, HOOKS_PREFIX)) {
            return null;
        }

        if (under(path, AUTH_PREFIX)) {
            String rest = path.substring(AUTH_PREFIX.length());
            if (rest.equals("/login") && "POST".equals(verb)) {
                return LOGIN;
            }
            if (rest.startsWith("/oauth2/authorize/")) {
                // Trình duyệt chuyển hướng sang đây, luôn là GET.
                return LOGIN;
            }
            if (rest.equals("/refresh") && "POST".equals(verb)) {
                return REFRESH;
            }
            if (rest.equals("/tickets") && "POST".equals(verb)) {
                return TICKET;
            }
            return DEFAULT;
        }

        if (under(path, SHARE_PREFIX)) {
            return SHARE;
        }

        if (under(path, EXT_PREFIX)) {
            return EXT;
        }

        if (under(path, VIDEO_PREFIX) && "POST".equals(verb)) {
            String rest = path.substring(VIDEO_PREFIX.length());
            switch (rest) {
                case "/upload-sample":
                    return UPLOAD;
                case "/analyze":
                    return ANALYZE;
                case "/render":
                case "/cut":
                case "/concat":
                case "/merge-clips":
                    return RENDER;
                default:
                    return DEFAULT;
            }
        }

        return DEFAULT;
    }

    /** Nhóm này khoá theo user, IP hay API key. */
    public KeyType keyTypeFor(String group) {
        if (group == null) {
            return KeyType.USER;
        }
        if (SHARE.equals(group) || LOGIN.equals(group) || REFRESH.equals(group)) {
            return KeyType.IP;
        }
        if (EXT.equals(group)) {
            return KeyType.API_KEY;
        }
        return KeyType.USER;
    }

    /**
     * Bỏ query string, bỏ dấu / ở cuối, và đảm bảo luôn có dấu / ở đầu.
     *
     * <p>Không bỏ dấu / cuối của đường dẫn gốc {@code "/"} vì như vậy sẽ thành
     * chuỗi rỗng và mọi phép so sánh dưới đây sai.
     */
    static String normalize(String uri) {
        if (uri == null || uri.isBlank()) {
            return "/";
        }
        String path = uri;
        int q = path.indexOf('?');
        if (q >= 0) {
            path = path.substring(0, q);
        }
        int hash = path.indexOf('#');
        if (hash >= 0) {
            path = path.substring(0, hash);
        }
        if (!path.startsWith("/")) {
            path = "/" + path;
        }
        while (path.length() > 1 && path.endsWith("/")) {
            path = path.substring(0, path.length() - 1);
        }
        return path;
    }

    /** {@code path} nằm dưới {@code prefix} và ranh giới là dấu /, không phải tiền tố chuỗi. */
    private static boolean under(String path, String prefix) {
        return path.equals(prefix) || path.startsWith(prefix + "/");
    }
}

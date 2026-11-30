package com.autocut.ratelimit;

import jakarta.annotation.PostConstruct;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * F06 §6.2 — Cấu hình giới hạn, đọc từ {@code autocut.ratelimit.*}.
 *
 * <p>Mỗi nhóm khai báo một chuỗi {@code "<số lượt>/<Duration ISO-8601>"}, nhiều
 * giới hạn cách nhau bằng dấu phẩy. Ví dụ {@code 5/PT1H,20/P1D} nghĩa là 5 lượt
 * mỗi giờ VÀ 20 lượt mỗi ngày, cả hai đều phải thoả.
 *
 * <p>Chọn {@link Duration#parse} thay vì tự phân tích "1h30m" để không phải viết
 * và test một bộ phân tích thời gian riêng — định dạng ISO-8601 là chuẩn có sẵn.
 */
@Component
@ConfigurationProperties(prefix = "autocut.ratelimit")
public class RateLimitProperties {

    /** Một giới hạn: tối đa {@code capacity} lượt trong {@code window}. */
    public record Limit(int capacity, Duration window) {
    }

    private boolean enabled = true;

    /**
     * Nhóm → chuỗi giới hạn. Dùng {@link LinkedHashMap} để thứ tự trong file cấu
     * hình được giữ nguyên, giúp thông báo lỗi đọc được theo đúng thứ tự khai báo.
     */
    private Map<String, String> groups = new LinkedHashMap<>();

    /** FR-4 — ADMIN được nhân số lượt lên chừng này lần. */
    private int adminMultiplier = 10;

    /**
     * FR-1 — đường dẫn không bao giờ bị giới hạn (callback thanh toán).
     */
    private List<String> exemptPaths = new ArrayList<>(List.of("/api/v1/hooks/**"));

    /**
     * Giới hạn riêng cho người CHƯA đăng nhập.
     *
     * <p>Hệ thống không bắt đăng nhập, nên guest phải bị chặt hơn hẳn user thường —
     * nếu không, bỏ đăng nhập là mở cửa cho người lạ đốt tiền Gemini. Nhóm nào
     * không khai báo ở đây thì dùng chung mức của user.
     */
    private Map<String, String> guestLimits = new LinkedHashMap<>();

    /** IP không bị giới hạn theo IP (dải NAT của trường đối tác). */
    private List<String> ipAllowlist = new ArrayList<>();

    /**
     * FR-5 — chỉ đọc {@code X-Forwarded-For} khi thật sự chạy sau proxy tin cậy.
     * Mặc định false: tin mà cấu hình sai thì client tự đặt header và vượt giới
     * hạn bằng cách đổi giá trị mỗi request.
     */
    private boolean trustForwardedFor = false;

    /** Cache kết quả phân tích chuỗi, để không parse lại mỗi request. */
    private transient Map<String, List<Limit>> parsed;

    /** Cache riêng cho bảng guest — phải tách, không dùng lẫn cache của user. */
    private transient Map<String, List<Limit>> parsedGuest;

    /**
     * Nạp bảng giới hạn mặc định đúng FR-1 khi chạy thật, để
     * {@code application.properties} không phải lặp lại toàn bộ bảng.
     */
    @PostConstruct
    void loadDefaultsIfEmpty() {
        if (groups == null || groups.isEmpty()) {
            groups = new LinkedHashMap<>(specDefaults());
        }
        if (guestLimits == null || guestLimits.isEmpty()) {
            guestLimits = new LinkedHashMap<>(specGuestDefaults());
        }
        this.parsed = null;
        this.parsedGuest = null;
    }

    /** Bảng FR-1 nguyên văn từ spec, dùng cho cả mặc định và test. */
    public static Map<String, String> specDefaults() {
        Map<String, String> m = new LinkedHashMap<>();
        m.put("login", "30/PT1M");
        m.put("refresh", "120/PT1M");
        m.put("ticket", "120/PT1M");
        m.put("upload", "10/PT1H");
        m.put("analyze", "5/PT1H,20/P1D");
        m.put("chat", "30/PT1M,300/P1D");
        m.put("render", "20/PT1H");
        m.put("share", "120/PT1M");
        m.put("ext", "600/PT1M");
        m.put("default", "300/PT1M");
        return m;
    }

    /**
     * Mức cho guest: chặt hơn user ở mọi thứ tốn tiền, nhưng vẫn đủ rộng để một
     * người mới mở trang xem thử mà không bị chặn ngay.
     */
    public static Map<String, String> specGuestDefaults() {
        Map<String, String> m = new LinkedHashMap<>();
        m.put("analyze", "1/P1D");
        m.put("render", "2/P1D");
        m.put("upload", "1/P1D");
        m.put("default", "120/PT1M");
        return m;
    }

    /** Đối tượng đã nạp sẵn bảng mặc định, tiện cho test không cần Spring. */
    public static RateLimitProperties withSpecDefaults() {
        RateLimitProperties props = new RateLimitProperties();
        props.groups = new LinkedHashMap<>(specDefaults());
        props.guestLimits = new LinkedHashMap<>(specGuestDefaults());
        return props;
    }

    // ------------------------------------------------------------------ tra cứu

    /** Danh sách giới hạn của một nhóm; rỗng nghĩa là nhóm không bị giới hạn. */
    public List<Limit> limitsFor(String group) {
        if (group == null) {
            return List.of();
        }
        if (parsed == null) {
            parsed = new LinkedHashMap<>();
        }
        return parsed.computeIfAbsent(group, g -> {
            String raw = groups == null ? null : groups.get(g);
            return raw == null ? List.of() : parseLimits(g, raw);
        });
    }

    /**
     * Giới hạn áp cho người CHƯA đăng nhập.
     *
     * <p>Nhóm có khai báo riêng trong {@code guest-limits} thì dùng mức đó, nhưng
     * <b>không bao giờ rộng hơn</b> mức của user — cấu hình sai (guest 10/giờ còn
     * user 5/giờ) mà để lọt thì bỏ đăng nhập lại thành có lợi.
     */
    public List<Limit> limitsForGuest(String group) {
        if (group == null) {
            return List.of();
        }
        if (parsedGuest == null) {
            parsedGuest = new LinkedHashMap<>();
        }
        return parsedGuest.computeIfAbsent(group, g -> {
            List<Limit> userLimits = limitsFor(g);
            String raw = guestLimits == null ? null : guestLimits.get(g);
            if (raw == null) {
                return userLimits;
            }
            List<Limit> guestParsed = parseLimits(g, raw);
            return clampToUser(g, guestParsed, userLimits);
        });
    }

    /**
     * Kẹp mức guest về không rộng hơn user: cùng cửa sổ thời gian thì lấy số lượt
     * nhỏ hơn; guest khai báo cửa sổ mới thì giữ nguyên (không có gì để so).
     */
    private static List<Limit> clampToUser(String group, List<Limit> guest, List<Limit> user) {
        if (user.isEmpty()) {
            return guest;
        }
        List<Limit> clamped = new ArrayList<>(guest.size());
        for (Limit gl : guest) {
            Limit tightestUser = null;
            for (Limit ul : user) {
                if (ul.window().equals(gl.window()) && (tightestUser == null || ul.capacity() < tightestUser.capacity())) {
                    tightestUser = ul;
                }
            }
            if (tightestUser != null && gl.capacity() > tightestUser.capacity()) {
                clamped.add(new Limit(tightestUser.capacity(), gl.window()));
            } else {
                clamped.add(gl);
            }
        }
        return List.copyOf(clamped);
    }

    /** FR-1 — request tới đường dẫn miễn trừ thì không bị giới hạn gì cả. */
    public boolean isExempt(String path) {
        if (path == null || exemptPaths == null) {
            return false;
        }
        for (String pattern : exemptPaths) {
            if (matches(path, pattern)) {
                return true;
            }
        }
        return false;
    }

    /** IP nằm trong danh sách cho phép thì bỏ qua giới hạn theo IP. */
    public boolean isIpAllowed(String ip) {
        return ip != null && ipAllowlist != null && ipAllowlist.contains(ip);
    }

    private static boolean matches(String path, String pattern) {
        if (pattern == null || pattern.isBlank()) {
            return false;
        }
        if (pattern.endsWith("/**")) {
            String prefix = pattern.substring(0, pattern.length() - 3);
            // "/api/v1/hooks/**" phải khớp "/api/v1/hooks/vnpay" nhưng KHÔNG khớp
            // "/api/v1/hooks-khong-phai" — nên phải so cả dấu /.
            return path.equals(prefix) || path.startsWith(prefix + "/");
        }
        if (pattern.endsWith("/*")) {
            String prefix = pattern.substring(0, pattern.length() - 2);
            return path.startsWith(prefix + "/") && path.indexOf('/', prefix.length() + 1) < 0;
        }
        return path.equals(pattern);
    }

    private static List<Limit> parseLimits(String group, String raw) {
        List<Limit> limits = new ArrayList<>();
        for (String part : raw.split(",")) {
            String piece = part.trim();
            if (piece.isEmpty()) {
                continue;
            }
            int slash = piece.indexOf('/');
            if (slash < 0) {
                throw new IllegalArgumentException(
                        "autocut.ratelimit.groups." + group + " sai định dạng: '" + piece
                                + "' — phải là <số lượt>/<Duration ISO-8601>, ví dụ 5/PT1H");
            }
            String countPart = piece.substring(0, slash).trim();
            String windowPart = piece.substring(slash + 1).trim();

            int capacity;
            try {
                capacity = Integer.parseInt(countPart);
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException(
                        "autocut.ratelimit.groups." + group + " — số lượt không phải số: '" + countPart + "'", e);
            }
            if (capacity <= 0) {
                throw new IllegalArgumentException(
                        "autocut.ratelimit.groups." + group + " — số lượt phải > 0, nhận: " + capacity);
            }

            Duration window;
            try {
                window = Duration.parse(windowPart);
            } catch (Exception e) {
                throw new IllegalArgumentException(
                        "autocut.ratelimit.groups." + group + " — khoảng thời gian sai định dạng: '"
                                + windowPart + "' (phải là ISO-8601, ví dụ PT1H, P1D)", e);
            }
            if (window.isZero() || window.isNegative()) {
                throw new IllegalArgumentException(
                        "autocut.ratelimit.groups." + group + " — khoảng thời gian phải > 0, nhận: " + window);
            }

            limits.add(new Limit(capacity, window));
        }
        if (limits.isEmpty()) {
            throw new IllegalArgumentException("autocut.ratelimit.groups." + group + " rỗng");
        }
        return List.copyOf(limits);
    }

    // ------------------------------------------------------------ getters/setters

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public Map<String, String> getGroups() {
        return groups;
    }

    public void setGroups(Map<String, String> groups) {
        this.groups = groups;
        this.parsed = null;
    }

    public int getAdminMultiplier() {
        return adminMultiplier;
    }

    public void setAdminMultiplier(int adminMultiplier) {
        this.adminMultiplier = adminMultiplier;
    }

    public List<String> getExemptPaths() {
        return exemptPaths;
    }

    public Map<String, String> getGuestLimits() {
        return guestLimits;
    }

    public void setGuestLimits(Map<String, String> guestLimits) {
        this.guestLimits = guestLimits;
        this.parsedGuest = null;
    }

    public void setExemptPaths(List<String> exemptPaths) {
        this.exemptPaths = exemptPaths;
    }

    public List<String> getIpAllowlist() {
        return ipAllowlist;
    }

    public void setIpAllowlist(List<String> ipAllowlist) {
        this.ipAllowlist = ipAllowlist;
    }

    public boolean isTrustForwardedFor() {
        return trustForwardedFor;
    }

    public void setTrustForwardedFor(boolean trustForwardedFor) {
        this.trustForwardedFor = trustForwardedFor;
    }
}

package com.autocut.ratelimit;

import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * F06 FR-1 / FR-2 / FR-4 / FR-6 / FR-7 — giữ mọi bucket của tiến trình.
 *
 * <p>Một nhóm có thể có nhiều giới hạn (analyze: 5/giờ VÀ 20/ngày). Mọi giới hạn
 * đều phải thoả; nếu một cái chặn thì request bị từ chối và <b>không</b> bucket
 * nào bị trừ thêm (FR-6) — nếu trừ, người dùng đã bị chặn vì hạn mức giờ sẽ còn
 * bị trừ tiếp hạn mức ngày, và tự khoá mình lâu hơn mức đáng có.
 *
 * <p>Chỉ chạy đúng khi có <b>một</b> instance backend. Chạy nhiều instance thì
 * giới hạn bị nhân theo số instance — đây là giới hạn đã biết của MVP, F15 sẽ
 * chuyển sang lưu ở DB.
 */
@Component
public class RateLimitRegistry {

    /**
     * Kết quả một lần kiểm tra. {@code limit}/{@code remaining}/{@code resetEpochSeconds}
     * lấy theo bucket chặt nhất để gắn vào header (FR-2).
     */
    public record Decision(
            boolean allowed,
            int limit,
            int remaining,
            long resetEpochSeconds,
            long retryAfterSeconds
    ) {
        static Decision exempt() {
            return new Decision(true, -1, -1, 0, 0);
        }
    }

    private static final Duration IDLE_TIMEOUT = Duration.ofMinutes(10);

    private final Map<String, List<TokenBucket>> buckets = new ConcurrentHashMap<>();
    private final RateLimitProperties properties;
    private final Clock clock;
    private final int maxBuckets;

    /**
     * Hai constructor nên Spring không tự chọn được — đánh dấu cái dùng trong
     * production. Cái ba tham số chỉ dùng trong test để hạ trần bộ nhớ xuống nhỏ.
     */
    @org.springframework.beans.factory.annotation.Autowired
    public RateLimitRegistry(RateLimitProperties properties, Clock clock) {
        this(properties, clock, 50_000);
    }

    public RateLimitRegistry(RateLimitProperties properties, Clock clock, int maxBuckets) {
        this.properties = properties;
        this.clock = clock;
        this.maxBuckets = maxBuckets;
    }

    /**
     * Kiểm tra một lượt gọi.
     *
     * @param group      nhóm giới hạn (analyze, chat, …)
     * @param key        khoá đã chuẩn hoá, ví dụ {@code user:12} hoặc {@code ip:1.2.3.4}
     * @param limits     danh sách giới hạn của nhóm
     * @param admin      true thì nhân giới hạn lên {@code admin-multiplier} lần (FR-4)
     */
    public Decision check(String group, String key, List<RateLimitProperties.Limit> limits, boolean admin) {
        if (limits == null || limits.isEmpty()) {
            return Decision.exempt();
        }

        String bucketKey = group + ":" + key;
        int multiplier = admin ? Math.max(1, properties.getAdminMultiplier()) : 1;

        // Trao đổi hai bước: lần đầu nhiều luồng cùng tạo thì dùng bản đã đặt vào map,
        // để hai request đồng thời không có hai bộ đếm khác nhau cho cùng một khoá.
        List<TokenBucket> slot = buckets.get(bucketKey);
        if (slot == null) {
            List<TokenBucket> created = buildBuckets(limits, multiplier);
            slot = buckets.putIfAbsent(bucketKey, created);
            if (slot == null) {
                slot = created;
                enforceMaxBuckets();
            }
        }
        if (slot.size() != limits.size()) {
            // Cấu hình đổi giữa chừng (dev): thay bucket cho khớp thay vì dùng sai.
            List<TokenBucket> created = buildBuckets(limits, multiplier);
            buckets.put(bucketKey, created);
            slot = created;
        }

        // Thử lần lượt từng bucket. Bucket nào từ chối thì dừng ngay và KHÔNG trừ
        // các bucket đã thử trước đó — nên phải kiểm tra "đủ điều kiện" trước.
        if (!allWouldAllow(slot)) {
            TokenBucket tightest = tightest(slot);
            TokenBucket.ConsumeResult denied = tightest.tryConsume();
            return new Decision(false, limitOf(tightest, multiplier),
                    denied.remaining(), denied.resetEpochSeconds(), denied.retryAfterSeconds());
        }

        // Đủ điều kiện: trừ mỗi bucket một lượt.
        TokenBucket tightest = null;
        TokenBucket.ConsumeResult tightestResult = null;
        for (TokenBucket bucket : slot) {
            TokenBucket.ConsumeResult r = bucket.tryConsume();
            if (tightestResult == null
                    || r.remaining() < tightestResult.remaining()
                    || (r.remaining() == tightestResult.remaining()
                        && r.resetEpochSeconds() > tightestResult.resetEpochSeconds())) {
                tightest = bucket;
                tightestResult = r;
            }
        }
        return new Decision(true, limitOf(tightest, multiplier),
                tightestResult.remaining(), tightestResult.resetEpochSeconds(), 0);
    }

    public Decision check(String group, String key, List<RateLimitProperties.Limit> limits) {
        return check(group, key, limits, false);
    }

    /** Tổng số bucket đang giữ. Dùng cho test và giám sát. */
    public int bucketCount() {
        return buckets.size();
    }

    /**
     * FR-7 — xoá bucket không dùng quá 10 phút. Chạy mỗi phút để bộ nhớ không
     * phình theo số người dùng từng ghé qua.
     */
    @Scheduled(fixedDelay = 60_000L)
    public int evictIdle() {
        long limit = IDLE_TIMEOUT.toMillis();
        int removed = 0;
        for (Map.Entry<String, List<TokenBucket>> entry : buckets.entrySet()) {
            List<TokenBucket> slot = entry.getValue();
            boolean allIdle = !slot.isEmpty();
            for (TokenBucket bucket : slot) {
                if (bucket.idleMillis() <= limit) {
                    allIdle = false;
                    break;
                }
            }
            if (allIdle && buckets.remove(entry.getKey(), slot)) {
                removed++;
            }
        }
        return removed;
    }

    // ------------------------------------------------------------- nội bộ

    private List<TokenBucket> buildBuckets(List<RateLimitProperties.Limit> limits, int multiplier) {
        List<TokenBucket> list = new ArrayList<>(limits.size());
        for (RateLimitProperties.Limit limit : limits) {
            list.add(new TokenBucket(limit.capacity() * multiplier, limit.window(), clock));
        }
        return List.copyOf(list);
    }

    /** Chỉ đọc, không trừ lượt — nhờ vậy FR-6 được đảm bảo. */
    private boolean allWouldAllow(List<TokenBucket> slot) {
        for (TokenBucket bucket : slot) {
            if (bucket.remaining() < 1) {
                return false;
            }
        }
        return true;
    }

    private TokenBucket tightest(List<TokenBucket> slot) {
        TokenBucket best = slot.get(0);
        for (TokenBucket bucket : slot) {
            if (bucket.remaining() < best.remaining()) {
                best = bucket;
            }
        }
        return best;
    }

    /**
     * Capacity gốc của bucket, suy ra từ capacity đã nhân. Cần cho header
     * {@code X-RateLimit-Limit} để client thấy đúng mức áp cho mình.
     */
    private int limitOf(TokenBucket bucket, int multiplier) {
        // Bucket không lưu capacity công khai; lấy từ chính danh sách cấu hình.
        return bucket.capacity() / Math.max(1, multiplier);
    }

    private void enforceMaxBuckets() {
        if (buckets.size() <= maxBuckets) {
            return;
        }
        // Đuổi bucket rảnh lâu nhất trước, đủ để về dưới trần.
        List<Map.Entry<String, List<TokenBucket>>> entries = new ArrayList<>(buckets.entrySet());
        entries.sort(Comparator.comparingLong(e -> maxIdle(e.getValue())));
        int toRemove = buckets.size() - maxBuckets;
        for (int i = 0; i < toRemove && i < entries.size(); i++) {
            buckets.remove(entries.get(i).getKey(), entries.get(i).getValue());
        }
    }

    private static long maxIdle(List<TokenBucket> slot) {
        long max = 0;
        for (TokenBucket bucket : slot) {
            max = Math.max(max, bucket.idleMillis());
        }
        return max;
    }
}

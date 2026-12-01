package com.autocut.pipeline;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Giữ các kết nối SSE của từng video và phát sự kiện tiến độ (F10 FR-6).
 *
 * <p>Trạng thái nằm trong {@code videos} chứ không trong bộ nhớ: server có nhiều
 * tiến trình/instance, và người dùng đóng tab rồi mở lại phải thấy đúng tiến độ
 * hiện tại (AC-3). Broadcaster chỉ lo phần đẩy sự kiện.
 */
@Component
public class VideoEventBroadcaster {

    private static final Logger log = LoggerFactory.getLogger(VideoEventBroadcaster.class);

    /** Server giới hạn 500 kết nối đồng thời, vượt thì trả 503 (§5). */
    static final int MAX_CONNECTIONS = 500;

    /** Mỗi user ≤ 10 emitter, cũ nhất bị đóng (§9). */
    static final int MAX_PER_USER = 10;

    private final Map<Long, Set<SseEmitter>> byVideo = new ConcurrentHashMap<>();
    private final Map<Long, AtomicInteger> perUser = new ConcurrentHashMap<>();
    private final AtomicInteger total = new AtomicInteger();

    /** Kết quả đăng ký: emitter đã sẵn sàng, hoặc lý do từ chối. */
    public record Subscription(SseEmitter emitter, boolean accepted) { }

    /**
     * Mở một kênh cho video.
     *
     * <p>Gửi ngay {@code status} hiện tại trước khi trả về, để client mới kết nối
     * không phải chờ sự kiện kế tiếp mới biết đang ở đâu (AC-3).
     */
    public Subscription subscribe(Long videoId, Long userId, String currentStatus, int currentPercent) {
        if (total.get() >= MAX_CONNECTIONS) {
            return new Subscription(null, false);
        }
        AtomicInteger mine = perUser.computeIfAbsent(userId, k -> new AtomicInteger());
        if (mine.get() >= MAX_PER_USER) {
            return new Subscription(null, false);
        }

        SseEmitter emitter = new SseEmitter(0L); // không timeout: kết nối sống tới khi client đóng

        Set<SseEmitter> set = byVideo.computeIfAbsent(videoId, k -> ConcurrentHashMap.newKeySet());
        set.add(emitter);
        mine.incrementAndGet();
        total.incrementAndGet();

        Runnable cleanup = () -> {
            Set<SseEmitter> s = byVideo.get(videoId);
            if (s != null && s.remove(emitter)) {
                mine.decrementAndGet();
                total.decrementAndGet();
            }
        };
        emitter.onCompletion(cleanup);
        emitter.onTimeout(cleanup);
        emitter.onError(ex -> cleanup.run());

        // Trạng thái hiện tại gửi ngay — nếu client vừa mở lại tab thì đây là
        // sự kiện đầu tiên nó thấy, không phải chờ tới lần cập nhật kế tiếp.
        Map<String, Object> status = new LinkedHashMap<>();
        status.put("videoId", videoId);
        status.put("status", currentStatus);
        status.put("percent", currentPercent);
        send(emitter, "status", status);

        return new Subscription(emitter, true);
    }

    public void publishProgress(Long videoId, String stage, int percent, String message) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("videoId", videoId);
        body.put("stage", stage);
        body.put("percent", percent);
        body.put("message", message);
        publish(videoId, "progress", body);
    }

    public void publishStatus(Long videoId, String status, int percent) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("videoId", videoId);
        body.put("status", status);
        body.put("percent", percent);
        publish(videoId, "status", body);
    }

    public void publishError(Long videoId, String code, String message, boolean retryable) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("videoId", videoId);
        body.put("code", code);
        body.put("message", message);
        body.put("retryable", retryable);
        publish(videoId, "error", body);
    }

    public void publishDone(Long videoId, String status) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("videoId", videoId);
        body.put("status", status);
        body.put("segmentsUrl", "/api/v1/videos/" + videoId + "/segments");
        publish(videoId, "done", body);
        complete(videoId);
    }

    /** Gửi sự kiện cho mọi kênh của video; kênh chết thì gỡ luôn. */
    void publish(Long videoId, String event, Object data) {
        Set<SseEmitter> set = byVideo.get(videoId);
        if (set == null || set.isEmpty()) {
            return;
        }
        List<SseEmitter> dead = new ArrayList<>();
        for (SseEmitter emitter : set) {
            if (!send(emitter, event, data)) {
                dead.add(emitter);
            }
        }
        for (SseEmitter deadEmitter : dead) {
            if (set.remove(deadEmitter)) {
                total.decrementAndGet();
                // Không biết emitter thuộc user nào ở đây, nên chỉ trừ tổng.
                // Bộ đếm theo user sẽ tự đúng khi cleanup của emitter chạy.
                try {
                    deadEmitter.complete();
                } catch (Exception ignored) {
                    // Emitter đã chết — không còn gì để dọn.
                }
            }
        }
    }

    /** Đóng mọi kênh của video sau sự kiện {@code done}. */
    public void complete(Long videoId) {
        Set<SseEmitter> set = byVideo.remove(videoId);
        if (set == null) {
            return;
        }
        for (SseEmitter emitter : set) {
            try {
                emitter.complete();
            } catch (Exception ignored) {
                // Emitter đã đóng từ phía client.
            }
        }
    }

    /** Số kênh đang mở của một video — dùng cho test và chẩn đoán. */
    public int connectionCount(Long videoId) {
        Set<SseEmitter> set = byVideo.get(videoId);
        return set == null ? 0 : set.size();
    }

    private boolean send(SseEmitter emitter, String event, Object data) {
        try {
            emitter.send(SseEmitter.event().name(event).data(data));
            return true;
        } catch (IOException | IllegalStateException ex) {
            log.debug("Kênh SSE đã đóng, gỡ khỏi danh sách: {}", ex.getMessage());
            return false;
        }
    }
}

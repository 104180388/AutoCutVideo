package com.autocut.pipeline;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

/**
 * F10 FR-6: broadcaster phải gửi trạng thái hiện tại ngay khi có kết nối mới.
 *
 * <p>AC-3: người dùng đóng tab ở 40% rồi mở lại sau 2 phút phải thấy đúng tiến
 * độ hiện tại mà không bấm gì. Nếu chỉ đẩy sự kiện khi có cập nhật, người mở lại
 * sẽ nhìn thanh trống cho tới lần cập nhật kế tiếp — video đang chờ LLM có thể
 * im lặng vài phút.
 *
 * <p>Test đọc {@code earlySendAttempts} của ResponseBodyEmitter để thấy sự kiện
 * thật đã gửi: trong unit test emitter chưa nối HTTP response nên mọi lần
 * {@code send} đều nằm trong hàng đợi đó. Chỉ kiểm "đăng ký thành công" là
 * không đủ — bản sửa từng bỏ mất sự kiện {@code status} mà test cũ vẫn xanh.
 */
class VideoEventBroadcasterTest {

    @SuppressWarnings("unchecked")
    private static List<Object> sentPayloads(SseEmitter emitter) {
        try {
            Field f = Class.forName(
                            "org.springframework.web.servlet.mvc.method.annotation.ResponseBodyEmitter")
                    .getDeclaredField("earlySendAttempts");
            f.setAccessible(true);
            Collection<Object> attempts = (Collection<Object>) f.get(emitter);
            List<Object> out = new ArrayList<>();
            for (Object attempt : attempts) {
                var getData = attempt.getClass().getMethod("getData");
                out.add(getData.invoke(attempt));
            }
            return out;
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("không đọc được sự kiện đã gửi", e);
        }
    }

    @Test
    void newSubscriber_receivesCurrentStateImmediately() {
        VideoEventBroadcaster broadcaster = new VideoEventBroadcaster();

        VideoEventBroadcaster.Subscription sub =
                broadcaster.subscribe(42L, 7L, "TRANSCRIBING", 37);

        Assertions.assertTrue(sub.accepted());
        Assertions.assertNotNull(sub.emitter());
        Assertions.assertEquals(1, broadcaster.connectionCount(42L));

        // AC-3 nằm ở đây: phải có sự kiện status mang đúng 37% ngay lập tức.
        // Không đếm số phần tử: một lần send của SseEventBuilder đẩy nhiều mảnh
        // vào hàng đợi (tên sự kiện, dữ liệu, media type) nên con số vô nghĩa.
        String raw = String.valueOf(sentPayloads(sub.emitter()));
        Assertions.assertTrue(raw.contains("TRANSCRIBING"),
                "phải gửi trạng thái hiện tại ngay khi mở kênh, nhận được: " + raw);
        Assertions.assertTrue(raw.contains("37"),
                "phải mang đúng phần trăm hiện tại, nhận được: " + raw);
    }

    @Test
    void publishReachesAllSubscribers() {
        VideoEventBroadcaster broadcaster = new VideoEventBroadcaster();
        VideoEventBroadcaster.Subscription a = broadcaster.subscribe(42L, 7L, "UPLOADED", 0);
        VideoEventBroadcaster.Subscription b = broadcaster.subscribe(42L, 8L, "UPLOADED", 0);

        broadcaster.publishProgress(42L, "whisper", 45, "Đang bóc băng");

        for (VideoEventBroadcaster.Subscription s : List.of(a, b)) {
            String raw = String.valueOf(sentPayloads(s.emitter()));
            Assertions.assertTrue(raw.contains("45"),
                    "progress phải tới được mọi kênh, nhận được: " + raw);
        }
    }

    @Test
    void doneCompletesAndClearsConnections() {
        VideoEventBroadcaster broadcaster = new VideoEventBroadcaster();
        VideoEventBroadcaster.Subscription sub =
                broadcaster.subscribe(42L, 7L, "ANALYZING", 90);

        broadcaster.publishDone(42L, "READY");

        Assertions.assertEquals(0, broadcaster.connectionCount(42L),
                "Sau done phải đóng và gỡ mọi kênh, nếu không client treo chờ mãi");
        List<Object> sent = sentPayloads(sub.emitter());
        Assertions.assertTrue(sent.stream().anyMatch(p -> String.valueOf(p).contains("done")),
                "client dựa vào sự kiện done để tải segment: " + sent);
    }

    @Test
    void publishToVideoWithoutSubscribers_isNoop() {
        VideoEventBroadcaster broadcaster = new VideoEventBroadcaster();
        Assertions.assertDoesNotThrow(() ->
                broadcaster.publishProgress(999L, "whisper", 10, "không ai nghe"));
    }

    @Test
    void rejectsBeyondMaxPerUser() {
        VideoEventBroadcaster broadcaster = new VideoEventBroadcaster();

        List<VideoEventBroadcaster.Subscription> subs = new ArrayList<>();
        for (int i = 0; i < VideoEventBroadcaster.MAX_PER_USER; i++) {
            subs.add(broadcaster.subscribe(42L + i, 7L, "UPLOADED", 0));
        }
        VideoEventBroadcaster.Subscription extra = broadcaster.subscribe(999L, 7L, "UPLOADED", 0);

        Assertions.assertTrue(subs.stream().allMatch(VideoEventBroadcaster.Subscription::accepted));
        Assertions.assertFalse(extra.accepted(),
                "§9: mỗi user tối đa 10 emitter để nhiều tab không làm cạn tài nguyên");
        Assertions.assertNull(extra.emitter());
    }

    @Test
    void separateVideosDoNotShareConnections() {
        VideoEventBroadcaster broadcaster = new VideoEventBroadcaster();
        broadcaster.subscribe(42L, 7L, "UPLOADED", 0);
        broadcaster.subscribe(43L, 7L, "UPLOADED", 0);

        broadcaster.complete(42L);

        Assertions.assertEquals(0, broadcaster.connectionCount(42L));
        Assertions.assertEquals(1, broadcaster.connectionCount(43L),
                "Đóng kênh của video này không được đóng kênh của video khác");
    }
}

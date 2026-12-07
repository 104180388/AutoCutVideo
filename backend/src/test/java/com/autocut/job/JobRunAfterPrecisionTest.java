package com.autocut.job;

import com.autocut.entity.UserEntity;
import com.autocut.repository.UserRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

import java.time.Instant;
import java.time.temporal.ChronoUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Khoá lại lỗi {@code run_after} rơi vào tương lai do làm tròn nano giây.
 *
 * <p><b>Vì sao cần test riêng:</b> lỗi này chỉ hiện ~50% số lần (chỉ khi phần lẻ
 * nano ≥ 500ns thì DB làm tròn LÊN). Một test ngẫu nhiên như
 * {@code JobQueueTest.claimNext_*} vì thế lúc đỏ lúc xanh — đúng kiểu "flaky" dễ bị
 * bỏ qua. Test dưới đây kiểm <b>độ phân giải</b> thay vì kiểm kết quả claim, nên
 * tất định 100%: nếu ai đó đổi về {@code Instant.now()} trần thì đỏ ngay lần đầu.
 */
@SpringBootTest
@ActiveProfiles("test")
class JobRunAfterPrecisionTest {

    @Autowired JobService jobService;
    @Autowired JobRepository jobRepository;
    @Autowired UserRepository userRepository;
    @Autowired com.autocut.auth.VideoAccessRepository videoAccessRepository;
    @Autowired com.autocut.repository.VideoRepository videoRepository;

    private Long ownerId;

    @BeforeEach
    void setUp() {
        videoAccessRepository.deleteAll();
        videoRepository.deleteAll();
        jobRepository.deleteAll();
        userRepository.deleteAll();
        ownerId = userRepository
                .save(new UserEntity("runafter@test.local", "x", "RunAfter", "INSTRUCTOR"))
                .getId();
    }

    @AfterEach
    void tearDown() {
        videoAccessRepository.deleteAll();
        videoRepository.deleteAll();
        jobRepository.deleteAll();
        userRepository.deleteAll();
    }

    /**
     * {@code run_after} phải có độ phân giải ≤ micro giây.
     *
     * <p>Lý do: cột DB là {@code TIMESTAMP WITH TIME ZONE}, giữ micro giây và LÀM
     * TRÒN. Giá trị nano giây lưu vào có thể đọc ra lớn hơn thời điểm tạo, làm
     * {@code claimNext()} (điều kiện {@code run_after <= now}) không thấy job vừa
     * tạo. Cắt về micro giây trước khi lưu là cách chặn từ gốc.
     */
    @Test
    @DisplayName("run_after phải cắt về micro giây, không mang nano giây")
    void runAfter_isMicrosecondPrecision() {
        Instant before = Instant.now().truncatedTo(ChronoUnit.MICROS);

        JobEntity job = jobService.enqueue(JobType.CUT, ownerId, null, "{\"k\":1}", 1);
        Instant runAfter = job.getRunAfter();

        assertEquals(0, runAfter.getNano() % 1000,
                "run_after còn phần lẻ nano giây (" + runAfter.getNano()
                        + "ns) — DB sẽ làm tròn và có thể đẩy sang tương lai");
        assertFalse(runAfter.isAfter(Instant.now()),
                "run_after ở tương lai ngay sau khi tạo: " + runAfter);
        assertFalse(runAfter.isBefore(before.minusSeconds(1)),
                "run_after lùi quá xa quá khứ: " + runAfter);
    }

    /**
     * Giá trị ĐỌC LẠI TỪ DB không được vượt quá thời điểm {@code claimNext()} sẽ được
     * gọi — đây chính là điều kiện mà truy vấn dựa vào. Kiểm trên DB thật, không chỉ
     * trên entity trong bộ nhớ.
     *
     * <p><b>Mốc so sánh phải là SAU khi enqueue trả về</b>, không phải trước: giữa hai
     * lệnh luôn có thời gian trôi qua, nên {@code run_after} hợp lệ vẫn lớn hơn mốc
     * "trước enqueue" vài trăm micro giây. Bản đầu của test này lấy mốc trước và đỏ
     * oan — lỗi của test, không phải của code.
     */
    @Test
    @DisplayName("run_after đọc lại từ DB không vượt quá thời điểm claim")
    void runAfter_fromDb_notInFuture() {
        for (int i = 0; i < 20; i++) {
            JobEntity job = jobService.enqueue(JobType.CUT, ownerId, null, "{\"k\":1}", 1);
            Instant claimMoment = Instant.now();

            JobEntity fromDb = jobRepository.findById(job.getId()).orElseThrow();
            assertFalse(fromDb.getRunAfter().isAfter(claimMoment),
                    "lần " + i + ": run_after trong DB (" + fromDb.getRunAfter()
                            + ") vượt quá thời điểm claim (" + claimMoment
                            + ") — claimNext sẽ không thấy job");
        }
    }
}

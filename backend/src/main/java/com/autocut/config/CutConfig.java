package com.autocut.config;

import com.autocut.repository.TopicRepository;
import com.autocut.repository.VideoPartRepository;
import com.autocut.service.BatchVideoCutService;
import com.autocut.service.CloudflareR2Service;
import com.autocut.service.ConfigService;
import com.autocut.video.VideoCutter;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Cấu hình cắt clip song song (lấy ý tưởng từ PR #49, viết lại cho khớp AD-10).
 *
 * <p>Vì sao cần bean ở đây thay vì {@code new} trong service: AD-10 cấm service tự
 * tạo {@code ExecutorService}. Pool tạo trong constructor của service thì không ai
 * shutdown khi ứng dụng dừng — luồng ffmpeg còn chạy sẽ giữ tiến trình sống mãi.
 */
@Configuration
public class CutConfig {

    /**
     * Pool cắt nhiều clip trong MỘT job.
     *
     * <p>Khác pool của {@code JobWorker}: worker giới hạn số JOB CUT chạy cùng lúc
     * ({@code autocut.jobs.concurrency.CUT}, mặc định 2); pool này chia một job ra
     * nhiều clip. Tổng số ffmpeg đồng thời ≈ CUT × clip-parallelism, nên đừng để
     * cả hai cùng lớn.
     */
    @Bean(name = "cutClipPool", destroyMethod = "shutdown")
    public ExecutorService cutClipPool(
            @Value("${autocut.cut.clip-parallelism:3}") int parallelism) {
        AtomicInteger n = new AtomicInteger();
        return Executors.newFixedThreadPool(Math.max(1, parallelism), r -> {
            Thread t = new Thread(r, "cut-clip-" + n.incrementAndGet());
            t.setDaemon(true);
            return t;
        });
    }

    /**
     * Khai báo tường minh để tiêm được pool vào service.
     *
     * <p>{@code @Primary} vì {@link BatchVideoCutService} còn constructor không tham
     * số dùng cho test; Spring cần biết chọn cái nào khi có nhiều ứng viên.
     */
    @Bean
    @Primary
    public BatchVideoCutService batchVideoCutService(
            VideoCutter videoCutter,
            @Autowired(required = false) CloudflareR2Service r2Service,
            ConfigService configService,
            @Autowired(required = false) TopicRepository topicRepository,
            @Autowired(required = false) VideoPartRepository videoPartRepository,
            @Qualifier("cutClipPool") ExecutorService cutClipPool,
            @Value("${autocut.cut.clip-parallelism:3}") int parallelism) {
        return new BatchVideoCutService(videoCutter, r2Service, configService, new ObjectMapper(),
                topicRepository, videoPartRepository, cutClipPool, parallelism);
    }
}

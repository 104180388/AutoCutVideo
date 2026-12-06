package com.autocut.service;

import com.autocut.dto.Models.*;
import com.autocut.video.CutResult;
import com.autocut.video.PathSlugifier;
import com.autocut.video.VideoCutter;
import com.autocut.video.VideoProps;
import com.autocut.entity.TopicEntity;
import com.autocut.entity.VideoPartEntity;
import com.autocut.repository.TopicRepository;
import com.autocut.repository.VideoPartRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

/**
 * Service quản lý hàng đợi và điều phối cắt video bài giảng theo lô bất đồng bộ (Thẻ 3.3).
 *
 * <p>Nhiệm vụ:
 * <ul>
 *   <li>Tiếp nhận yêu cầu cắt video từ Studio Web và sinh jobId phản hồi ngay (chống timeout trình duyệt).</li>
 *   <li>Điều phối tiến trình nền thực hiện cắt từng phân đoạn qua {@link VideoCutter} của SV1.</li>
 *   <li>Áp dụng đệm thở âm thanh (-0.3s / +0.5s) và cờ faststart để xem trực tuyến tức thì.</li>
 *   <li>Tự động xuất 2 tệp hồ sơ: chapters.txt (mốc chương YouTube) và report.json (báo cáo kỹ thuật).</li>
 *   <li>Tự động đẩy các clip và hồ sơ lên Cloudflare R2 phân lập theo User và Lesson.</li>
 * </ul>
 */
@Service
public class BatchVideoCutService {

    private static final Logger log = LoggerFactory.getLogger(BatchVideoCutService.class);

    private final VideoCutter videoCutter;
    private final CloudflareR2Service r2Service;
    private final ConfigService configService;
    private final ObjectMapper objectMapper;
    private final ExecutorService executor;

    /**
     * Pool cắt song song nhiều clip trong MỘT job. Không phải pool của job: JobWorker
     * đã giới hạn số job CUT chạy cùng lúc ({@code autocut.jobs.concurrency.CUT}),
     * còn đây là chia nhỏ một job ra nhiều clip. Nullable — không có thì cắt tuần tự.
     *
     * <p>Tiêm từ ngoài chứ không tự {@code new} trong constructor: AD-10 cấm service
     * tự tạo ExecutorService, và tạo ở đây thì không ai tắt được pool này khi shutdown.
     */
    private final ExecutorService cutPool;
    private final int clipParallelism;

    /** Nullable: luồng batch cũ chạy được mà không cần DB (test đơn vị). */
    private final TopicRepository topicRepository;
    private final VideoPartRepository videoPartRepository;

    private final Map<String, JobState> jobStore = new ConcurrentHashMap<>();

    public BatchVideoCutService() {
        this(new VideoCutter(new VideoProps()), null, new ConfigService(), new ObjectMapper());
    }

    @Autowired
    public BatchVideoCutService(VideoCutter videoCutter,
                                @Autowired(required = false) CloudflareR2Service r2Service,
                                ConfigService configService,
                                @Autowired(required = false) TopicRepository topicRepository,
                                @Autowired(required = false) VideoPartRepository videoPartRepository) {
        this(videoCutter, r2Service, configService, new ObjectMapper(),
                topicRepository, videoPartRepository);
    }

    public BatchVideoCutService(VideoCutter videoCutter,
                                CloudflareR2Service r2Service,
                                ConfigService configService,
                                ObjectMapper objectMapper) {
        this(videoCutter, r2Service, configService, objectMapper, null, null);
    }

    public BatchVideoCutService(VideoCutter videoCutter,
                                CloudflareR2Service r2Service,
                                ConfigService configService,
                                ObjectMapper objectMapper,
                                TopicRepository topicRepository,
                                VideoPartRepository videoPartRepository) {
        this(videoCutter, r2Service, configService, objectMapper, topicRepository,
                videoPartRepository, null, 1);
    }

    /**
     * @param cutPool         pool cắt song song, null thì cắt tuần tự như trước
     * @param clipParallelism số clip cắt cùng lúc; ≤ 1 nghĩa là tuần tự
     */
    public BatchVideoCutService(VideoCutter videoCutter,
                                CloudflareR2Service r2Service,
                                ConfigService configService,
                                ObjectMapper objectMapper,
                                TopicRepository topicRepository,
                                VideoPartRepository videoPartRepository,
                                ExecutorService cutPool,
                                int clipParallelism) {
        this.videoCutter = videoCutter != null ? videoCutter : new VideoCutter(new VideoProps());
        this.r2Service = r2Service;
        this.configService = configService;
        this.topicRepository = topicRepository;
        this.videoPartRepository = videoPartRepository;
        this.objectMapper = objectMapper != null ? objectMapper : new ObjectMapper();
        this.objectMapper.enable(SerializationFeature.INDENT_OUTPUT);
        this.executor = Executors.newFixedThreadPool(2);
        this.cutPool = cutPool;
        this.clipParallelism = Math.max(1, clipParallelism);
    }

    /**
     * Lớp trạng thái nội bộ lưu trữ tiến trình cắt.
     */
    public static class JobState {
        public final String jobId;
        public final String user;
        public final String lesson;
        public final String videoName;
        public final double totalDuration;
        public final List<Segment> segments;
        public volatile CutJobStatus status = CutJobStatus.QUEUED;
        public volatile int current = 0;
        public volatile int total = 0;
        public volatile int percent = 0;
        public volatile String message = "Đang chờ trong hàng đợi xử lý";
        public volatile String error = null;
        public final List<CutClipInfo> clips = new CopyOnWriteArrayList<>();
        public volatile String chaptersUrl = null;
        public volatile String reportUrl = null;
        public volatile String chaptersPath = null;
        public volatile String reportPath = null;
        public final long createdAt = System.currentTimeMillis();
        public volatile long completedAt = 0;

        public JobState(String jobId, String user, String lesson, String videoName, double totalDuration, List<Segment> segments) {
            this.jobId = jobId;
            this.user = user;
            this.lesson = lesson;
            this.videoName = videoName;
            this.totalDuration = totalDuration;
            this.segments = segments != null ? segments : Collections.emptyList();
            this.total = this.segments.size();
        }

        public CutJobResponse toResponse() {
            return new CutJobResponse(
                jobId,
                status,
                current,
                total,
                percent,
                message,
                new ArrayList<>(clips),
                chaptersUrl,
                reportUrl,
                error
            );
        }
    }

    /**
     * Tiếp nhận yêu cầu cắt video từ Client, sinh jobId và nạp vào hàng đợi nền.
     */
    public CutJobResponse submitCutJob(CutRequestDTO req) {
        return submitCutJob(req, null);
    }

    /**
     * F02 FR-7: {@code ownerKey} là khoá thư mục lấy từ JWT. Khi có giá trị này
     * thì nó thắng {@code req.user()} — trước đây body quyết định thư mục nên gửi
     * user của người khác là ghi clip vào dự án của họ.
     */
    public CutJobResponse submitCutJob(CutRequestDTO req, String ownerKey) {
        if (req == null) {
            throw new IllegalArgumentException("Yêu cầu cắt video không được để trống");
        }
        if (req.videoName() == null || req.videoName().isBlank()) {
            throw new IllegalArgumentException("Tên tệp video nguồn không được để trống");
        }
        if (req.segments() == null || req.segments().isEmpty()) {
            throw new IllegalArgumentException("Danh sách phân đoạn cắt không được để trống");
        }

        String user = (ownerKey != null && !ownerKey.isBlank())
                ? ownerKey
                : ((req.user() != null && !req.user().isBlank()) ? req.user() : "default_user");
        // F02 FR-7: ghi đè user trong DTO để mọi đường đi sau (clipOutputPath,
        // cutAllClips) đều dùng khoá từ JWT thay vì giá trị client gửi.
        req = new CutRequestDTO(user, req.lesson(), req.videoName(), req.totalDuration(), req.segments());
        String lesson = (req.lesson() != null && !req.lesson().isBlank()) ? req.lesson() : "lesson_01";
        String jobId = "job_" + System.currentTimeMillis() + "_" + UUID.randomUUID().toString().substring(0, 6);

        JobState state = new JobState(jobId, user, lesson, req.videoName(), req.totalDuration(), req.segments());
        jobStore.put(jobId, state);

        log.info("[BatchVideoCutService] Đã nhận Job #{}: user='{}', lesson='{}', segments={}",
            jobId, user, lesson, req.segments().size());

        executor.submit(() -> executeJob(state));

        return state.toResponse();
    }

    /**
     * Lấy trạng thái hiện tại của tác vụ cắt video theo jobId.
     */
    public CutJobResponse getJobStatus(String jobId) {
        if (jobId == null || jobId.isBlank()) {
            return null;
        }
        JobState state = jobStore.get(jobId);
        return state != null ? state.toResponse() : null;
    }

    /**
     * Tiến trình thực thi cắt video nền.
     */
    void executeJob(JobState state) {
        state.status = CutJobStatus.PROCESSING;
        state.message = "Đang khởi tạo thư mục và xác minh video nguồn...";
        log.info("[BatchVideoCutService] Bắt đầu thực thi Job #{}", state.jobId);

        try {
            String safeUser = sanitizeToSafeSlug(state.user);
            String safeLesson = sanitizeToSafeSlug(state.lesson);

            Path outputDir = resolveProjectRoot().resolve("output").resolve("users").resolve(safeUser).resolve(safeLesson).resolve("cuts");
            Files.createDirectories(outputDir);

            File sourceFile = resolveSourceVideoFile(state.videoName);
            if (sourceFile == null || !sourceFile.exists()) {
                state.status = CutJobStatus.FAILED;
                state.error = "Không tìm thấy tệp video nguồn: " + state.videoName;
                state.message = "Cắt video thất bại: Không tìm thấy file nguồn";
                log.error("[BatchVideoCutService] Job #{} thất bại: {}", state.jobId, state.error);
                return;
            }

            int total = state.segments.size();
            for (int i = 0; i < total; i++) {
                Segment seg = state.segments.get(i);
                state.current = i + 1;
                state.message = String.format("Đang cắt phân đoạn %d/%d: %s", i + 1, total, seg.topic());
                log.info("[BatchVideoCutService] Job #{} [{}/{}]: {} ({}s -> {}s)",
                    state.jobId, i + 1, total, seg.topic(), seg.start(), seg.end());

                String safeTopic = PathSlugifier.slugify(seg.topic());
                if (safeTopic.isBlank()) {
                    safeTopic = "part_" + (i + 1);
                }
                String clipFileName = String.format("%02d_%s.mp4", i + 1, safeTopic);
                File clipOutputFile = outputDir.resolve(clipFileName).toFile();

                CutResult cutRes = videoCutter.cut(
                    sourceFile,
                    clipOutputFile,
                    seg.start(),
                    seg.end(),
                    state.totalDuration
                );

                if (cutRes.success()) {
                    String r2Url = null;
                    if (r2Service != null) {
                        try {
                            String r2Key = "users/" + safeUser + "/" + safeLesson + "/cuts/" + clipFileName;
                            r2Url = r2Service.uploadFile(clipOutputFile.toPath(), r2Key);
                        } catch (Exception e) {
                            log.warn("[BatchVideoCutService] Không thể upload clip lên R2: {}", e.getMessage());
                        }
                    }

                    CutClipInfo clipInfo = new CutClipInfo(
                        i + 1,
                        clipFileName,
                        seg.topic(),
                        seg.start(),
                        seg.end(),
                        cutRes.start(),
                        cutRes.end(),
                        clipOutputFile.length(),
                        cutRes.executionTimeMs(),
                        r2Url,
                        clipOutputFile.getAbsolutePath()
                    );
                    state.clips.add(clipInfo);
                } else {
                    log.warn("[BatchVideoCutService] Job #{} cắt lỗi clip {}: {}",
                        state.jobId, clipFileName, cutRes.errorMessage());
                }

                state.percent = (int) Math.round(((double) (i + 1) / total) * 90.0);
            }

            // Sinh 2 tệp hồ sơ xuất xưởng (Mục 4 SV1 & Chuẩn B10)
            state.message = "Đang tổng hợp tệp chapters.txt và report.json...";
            Path userLessonDir = resolveProjectRoot().resolve("output").resolve("users").resolve(safeUser).resolve(safeLesson);

            // 1. chapters.txt
            String chaptersContent = generateChaptersContent(state.segments);
            Path chaptersPath = userLessonDir.resolve("chapters.txt");
            Files.writeString(chaptersPath, chaptersContent, StandardCharsets.UTF_8);
            state.chaptersPath = chaptersPath.toAbsolutePath().toString();
            if (r2Service != null) {
                try {
                    state.chaptersUrl = r2Service.uploadFile(chaptersPath, "users/" + safeUser + "/" + safeLesson + "/chapters.txt");
                } catch (Exception e) {
                    log.warn("[BatchVideoCutService] Không thể upload chapters.txt lên R2: {}", e.getMessage());
                }
            }

            // 2. report.json
            Map<String, Object> reportData = generateReportData(state, sourceFile);
            Path reportPath = userLessonDir.resolve("report.json");
            objectMapper.writeValue(reportPath.toFile(), reportData);
            state.reportPath = reportPath.toAbsolutePath().toString();
            if (r2Service != null) {
                try {
                    state.reportUrl = r2Service.uploadFile(reportPath, "users/" + safeUser + "/" + safeLesson + "/report.json");
                } catch (Exception e) {
                    log.warn("[BatchVideoCutService] Không thể upload report.json lên R2: {}", e.getMessage());
                }
            }

            state.status = CutJobStatus.COMPLETED;
            state.percent = 100;
            state.completedAt = System.currentTimeMillis();
            state.message = String.format("Đã xuất bản thành công %d/%d phân đoạn bài giảng.", state.clips.size(), total);
            log.info("[BatchVideoCutService] Job #{} HOÀN TẤT trong {} ms ({} clips)",
                state.jobId, (state.completedAt - state.createdAt), state.clips.size());

        } catch (Exception e) {
            log.error("[BatchVideoCutService] Lỗi nghiêm trọng khi thực thi Job #{}: {}", state.jobId, e.getMessage(), e);
            state.status = CutJobStatus.FAILED;
            state.error = e.getMessage();
            state.message = "Đã xảy ra lỗi khi cắt video: " + e.getMessage();
        }
    }

    /**
     * Tạo nội dung chapters.txt theo chuẩn YouTube / Media Player:
     * Ví dụ:
     * 00:00 - Phần 1: Giới thiệu vòng lặp
     * 00:36 - Phần 2: Cú pháp th:each
     */
    public String generateChaptersContent(List<Segment> segments) {
        if (segments == null || segments.isEmpty()) {
            return "00:00 - Phần 1: Giới thiệu bài giảng\n";
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < segments.size(); i++) {
            Segment seg = segments.get(i);
            String timeStr = formatTimestamp(seg.start());
            String title = (seg.topic() != null && !seg.topic().isBlank()) ? seg.topic() : ("Phần " + (i + 1));
            sb.append(String.format("%s - Phần %d: %s\n", timeStr, i + 1, title));
        }
        return sb.toString();
    }

    /**
     * Chuyển đổi giây thành chuỗi timestamp chuẩn mm:ss hoặc hh:mm:ss.
     */
    public String formatTimestamp(double seconds) {
        long totalSec = (long) Math.max(0.0, seconds);
        long hours = totalSec / 3600;
        long minutes = (totalSec % 3600) / 60;
        long secs = totalSec % 60;
        if (hours > 0) {
            return String.format("%02d:%02d:%02d", hours, minutes, secs);
        } else {
            return String.format("%02d:%02d", minutes, secs);
        }
    }

    /**
     * Sinh cấu trúc dữ liệu báo cáo kỹ thuật report.json.
     */
    public Map<String, Object> generateReportData(JobState state, File sourceFile) {
        Map<String, Object> report = new LinkedHashMap<>();
        report.put("job_id", state.jobId);
        report.put("user", state.user);
        report.put("lesson", state.lesson);
        report.put("source_video", state.videoName);
        report.put("source_file_size_bytes", sourceFile != null && sourceFile.exists() ? sourceFile.length() : 0);
        report.put("total_duration", state.totalDuration);
        report.put("total_segments", state.total);
        report.put("success_count", state.clips.size());
        report.put("failed_count", Math.max(0, state.total - state.clips.size()));
        report.put("created_at", Instant.ofEpochMilli(state.createdAt).toString());
        report.put("completed_at", Instant.ofEpochMilli(state.completedAt > 0 ? state.completedAt : System.currentTimeMillis()).toString());
        report.put("total_execution_time_ms", (state.completedAt > 0 ? state.completedAt : System.currentTimeMillis()) - state.createdAt);

        Map<String, Object> ffmpegConfig = new LinkedHashMap<>();
        ffmpegConfig.put("video_codec", "libx264");
        ffmpegConfig.put("audio_codec", "aac");
        ffmpegConfig.put("preset", "fast");
        ffmpegConfig.put("crf", 22);
        ffmpegConfig.put("movflags", "+faststart");
        ffmpegConfig.put("padding_start_seconds", 0.3);
        ffmpegConfig.put("padding_end_seconds", 0.5);
        report.put("ffmpeg_config", ffmpegConfig);

        report.put("clips", state.clips);
        return report;
    }

    /**
     * Cắt toàn bộ phân đoạn của một job, song song tối đa {@code clipParallelism} clip.
     *
     * <p>Khác luồng batch cũ ({@link #executeJob}): trả về danh sách clip có số liệu
     * THẬT (kích thước tệp, thời gian chạy, đường dẫn) và ghi {@code video_parts} ngay
     * sau mỗi clip. Luồng cũ đẩy việc vào pool rồi trả về ngay nên không biết kết quả.
     *
     * <p>Kết quả giữ đúng thứ tự phân đoạn dù các clip xong lộn xộn — client hiển thị
     * theo chỉ mục, đảo thứ tự là clip 3 nằm chỗ clip 1.
     *
     * <p>Huỷ: kiểm {@code isCancelled} ở ĐẦU mỗi clip, tức giữa hai clip. Clip đang
     * cắt dở vẫn hoàn tất để không để lại tệp hỏng trên đĩa.
     */
    public CutOutcome cutAllClips(CutRequestDTO request,
                                  File sourceFile,
                                  Long videoId,
                                  BooleanSupplier isCancelled,
                                  ProgressSink progress) throws Exception {
        List<Segment> segments = request.segments();
        int total = segments.size();
        if (total == 0) {
            return new CutOutcome(List.of(), false);
        }

        CutClipInfo[] ordered = new CutClipInfo[total];
        AtomicInteger finished = new AtomicInteger();
        AtomicReference<Exception> firstFailure = new AtomicReference<>();
        AtomicBoolean cancelled = new AtomicBoolean(false);

        Runnable[] tasks = new Runnable[total];
        for (int i = 0; i < total; i++) {
            final int idx = i;
            final Segment seg = segments.get(i);
            tasks[i] = () -> {
                if (firstFailure.get() != null) {
                    return;   // clip trước đã hỏng: khỏi cắt tiếp cho tốn CPU
                }
                if (isCancelled != null && isCancelled.getAsBoolean()) {
                    cancelled.set(true);
                    return;
                }
                try {
                    Path outputPath = clipOutputPath(request, idx + 1, seg);
                    CutResult cutRes = cutOneClip(sourceFile, outputPath, seg, request.totalDuration());
                    if (!cutRes.success()) {
                        // Lỗi tạm thời (đĩa đầy, ffmpeg bận) — JobWorker sẽ thử lại.
                        firstFailure.compareAndSet(null, new CutClipException("CUT_FAILED",
                                "Cắt phân đoạn " + (idx + 1) + " thất bại: " + cutRes.errorMessage()));
                        return;
                    }

                    long fileSize = Files.exists(outputPath) ? Files.size(outputPath) : 0L;
                    ordered[idx] = new CutClipInfo(
                            idx + 1,
                            outputPath.getFileName().toString(),
                            seg.topic(),
                            seg.start(),
                            seg.end(),
                            cutRes.start(),
                            cutRes.end(),
                            fileSize,
                            cutRes.executionTimeMs(),
                            null,                                    // url: presigned khi tải (AD-3)
                            outputPath.toAbsolutePath().toString()
                    );

                    // Ghi video_parts ngay; lỗi DB không được làm hỏng job vì clip
                    // đã nằm trên đĩa rồi.
                    try {
                        upsertVideoPart(videoId, idx + 1, seg, outputPath, fileSize);
                    } catch (Exception ex) {
                        log.warn("[BatchVideoCutService] Job {}: không ghi được video_parts cho clip {}: {}",
                                request.lesson(), idx + 1, ex.getMessage());
                    }

                    int done = finished.incrementAndGet();
                    if (progress != null) {
                        int percent = (int) Math.round((done * 100.0) / total);
                        progress.report(percent, "Đang cắt clip " + done + "/" + total
                                + ": " + (seg.topic() != null ? seg.topic() : "phân đoạn " + (idx + 1)));
                    }
                } catch (Exception ex) {
                    firstFailure.compareAndSet(null, new CutClipException("CUT_FAILED",
                            "Không cắt được phân đoạn " + (idx + 1) + ": " + ex.getMessage(), ex));
                }
            };
        }

        runTasks(tasks);

        Exception failure = firstFailure.get();
        if (failure != null) {
            throw failure;
        }

        List<CutClipInfo> clips = new ArrayList<>(total);
        for (CutClipInfo clip : ordered) {
            if (clip != null) {
                clips.add(clip);
            }
        }
        return new CutOutcome(clips, cancelled.get());
    }

    /**
     * Chạy các việc cắt. Có pool thì giao vào pool và chờ xong hết; không có pool
     * (test đơn vị, hoặc cấu hình parallelism = 1) thì chạy lần lượt ngay tại luồng gọi.
     */
    private void runTasks(Runnable[] tasks) throws Exception {
        if (cutPool == null || clipParallelism <= 1) {
            for (Runnable task : tasks) {
                task.run();
            }
            return;
        }

        List<Future<?>> futures = new ArrayList<>(tasks.length);
        for (Runnable task : tasks) {
            futures.add(cutPool.submit(task));
        }
        Exception thrown = null;
        for (Future<?> f : futures) {
            try {
                f.get();
            } catch (ExecutionException e) {
                if (thrown == null) {
                    thrown = e.getCause() instanceof Exception ex ? ex : e;
                }
            }
        }
        if (thrown != null) {
            throw thrown;
        }
    }

    /** Nhận tiến độ từ luồng cắt — tách khỏi JobContext để service không phụ thuộc package job. */
    @FunctionalInterface
    public interface ProgressSink {
        void report(int percent, String message);
    }

    /** Kết quả một lượt cắt: clip theo đúng thứ tự phân đoạn, và cờ người dùng đã huỷ. */
    public record CutOutcome(List<CutClipInfo> clips, boolean cancelled) { }

    /**
     * Đường dẫn tệp đầu ra cho một clip — dùng chung cho cả luồng batch cũ và
     * {@link com.autocut.job.CutJobHandler}, để hai luồng không đặt tên khác nhau.
     */
    public Path clipOutputPath(CutRequestDTO request, int partNo, Segment seg) {
        String safeUser = sanitizeToSafeSlug(request.user());
        String safeLesson = sanitizeToSafeSlug(request.lesson());
        Path outputDir = resolveProjectRoot().resolve("output")
                .resolve("users").resolve(safeUser).resolve(safeLesson).resolve("cuts");
        String safeTopic = PathSlugifier.slugify(seg.topic());
        if (safeTopic == null || safeTopic.isBlank()) {
            safeTopic = "part_" + partNo;
        }
        String clipFileName = String.format("%02d_%s.mp4", partNo, safeTopic);
        return outputDir.resolve(clipFileName);
    }

    /**
     * Cắt MỘT clip và chờ xong. Khác {@link #submitCutJob} ở chỗ trả về kết quả
     * thật để phía gọi biết kích thước tệp và thời gian chạy.
     */
    public CutResult cutOneClip(File sourceFile, Path outputPath, Segment seg, double totalDuration)
            throws IOException, InterruptedException {
        Files.createDirectories(outputPath.getParent());
        return videoCutter.cut(sourceFile, outputPath.toFile(), seg.start(), seg.end(), totalDuration);
    }

    /**
     * Upsert một dòng {@code video_parts} sau khi cắt xong clip (F09 AC-10).
     *
     * <p>Chỉ ghi khi biết {@code videoId} — job tạo trước khi F00 xong thì bỏ
     * qua, vì {@code video_parts.topic_id} là NOT NULL và không suy ra được.
     */
    public void upsertVideoPart(Long videoId, int partNo, Segment seg, Path outputPath, long fileSize) {
        if (videoId == null || topicRepository == null || videoPartRepository == null) {
            return;
        }
        // video_parts khoá theo (topic_id, part_no), KHÔNG theo video_id — phải
        // tra topic thật của video qua section_no/topic_no trong segment.
        List<TopicEntity> topics = topicRepository.findBySectionVideoIdOrderByPositionAsc(videoId);
        TopicEntity topic = topics.stream()
                .filter(t -> t.getSection() != null
                        && Objects.equals(t.getSection().getSectionNo(), seg.sectionNo())
                        && Objects.equals(t.getTopicNo(), seg.topicNo()))
                .findFirst()
                .orElse(null);
        if (topic == null) {
            log.debug("[BatchVideoCutService] video={} chưa có topic section_no={} topic_no={} — bỏ qua video_parts",
                    videoId, seg.sectionNo(), seg.topicNo());
            return;
        }

        String safeUser = "u" + videoId;
        String r2Key = outputPath.toAbsolutePath().toString().replace('\\', '/');
        String cloudUrl = r2Key;

        // Đẩy clip lên R2 nếu có; cắt xong rồi mới có key thật.
        if (r2Service != null) {
            try {
                r2Key = "users/" + safeUser + "/cuts/" + outputPath.getFileName();
                String uploaded = r2Service.uploadFile(outputPath, r2Key);
                if (uploaded != null && !uploaded.isBlank()) {
                    cloudUrl = uploaded;
                }
            } catch (Exception ex) {
                // Không đẩy được R2 thì vẫn ghi bản ghi với đường dẫn cục bộ: AC-10
                // đòi file_size > 0, còn r2_key thật là việc của F11 khi upload xong.
                log.warn("[BatchVideoCutService] Không đẩy được clip {} lên R2: {}",
                        outputPath.getFileName(), ex.getMessage());
            }
        }

        VideoPartEntity part = videoPartRepository
                .findByTopicIdOrderByPartNoAsc(topic.getId()).stream()
                .filter(p -> Objects.equals(p.getPartNo(), partNo))
                .findFirst()
                .orElseGet(VideoPartEntity::new);

        part.setTopic(topic);
        part.setPartNo(partNo);
        part.setStartTime(seg.start());
        part.setEndTime(seg.end());
        part.setR2Key(r2Key);
        part.setCloudUrl(cloudUrl);
        part.setFileSize(fileSize);
        part.setStatus("COMPLETED");
        part.setRenderedAt(Instant.now());
        if (part.getCreatedAt() == null) {
            part.setCreatedAt(Instant.now());
        }
        videoPartRepository.save(part);
    }

    /**
     * Tìm tệp video nguồn trên hệ thống theo độ ưu tiên:
     * 1. Đường dẫn tuyệt đối
     * 2. uploads/
     * 3. input/
     * 4. mock-data/
     */
    public File resolveSourceVideoFile(String videoName) {
        if (videoName == null || videoName.isBlank()) {
            return null;
        }

        File direct = new File(videoName);
        if (direct.exists()) {
            return direct;
        }

        // Nếu videoName là đường dẫn tuyệt đối mà không tồn tại thì không thử ghép relative
        if (direct.isAbsolute()) {
            return null;
        }

        List<Path> baseDirs = List.of(Paths.get("."), Paths.get(".."));
        List<String> subDirs = List.of("uploads", "input", "mock-data");

        for (Path base : baseDirs) {
            for (String sub : subDirs) {
                try {
                    Path candidate = base.resolve(sub).resolve(videoName);
                    if (Files.exists(candidate)) {
                        return candidate.toFile();
                    }
                } catch (Exception ignored) {}
            }
        }

        // Quét uploads/ tìm tệp kết thúc bằng videoName (ví dụ {sha}_{videoName})
        for (Path base : baseDirs) {
            try {
                File uploadsDir = base.resolve("uploads").toFile();
                if (uploadsDir.exists() && uploadsDir.isDirectory()) {
                    File[] files = uploadsDir.listFiles();
                    if (files != null) {
                        for (File f : files) {
                            if (f.getName().endsWith(videoName) || f.getName().contains(videoName)) {
                                return f;
                            }
                        }
                    }
                }
            } catch (Exception ignored) {}
        }

        return null;
    }

    private Path resolveProjectRoot() {
        Path cur = Paths.get("").toAbsolutePath();
        if (cur.getFileName() != null && cur.getFileName().toString().equalsIgnoreCase("backend")) {
            return cur.getParent();
        }
        if (Files.exists(cur.resolve("backend"))) {
            return cur;
        }
        return cur;
    }

    /**
     * Chuẩn hóa chuỗi an toàn chống Path Traversal và dấu tiếng Việt.
     */
    public static String sanitizeToSafeSlug(String input) {
        if (input == null || input.isBlank()) {
            return "safe_item";
        }
        String clean = PathSlugifier.removeAccents(input).trim();
        clean = clean.replaceAll("[\\\\/:*?\"<>|.]", "_");
        clean = clean.replaceAll("[^a-zA-Z0-9_-]", "_");
        clean = clean.replaceAll("_+", "_").replaceAll("^_|_$", "");
        return clean.isBlank() ? "safe_item" : clean;
    }
}

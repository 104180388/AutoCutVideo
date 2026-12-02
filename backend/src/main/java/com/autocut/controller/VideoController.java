package com.autocut.controller;



import com.autocut.dto.Models.Segment;

import com.autocut.dto.Models.SegmentsDTO;

import com.autocut.dto.Models.Sentence;

import com.autocut.dto.Models.TranscriptDTO;

import com.autocut.dto.Models.VideoPart;

import com.autocut.entity.VideoEntity;

import com.autocut.repository.VideoRepository;

import com.autocut.service.CacheService;

import com.autocut.service.CloudflareR2Service;

import com.autocut.service.ConfigService;
import com.autocut.service.CutPointService;
import com.autocut.service.PythonRuntime;
import com.autocut.service.BatchVideoCutService;
import com.autocut.service.SegmentPersistenceService;
import com.autocut.dto.Models.CutPointsDTO;
import com.autocut.dto.Models.CutPoint;
import com.autocut.dto.Models.CutRequestDTO;
import com.autocut.dto.Models.CutJobResponse;
import java.io.File;
import java.io.IOException;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Collectors;
import java.util.Locale;
import java.util.Set;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import com.autocut.video.VideoCutter;
import com.autocut.video.VideoProps;
import com.autocut.video.CutResult;
import com.autocut.video.SafePaths;
import com.autocut.video.PathOutsideRootException;
import com.autocut.video.WaveformGenerator;
import com.autocut.video.WaveformResult;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;

import java.io.InputStream;

import com.fasterxml.jackson.databind.JsonNode;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.slf4j.Logger;

import org.slf4j.LoggerFactory;

import org.springframework.core.io.FileSystemResource;

import org.springframework.core.io.Resource;

import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;

import org.springframework.http.HttpStatus;

import org.springframework.http.ResponseEntity;

import org.springframework.web.bind.annotation.*;

import org.springframework.web.multipart.MultipartFile;



import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

@RestController

@RequestMapping("/api/video")

public class VideoController {



    private static final Logger log = LoggerFactory.getLogger(VideoController.class);

    private final CacheService cacheService;

    private final ConfigService configService;

    private final CloudflareR2Service r2Service;

    private final VideoRepository videoRepository;
    private final VideoCutter videoCutter;
    private final CutPointService cutPointService;
    private final BatchVideoCutService batchVideoCutService;
    private final com.autocut.video.VideoConcat videoConcat;
    private final SegmentPersistenceService segmentPersistenceService;
    private final WaveformGenerator waveformGenerator;
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final ExecutorService exportExecutor = Executors.newFixedThreadPool(4);
    private static final String AI_PROGRESS_PREFIX = "@@PROGRESS@@ ";
    private static final java.util.regex.Pattern VALID_ANALYSIS_ID =
            java.util.regex.Pattern.compile("^[a-zA-Z0-9_-]{8,64}$");
    private static final long ANALYZE_PROGRESS_TTL_MS = 30L * 60L * 1000L;
    private static final int MAX_ANALYZE_PROGRESS_ENTRIES = 200;

    private static final class AnalyzeProgressState {
        final Long ownerUserId;
        volatile String status = "running";
        volatile double percent = 0.0;
        volatile String stage = "prepare";
        volatile String message = "Đang khởi tạo tiến trình phân tích AI...";
        volatile Integer current;
        volatile Integer total;
        volatile long updatedAt = System.currentTimeMillis();

        AnalyzeProgressState(Long ownerUserId) {
            this.ownerUserId = ownerUserId;
        }
    }

    private final Map<String, Map<String, Object>> exportJobs = new ConcurrentHashMap<>();
    private final Map<String, AnalyzeProgressState> analyzeProgressStore = new ConcurrentHashMap<>();

    public VideoController(CacheService cacheService, ConfigService configService, CloudflareR2Service r2Service, VideoRepository videoRepository) {
        this(cacheService, configService, r2Service, videoRepository, new VideoCutter(new VideoProps(), configService), new CutPointService(configService, new ObjectMapper()), new BatchVideoCutService(new VideoCutter(new VideoProps(), configService), r2Service, configService, new ObjectMapper()), new com.autocut.video.VideoConcat(new VideoProps()), null, new WaveformGenerator());
    }

    public VideoController(CacheService cacheService, ConfigService configService, CloudflareR2Service r2Service, VideoRepository videoRepository, VideoCutter videoCutter) {
        this(cacheService, configService, r2Service, videoRepository, videoCutter, new CutPointService(configService, new ObjectMapper()), new BatchVideoCutService(videoCutter, r2Service, configService, new ObjectMapper()), new com.autocut.video.VideoConcat(new VideoProps()), null, new WaveformGenerator());
    }

    public VideoController(CacheService cacheService, ConfigService configService, CloudflareR2Service r2Service, VideoRepository videoRepository, VideoCutter videoCutter, CutPointService cutPointService) {
        this(cacheService, configService, r2Service, videoRepository, videoCutter, cutPointService, new BatchVideoCutService(videoCutter, r2Service, configService, new ObjectMapper()), new com.autocut.video.VideoConcat(new VideoProps()), null, new WaveformGenerator());
    }

    public VideoController(CacheService cacheService, ConfigService configService, CloudflareR2Service r2Service, VideoRepository videoRepository, VideoCutter videoCutter, CutPointService cutPointService, BatchVideoCutService batchVideoCutService) {
        this(cacheService, configService, r2Service, videoRepository, videoCutter, cutPointService, batchVideoCutService, new com.autocut.video.VideoConcat(new VideoProps()), null, new WaveformGenerator());
    }

    public VideoController(CacheService cacheService, ConfigService configService, CloudflareR2Service r2Service, VideoRepository videoRepository, VideoCutter videoCutter, com.autocut.video.VideoConcat videoConcat) {
        this(cacheService, configService, r2Service, videoRepository, videoCutter, new CutPointService(configService, new ObjectMapper()), new BatchVideoCutService(videoCutter, r2Service, configService, new ObjectMapper()), videoConcat, null, new WaveformGenerator());
    }

    public VideoController(CacheService cacheService, ConfigService configService, CloudflareR2Service r2Service, VideoRepository videoRepository, VideoCutter videoCutter, CutPointService cutPointService, BatchVideoCutService batchVideoCutService, com.autocut.video.VideoConcat videoConcat) {
        this(cacheService, configService, r2Service, videoRepository, videoCutter, cutPointService, batchVideoCutService, videoConcat, null, new WaveformGenerator());
    }

    public VideoController(
            CacheService cacheService,
            ConfigService configService,
            CloudflareR2Service r2Service,
            VideoRepository videoRepository,
            VideoCutter videoCutter,
            CutPointService cutPointService,
            BatchVideoCutService batchVideoCutService,
            com.autocut.video.VideoConcat videoConcat,
            SegmentPersistenceService segmentPersistenceService) {
        this(cacheService, configService, r2Service, videoRepository, videoCutter, cutPointService, batchVideoCutService, videoConcat, segmentPersistenceService, new WaveformGenerator());
    }

    @Autowired
    public VideoController(
            CacheService cacheService,
            ConfigService configService,
            CloudflareR2Service r2Service,
            VideoRepository videoRepository,
            VideoCutter videoCutter,
            CutPointService cutPointService,
            BatchVideoCutService batchVideoCutService,
            com.autocut.video.VideoConcat videoConcat,
            @Autowired(required = false) SegmentPersistenceService segmentPersistenceService,
            @Autowired(required = false) WaveformGenerator waveformGenerator) {
        this.cacheService = cacheService;
        this.configService = configService;
        this.r2Service = r2Service;
        this.videoRepository = videoRepository;
        this.videoCutter = videoCutter != null ? videoCutter : new VideoCutter(new VideoProps(), configService);
        this.cutPointService = cutPointService != null ? cutPointService : new CutPointService(configService, objectMapper);
        this.batchVideoCutService = batchVideoCutService != null ? batchVideoCutService : new BatchVideoCutService(this.videoCutter, r2Service, configService, objectMapper);
        this.videoConcat = videoConcat != null ? videoConcat : new com.autocut.video.VideoConcat(new VideoProps());
        this.segmentPersistenceService = segmentPersistenceService;
        this.waveformGenerator = waveformGenerator != null ? waveformGenerator : new WaveformGenerator();
    }



    /**

     * API tải video mới lên hệ thống:

     * - Tính mã băm SHA-256

     * - Lưu bản sao cục bộ vào uploads/

     * - Chạy trực tiếp Whisper + Gemini tạo file transcript tại thư mục riêng transcripts/<tên_video>_transcript.json

     *   và transcripts/<tên_video>/transcript.json

     * - Tự động upload lên Cloudflare R2 (hoặc dùng luồng phát cục bộ nếu chưa config R2)

     * - Lưu metadata vào database VideoRepository

     */

    @PostMapping("/upload-sample")

    public ResponseEntity<Map<String, Object>> uploadSampleVideo(@RequestParam("file") MultipartFile file) {

        if (file.isEmpty()) {

            return ResponseEntity.badRequest().body(Map.of("error", "File video rỗng!"));

        }



        Path tempFile = null;

        try {

            String originalFilename = file.getOriginalFilename() != null ? file.getOriginalFilename() : "sample.mp4";

            Path tempDir = Paths.get("temp");

            if (!Files.exists(tempDir)) {

                Files.createDirectories(tempDir);

            }



            tempFile = tempDir.resolve(System.currentTimeMillis() + "_" + originalFilename);

            try (InputStream is = file.getInputStream()) {

                Files.copy(is, tempFile, StandardCopyOption.REPLACE_EXISTING);

            }



            // Tính mã băm SHA-256

            String hash = cacheService.computeSha256(tempFile);

            String safeSlug = sanitizeStem(originalFilename);
            String ext = "";
            int dot = originalFilename.lastIndexOf('.');
            if (dot > 0) ext = originalFilename.substring(dot).toLowerCase();
            if (ext.isBlank()) ext = ".mp4";
            String safeFilename = safeSlug + ext;

            // Lưu một bản sao tại uploads/ để phục vụ phát trực tiếp hoặc phân tích sau này
            Path projectRoot = resolveProjectRoot();
            Path uploadDir = projectRoot.resolve("uploads");
            if (!Files.exists(uploadDir)) {
                Files.createDirectories(uploadDir);
            }
            Path localFile = uploadDir.resolve(hash + "_" + safeFilename);
            Files.copy(tempFile, localFile, StandardCopyOption.REPLACE_EXISTING);

            // Đo thời lượng thật MỘT LẦN cho cả entity lẫn transcript bên dưới.
            // Đo lại lần hai là chạy ffprobe hai lượt trên cùng một tệp, không mang lại gì.
            double realDuration = probeUploadedDuration(localFile);

            String publicUrl;
            String r2Key = "sample_videos/" + hash.substring(0, Math.min(12, hash.length())) + "_" + safeFilename;

            // Thử upload lên Cloudflare R2 trước, nếu chưa cấu hình thì dùng link stream cục bộ
            try {
                publicUrl = r2Service.uploadFile(tempFile, r2Key);
                log.info("Đã upload video lên Cloudflare R2 thành công: {}", publicUrl);
            } catch (Exception ex) {
                log.warn("Cloudflare R2 chua kich hoat ({}), su dung luong phat cuc bo tai uploads/", ex.getMessage());
                publicUrl = "http://localhost:8080/api/video/stream/" + hash;
            }

            // Lưu thông tin video vào Database
            VideoEntity videoEntity = videoRepository.findBySha256Hash(hash).orElse(new VideoEntity());
            videoEntity.setFileName(originalFilename);
            videoEntity.setSha256Hash(hash);
            videoEntity.setFileSize(file.getSize());
            videoEntity.setR2Key(r2Key);
            videoEntity.setCloudUrl(publicUrl);
            videoEntity.setStatus("UPLOADED");
            // F10 FR-8b tính hạn mức theo phút xử lý từ cột này. Bỏ trống thì quota
            // luôn ra 0 phút, và F46 phải COALESCE(duration,0) cho mọi video.
            if (realDuration > 0) {
                videoEntity.setDuration(realDuration);
            }
            videoRepository.save(videoEntity);

            // BƯỚC: Khởi tạo file transcript ban đầu (Hướng 1: Tách rời upload khỏi quá trình bóc băng AI đồng bộ)
            String transcriptFile = generateTranscriptForUploadedVideo(safeFilename, hash, realDuration);
            TranscriptDTO transcriptDTO = null;

            Path transPath = projectRoot.resolve(transcriptFile);
            if (Files.exists(transPath)) {
                try {
                    transcriptDTO = objectMapper.readValue(transPath.toFile(), TranscriptDTO.class);
                } catch (Exception ex) {
                    log.warn("Không thể đọc transcript vừa tạo {}: {}", transPath, ex.getMessage());
                }
            }

            Map<String, Object> response = new HashMap<>();
            response.put("status", "SUCCESS");
            response.put("file_name", originalFilename);
            response.put("file_size", file.getSize());
            response.put("sha256", hash);
            response.put("cloud_url", publicUrl);
            response.put("transcript_file", transcriptFile);
            if (transcriptDTO != null) {
                response.put("transcript", transcriptDTO);
                // Thời lượng thật (ffprobe) để giao diện dựng thanh tua đúng độ dài,
                // không phụ thuộc vào việc transcript đã có câu thật hay chưa.
                response.put("duration", transcriptDTO.duration());
            }
            // Hướng 1: Video mới upload được khởi tạo ở mode raw (1 đoạn duy nhất), không sinh dummy segments
            response.put("message", "Tải video lên thành công! Hãy bấm 'Phân tích AI' để trích xuất nội dung và phân đoạn.");

            return ResponseEntity.ok(response);



        } catch (IllegalStateException e) {

            return ResponseEntity.status(HttpStatus.PAYLOAD_TOO_LARGE).body(Map.of("error", e.getMessage()));

        } catch (Exception e) {

            log.error("Lỗi khi upload video: {}", e.getMessage(), e);

            return ResponseEntity.internalServerError().body(Map.of("error", "Lỗi server: " + e.getMessage()));

        } finally {

            if (tempFile != null) {

                try {

                    Files.deleteIfExists(tempFile);

                } catch (IOException e) {

                    log.warn("Không thể xóa tệp tạm {}: {}", tempFile, e.getMessage());

                }

            }

        }

    }



    /**
     * Lấy danh sách video từ Neon Postgres (P18).
     * SV4 gọi API này để lấy link video stream R2 và metadata.
     */
    @GetMapping("/list")
    public ResponseEntity<List<VideoEntity>> listVideos() {
        List<VideoEntity> list = videoRepository.findAll().stream()
                .filter(v -> v.getFileName() == null || !v.getFileName().startsWith("temp_test"))
                .toList();
        return ResponseEntity.ok(list);
    }

    /**
     * Lấy thông tin 1 video cụ thể theo ID hoặc lấy video mới nhất (P18).
     */
    @GetMapping("/{id}")
    public ResponseEntity<?> getVideoById(@PathVariable Long id) {
        return videoRepository.findById(id)
                .map(ResponseEntity::ok)
                .orElse(ResponseEntity.notFound().build());
    }

    /**
     * Lấy video mới nhất để SV4 mở lên xem ngay không cần truyền ID.
     */
    @GetMapping("/latest")
    public ResponseEntity<?> getLatestVideo() {
        List<VideoEntity> list = videoRepository.findAll().stream()
                .filter(v -> v.getFileName() == null || !v.getFileName().startsWith("temp_test"))
                .toList();
        if (list.isEmpty()) {
            return ResponseEntity.notFound().build();
        }
        return ResponseEntity.ok(list.get(list.size() - 1));
    }

    /**
     * Khởi tạo file transcript riêng cho video vừa upload tại transcripts/<tên_video>_transcript.json.
     * Hướng 1: Tách rời upload khỏi quá trình bóc băng AI đồng bộ để upload hoàn tất tức thì trong 1-3s.
     * Khi người dùng ấn nút "Phân tích AI", Whisper & Gemini sẽ bóc băng và phân đoạn ngữ nghĩa hoàn chỉnh.
     */
    private String generateTranscriptForUploadedVideo(String originalFilename, String hash,
                                                     double realDuration) {
        Path projectRoot = resolveProjectRoot();
        Path transcriptsDir = projectRoot.resolve("transcripts");
        String videoStem = sanitizeStem(originalFilename);
        String fileName = videoStem + "_transcript.json";
        Path transcriptPath = transcriptsDir.resolve(fileName);

        try {
            if (!Files.exists(transcriptsDir)) {
                Files.createDirectories(transcriptsDir);
            }

            // 1. Nếu video đã có transcript trong cacheService theo hash, nạp ngay
            if (hash != null && !hash.isBlank()) {
                Optional<TranscriptDTO> cachedOpt = cacheService.getCachedTranscript(hash);
                if (cachedOpt.isPresent()) {
                    objectMapper.writerWithDefaultPrettyPrinter().writeValue(transcriptPath.toFile(), cachedOpt.get());
                    log.info("Đã khôi phục transcript từ Cache cho video '{}' tại: {}", originalFilename, transcriptPath.toAbsolutePath());
                    return "transcripts/" + fileName;
                }
            }

            // 2. Nếu file transcript chưa tồn tại, tạo file khởi tạo ban đầu để sẵn sàng lưu trữ.
            // Thời lượng lấy từ ffprobe thật của tệp vừa upload — KHÔNG hard-code, và KHÔNG
            // bịa câu thoại: danh sách câu để rỗng để phía giao diện biết đây chưa phải
            // transcript thật (tránh hiển thị sai thời lượng video trên thanh tua).
            if (!Files.exists(transcriptPath)) {
                TranscriptDTO initialDto = new TranscriptDTO(
                        originalFilename,
                        realDuration,
                        List.of()
                );
                objectMapper.writerWithDefaultPrettyPrinter().writeValue(transcriptPath.toFile(), initialDto);
                log.info("Đã khởi tạo file transcript ban đầu (thời lượng thật {}s) cho video mới tại: {}",
                        realDuration, transcriptPath.toAbsolutePath());
            }
        } catch (IOException ioEx) {
            log.error("Không thể tạo file transcript tại {}: {}", transcriptPath, ioEx.getMessage());
        }

        return "transcripts/" + fileName;
    }

    /**
     * Đo thời lượng thật của video vừa upload bằng ffprobe.
     * Trả 0.0 khi không đo được để phía gọi tự quyết định, không bịa số.
     */
    private double probeUploadedDuration(Path localVideoFile) {
        try {
            if (localVideoFile == null || !Files.exists(localVideoFile)) {
                return 0.0;
            }
            double secs = videoCutter.probeDuration(localVideoFile.toFile());
            if (secs > 0 && Double.isFinite(secs)) {
                return secs;
            }
        } catch (Exception ex) {
            log.warn("Không đo được thời lượng video vừa upload {}: {}", localVideoFile, ex.getMessage());
        }
        return 0.0;
    }

    /** Các thư mục gốc dùng chung trong output — không bao giờ bị dọn tự động. */
    private static final Set<String> SHARED_OUTPUT_DIRS = Set.of("users", "combined", "input", "uploads");

    private static final Set<String> KNOWN_MEDIA_EXTENSIONS = Set.of(
            ".mp4", ".mkv", ".webm", ".mov", ".avi", ".flv", ".wmv", ".m4v", ".ts",
            ".mp3", ".wav", ".m4a", ".aac", ".flac", ".ogg", ".opus", ".wma",
            ".json", ".srt", ".vtt", ".txt"
    );

    private static String stripExtension(String filename) {
        if (filename == null || filename.isBlank()) {
            return "video";
        }
        int dotIdx = filename.lastIndexOf('.');
        if (dotIdx > 0) {
            String ext = filename.substring(dotIdx).toLowerCase(Locale.ROOT);
            if (KNOWN_MEDIA_EXTENSIONS.contains(ext)) {
                return filename.substring(0, dotIdx);
            }
        }
        return filename;
    }

    static String sanitizeStem(String name) {
        if (name == null || name.isBlank()) return "video";
        String raw = stripExtension(name);
        String s = raw.replace("đ", "d").replace("Đ", "D");
        s = java.text.Normalizer.normalize(s, java.text.Normalizer.Form.NFD);
        s = s.replaceAll("\\p{InCombiningDiacriticalMarks}+", "");
        s = s.replaceAll("[\\s.()\\[\\]{}]+", "-");
        s = s.replaceAll("[^a-zA-Z0-9_-]+", "");
        s = s.replaceAll("-+", "-").replaceAll("_+", "_").replaceAll("^[-_]+|[-_]+$", "").toLowerCase(Locale.ROOT);
        return s.isEmpty() ? "video" : s;
    }

    private void saveSegmentsToSegmentsFolder(SegmentsDTO segmentsDTO, String lessonName, String videoName) {
        if (segmentsDTO == null) return;
        try {
            Path segmentsDir = resolveProjectRoot().resolve("segments");
            if (!Files.exists(segmentsDir)) {
                Files.createDirectories(segmentsDir);
            }
            String chosenName = (lessonName != null && !lessonName.isBlank()) ? lessonName : videoName;
            String cleanLesson = sanitizeStem(chosenName);

            Path planFileLesson = segmentsDir.resolve("segments_" + cleanLesson + ".json");
            objectMapper.writerWithDefaultPrettyPrinter().writeValue(planFileLesson.toFile(), segmentsDTO);

            log.info("Đã xuất duy nhất 1 file json phân đoạn vào segments: {}", planFileLesson.toAbsolutePath());
        } catch (Exception ex) {
            log.warn("Lỗi khi lưu file segments vào segments: {}", ex.getMessage());
        }
    }

    private void saveTranscriptToTranscripts(TranscriptDTO transcriptDTO, String videoName) {
        if (transcriptDTO == null) return;
        try {
            Path transcriptsDir = resolveProjectRoot().resolve("transcripts");
            if (!Files.exists(transcriptsDir)) {
                Files.createDirectories(transcriptsDir);
            }
            String cleanStem = sanitizeStem(videoName);
            Path transcriptFile = transcriptsDir.resolve(cleanStem + "_transcript.json");
            objectMapper.writerWithDefaultPrettyPrinter().writeValue(transcriptFile.toFile(), transcriptDTO);
            log.info("Đã xuất duy nhất 1 file transcript vào transcripts: {}", transcriptFile.toAbsolutePath());
        } catch (Exception ex) {
            log.warn("Lỗi khi lưu file transcript vào transcripts: {}", ex.getMessage());
        }
    }



    /**

     * API phát/stream video trực tiếp từ máy chủ theo mã băm SHA-256.

     */

    @GetMapping("/stream/{hash}")

    public ResponseEntity<?> streamVideo(@PathVariable String hash,
                                         @RequestHeader(value = HttpHeaders.RANGE, required = false) String rangeHeader,
                                         jakarta.servlet.http.HttpServletResponse response) {

        // F04: trước đây dùng startsWith(hash) nên hash rỗng hoặc một ký tự
        // khớp với video đầu tiên tìm được — trả video của người khác.
        if (!SafePaths.isSha256(hash)) {
            log.warn("Từ chối stream: mã hash không hợp lệ (độ dài={}), ip={}",
                    hash == null ? -1 : hash.length(), currentRequestIp());
            return ResponseEntity.badRequest().build();
        }

        String lowerHash = hash.toLowerCase(Locale.ROOT);
        for (Path uploadDir : List.of(rootFor("uploads"), Paths.get("uploads"), resolveProjectRoot().resolve("uploads"))) {

            if (Files.exists(uploadDir)) {

                try (var stream = Files.list(uploadDir)) {

                    Optional<Path> found = stream
                            .filter(Files::isRegularFile)
                            .filter(p -> {
                                String name = p.getFileName().toString().toLowerCase(Locale.ROOT);
                                return name.equals(lowerHash)
                                        || name.equals(lowerHash + ".mp4")
                                        || name.startsWith(lowerHash + "_");
                            })
                            .findFirst();

                    if (found.isPresent()) {

                        Path videoPath = found.get();

                        return serveMediaFile(videoPath, videoPath.getFileName().toString(), "inline", rangeHeader, response);

                    }

                } catch (IOException e) {

                    log.warn("Lỗi đọc thư mục uploads: {}", e.getMessage());

                }

            }

        }

        return ResponseEntity.notFound().build();

    }



    /**
     * Trả về dữ liệu mock segments_sample.json cho Frontend hiển thị lên bảng duyệt (SV4).
     */

    @GetMapping("/mock-segments")

    public ResponseEntity<SegmentsDTO> getMockSegments() {

        Path path = findFilePath("mock-data/segments_sample.json");

        if (!Files.exists(path)) {

            log.error("Không tìm thấy mock-data/segments_sample.json tại: {}", path.toAbsolutePath());

            return ResponseEntity.notFound().build();

        }

        try {

            String content = Files.readString(path, StandardCharsets.UTF_8);

            SegmentsDTO dto = objectMapper.readValue(content, SegmentsDTO.class);

            return ResponseEntity.ok(dto);

        } catch (IOException e) {

            log.error("Lỗi đọc segments_sample.json: {}", e.getMessage(), e);

            return ResponseEntity.internalServerError().build();

        }

    }



    /**

     * Trả về dữ liệu mock transcript_sample.json.

     */

    @GetMapping("/mock-transcript")

    public ResponseEntity<TranscriptDTO> getMockTranscript() {

        Path path = findFilePath("mock-data/transcript_sample.json");

        if (!Files.exists(path)) {

            log.error("Không tìm thấy mock-data/transcript_sample.json tại: {}", path.toAbsolutePath());

            return ResponseEntity.notFound().build();

        }

        try {

            String content = Files.readString(path, StandardCharsets.UTF_8);

            TranscriptDTO dto = objectMapper.readValue(content, TranscriptDTO.class);

            return ResponseEntity.ok(dto);

        } catch (IOException e) {

            log.error("Lỗi đọc transcript_sample.json: {}", e.getMessage(), e);

            return ResponseEntity.internalServerError().build();

        }

    }



    /**

     * Kiểm tra trạng thái cache cho mã băm video (P04).

     */

    @GetMapping("/cache/{hash}")

    public ResponseEntity<?> checkCache(@PathVariable String hash) {

        Optional<TranscriptDTO> cached = cacheService.getCachedTranscript(hash);

        if (cached.isPresent()) {

            return ResponseEntity.ok(Map.of(

                    "status", "HIT",

                    "cached", true,

                    "transcript", cached.get()

            ));

        }

        return ResponseEntity.ok(Map.of(

                "status", "MISS",

                "cached", false

        ));

    }



    /**

     * Trả về cấu hình hiện tại từ config.yaml.

     */

    @GetMapping("/config")

    public ResponseEntity<Map<String, Object>> getConfig() {

        return ResponseEntity.ok(configService.getRawConfig());

    }



    /**

     * API Phân tích AI & Semantic Segmentation cho Video (B4, P08):

     * Đọc file transcript từ thư mục riêng transcripts/<tên_video>_transcript.json (hoặc bóc băng mới)

     * và phân đoạn chủ đề bằng Gemini LLM.

     */

    private static boolean isValidAnalysisId(String analysisId) {
        return analysisId != null && VALID_ANALYSIS_ID.matcher(analysisId).matches();
    }

    private static Long resolveCurrentUserId() {
        var auth = org.springframework.security.core.context.SecurityContextHolder.getContext().getAuthentication();
        if (auth != null && auth.getPrincipal() instanceof com.autocut.auth.AuthPrincipal principal) {
            return principal.userId();
        }
        return null;
    }

    private static boolean isCurrentUserAdmin() {
        var auth = org.springframework.security.core.context.SecurityContextHolder.getContext().getAuthentication();
        if (auth != null && auth.getPrincipal() instanceof com.autocut.auth.AuthPrincipal principal) {
            return "ADMIN".equalsIgnoreCase(principal.role());
        }
        return false;
    }

    void initAnalyzeProgress(String analysisId, Long ownerUserId) {
        if (!isValidAnalysisId(analysisId)) return;
        long now = System.currentTimeMillis();
        if (analyzeProgressStore.size() >= MAX_ANALYZE_PROGRESS_ENTRIES) {
            analyzeProgressStore.entrySet().removeIf(e -> now - e.getValue().updatedAt > ANALYZE_PROGRESS_TTL_MS);
        }
        AnalyzeProgressState state = new AnalyzeProgressState(ownerUserId);
        state.percent = 1.0;
        state.stage = "prepare";
        state.message = "Đang khởi động AI Engine...";
        state.updatedAt = now;
        analyzeProgressStore.put(analysisId, state);
    }

    void updateAnalyzeProgress(
            String analysisId,
            double percent,
            String stage,
            String message,
            Integer current,
            Integer total,
            String status
    ) {
        if (!isValidAnalysisId(analysisId)) return;
        AnalyzeProgressState state = analyzeProgressStore.get(analysisId);
        if (state == null) return;
        synchronized (state) {
            if (percent >= 0.0) {
                double clamped = Math.max(0.0, Math.min(100.0, Math.round(percent * 10.0) / 10.0));
                if (clamped < state.percent && !"failed".equals(status)) {
                    return;
                }
                state.percent = clamped;
            }
            if (stage != null && !stage.isBlank()) {
                state.stage = stage;
            }
            if (message != null && !message.isBlank()) {
                state.message = message;
            }
            if (current != null) {
                state.current = current;
            } else if ("finalize".equals(stage) || "completed".equals(stage)) {
                state.current = null;
            }
            if (total != null && total > 0) {
                state.total = total;
            } else if ("finalize".equals(stage) || "completed".equals(stage)) {
                state.total = null;
            }
            if (status != null && !status.isBlank()) {
                state.status = status;
            }
            state.updatedAt = System.currentTimeMillis();
        }
    }

    void consumeAnalyzeProgressLine(String analysisId, String line) {
        if (!isValidAnalysisId(analysisId) || line == null) return;
        int idx = line.indexOf(AI_PROGRESS_PREFIX);
        if (idx < 0) return;
        String jsonPayload = line.substring(idx + AI_PROGRESS_PREFIX.length()).trim();
        if (jsonPayload.isEmpty()) return;
        try {
            JsonNode node = objectMapper.readTree(jsonPayload);
            double pct = node.has("percent") && node.get("percent").isNumber()
                    ? node.get("percent").asDouble()
                    : -1.0;
            String stage = node.has("stage") && node.get("stage").isTextual()
                    ? node.get("stage").asText()
                    : null;
            String message = node.has("message") && node.get("message").isTextual()
                    ? node.get("message").asText()
                    : null;
            Integer current = node.has("current") && node.get("current").isInt()
                    ? node.get("current").asInt()
                    : null;
            Integer total = node.has("total") && node.get("total").isInt()
                    ? node.get("total").asInt()
                    : null;
            updateAnalyzeProgress(analysisId, pct, stage, message, current, total, "running");
        } catch (Exception ex) {
            log.debug("Bỏ qua dòng tiến độ AI không hợp lệ: {}", ex.getMessage());
        }
    }

    @GetMapping("/analyze/progress/{analysisId}")
    public ResponseEntity<?> getAnalyzeProgress(@PathVariable("analysisId") String analysisId) {
        if (!isValidAnalysisId(analysisId)) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of(
                    "status", "NOT_FOUND",
                    "message", "Không tìm thấy tiến trình phân tích AI."
            ));
        }
        AnalyzeProgressState state = analyzeProgressStore.get(analysisId);
        if (state == null) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of(
                    "status", "NOT_FOUND",
                    "message", "Không tìm thấy tiến trình phân tích AI."
            ));
        }
        Long currentUserId = resolveCurrentUserId();
        if (state.ownerUserId != null && currentUserId != null
                && !state.ownerUserId.equals(currentUserId) && !isCurrentUserAdmin()) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of(
                    "status", "NOT_FOUND",
                    "message", "Không tìm thấy tiến trình phân tích AI."
            ));
        }
        Map<String, Object> body = new LinkedHashMap<>();
        synchronized (state) {
            body.put("analysisId", analysisId);
            body.put("status", state.status);
            body.put("percent", state.percent);
            body.put("stage", state.stage);
            body.put("message", state.message);
            if (state.current != null) body.put("current", state.current);
            if (state.total != null) body.put("total", state.total);
            body.put("updatedAt", state.updatedAt);
        }
        return ResponseEntity.ok(body);
    }

    @PostMapping("/analyze")

    public ResponseEntity<?> analyzeVideo(@RequestBody Map<String, Object> request) {

        String rawAnalysisId = request.get("analysisId") != null ? String.valueOf(request.get("analysisId")).trim() : "";
        String analysisId = isValidAnalysisId(rawAnalysisId) ? rawAnalysisId : null;
        if (analysisId != null) {
            initAnalyzeProgress(analysisId, resolveCurrentUserId());
        }

        String videoName = (String) request.getOrDefault("videoName", "video.mp4");

        String lessonName = (String) request.getOrDefault("lesson", videoName);

        String hash = (String) request.getOrDefault("hash", "");
        String url = (String) request.getOrDefault("url", "");
        if (url == null || url.isBlank()) {
            url = (String) request.getOrDefault("videoUrl", "");
        }

        double duration = 0.0;

        if (request.get("duration") instanceof Number num) {

            duration = num.doubleValue();

        }

        if (duration <= 0) {
            duration = 180.0;
        }

        boolean force = Boolean.TRUE.equals(request.get("force")) ||
                "true".equalsIgnoreCase(String.valueOf(request.get("force")));

        // Nếu chưa truyền hash, thử tra cứu mã băm từ Database theo tên file video hoặc CloudUrl
        if (hash.isBlank() && videoRepository != null) {
            try {
                String vNameLow = videoName.toLowerCase();
                for (VideoEntity entity : videoRepository.findAll()) {
                    if (entity.getSha256Hash() == null || entity.getSha256Hash().isBlank()) continue;
                    String eFile = entity.getFileName() != null ? entity.getFileName().toLowerCase() : "";
                    String eCloud = entity.getCloudUrl() != null ? entity.getCloudUrl() : "";

                    boolean matchUrl = url != null && !url.isBlank() && url.equalsIgnoreCase(eCloud);
                    boolean matchName = !eFile.isBlank() && (videoName.equalsIgnoreCase(entity.getFileName()) || vNameLow.contains(eFile) || eFile.contains(vNameLow));

                    if (matchUrl || matchName) {
                        hash = entity.getSha256Hash();
                        log.info("Đã tự động liên kết mã băm '{}' cho video '{}' qua cơ sở dữ liệu.", hash, videoName);
                        break;
                    }
                }
            } catch (Exception ex) {
                log.debug("Không tra cứu được hash từ videoRepository: {}", ex.getMessage());
            }
        }



        // 1. Gọi trực tiếp module Python AI (backend.ai.cli --analyze-backend)

        Path projectRoot = resolveProjectRoot();

        Path tempOut = projectRoot.resolve("cache").resolve("ai_analyze_" + UUID.randomUUID() + ".json");

        // Không được lặng lẽ trả SUCCESS khi AI chưa chạy: giao diện sẽ báo
        // "thành công" mà màn hình không đổi gì, người dùng tưởng ứng dụng treo.
        String pythonFailure = null;

        try {

            Files.createDirectories(tempOut.getParent());

            List<String> command = new ArrayList<>(List.of(

                    resolvePythonExecutable(), "-m", "backend.ai.cli",

                    "--analyze-backend",

                    "--video-name", videoName,

                    "--lesson", lessonName,

                    "--duration", String.valueOf(duration),

                    "--output", tempOut.toAbsolutePath().toString()

            ));

            if (!hash.isBlank()) {
                command.add("--hash");
                command.add(hash);
            }
            if (url != null && !url.isBlank()) {
                command.add("--url");
                command.add(url);
            }
            if (force) {
                command.add("--force");
            }



            log.info("Dang kich hoat module Python AI cho video '{}' (lesson: '{}')...", videoName, lessonName);

            ProcessBuilder pb = new ProcessBuilder(command);

            pb.directory(projectRoot.toFile());

            pb.environment().put("PYTHONPATH", ".");

            pb.environment().put("PYTHONIOENCODING", "utf-8");
            pb.environment().put("PYTHONUNBUFFERED", "1");

            pb.redirectErrorStream(true);



            Process process = pb.start();

            // Đọc stdout theo từng dòng bất đồng bộ: vừa tránh deadlock pipe vừa cập nhật tiến độ @@PROGRESS@@ theo thời gian thực
            final String trackedAnalysisId = analysisId;
            CompletableFuture<String> logFuture = CompletableFuture.supplyAsync(() -> {
                StringBuilder captured = new StringBuilder();
                final int maxCapturedChars = 65536;
                try (BufferedReader reader = new BufferedReader(
                        new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = reader.readLine()) != null) {
                        if (trackedAnalysisId != null && line.contains(AI_PROGRESS_PREFIX)) {
                            consumeAnalyzeProgressLine(trackedAnalysisId, line);
                            continue;
                        }
                        if (captured.length() < maxCapturedChars) {
                            captured.append(line).append('\n');
                        }
                    }
                } catch (Exception e) {
                    log.debug("Lỗi đọc stdout tiến trình Python AI: {}", e.getMessage());
                }
                return captured.toString();
            });

            boolean finished = process.waitFor(10, TimeUnit.MINUTES);
            if (!finished) {
                process.destroyForcibly();
                log.error("Tiến trình Python AI vượt quá thời gian chờ (10 phút) cho video '{}'", videoName);
            }

            String processLog = "";
            try {
                processLog = logFuture.get(5, TimeUnit.SECONDS);
            } catch (Exception ex) {
                log.warn("Không thể thu thập log Python: {}", ex.getMessage());
            }



            if (finished && process.exitValue() == 0 && Files.exists(tempOut)) {

                String jsonContent = Files.readString(tempOut, StandardCharsets.UTF_8);

                JsonNode rootNode = objectMapper.readTree(jsonContent);

                SegmentsDTO segmentsDTO = objectMapper.treeToValue(rootNode.get("segmentsData"), SegmentsDTO.class);

                TranscriptDTO transcriptDTO = objectMapper.treeToValue(rootNode.get("transcript"), TranscriptDTO.class);



                if (!hash.isBlank() && transcriptDTO != null) {
                    cacheService.saveTranscriptCache(hash, transcriptDTO);
                }
                saveTranscriptToTranscripts(transcriptDTO, videoName);
                saveSegmentsToSegmentsFolder(segmentsDTO, lessonName, videoName);

                // B3 & B6 (Thẻ 3.2): Tính điểm cắt âm học cut_points.json và căn chỉnh ranh giới Boundary Snapping
                updateAnalyzeProgress(
                        analysisId,
                        97.0,
                        "finalize",
                        "Đang tính điểm cắt âm học (cut_points) & căn chỉnh ranh giới...",
                        null,
                        null,
                        "running"
                );
                CutPointsDTO cutPointsDTO = null;
                if (transcriptDTO != null && transcriptDTO.sentences() != null && !transcriptDTO.sentences().isEmpty()) {
                    try {
                        cutPointsDTO = cutPointService.calculateCutPoints(transcriptDTO);
                        Path cutPointsPath = projectRoot.resolve("cut_points.json");
                        cutPointService.exportCutPointsJson(cutPointsDTO, cutPointsPath);
                        if (segmentsDTO != null) {
                            segmentsDTO = cutPointService.snapAndFilterSegments(segmentsDTO, transcriptDTO, cutPointsDTO);
                        }
                    } catch (Exception ex) {
                        log.warn("Lỗi khi chấm điểm cut_points hoặc snapping: {}", ex.getMessage());
                    }
                }
                saveTranscriptToTranscripts(transcriptDTO, videoName);

                if (!processLog.isBlank()) {
                    for (String line : processLog.split("\\r?\\n")) {
                        if (line.contains("[GEMINI") || line.contains("[GROQ") || line.contains("[SEGMENTER")
                                || line.contains("[SEGMENT_LLM") || line.contains("[REFINER") || line.contains("[CLI]")) {
                            log.info("[Python AI] {}", line.trim());
                        }
                    }
                }

                log.info("Module Python AI hoàn tất: {} câu transcript, {} phân đoạn, {} điểm cắt.",
                        transcriptDTO != null ? transcriptDTO.sentences().size() : 0,
                        segmentsDTO != null ? segmentsDTO.segments().size() : 0,
                        cutPointsDTO != null ? cutPointsDTO.cutPoints().size() : 0);

                Map<String, Object> respMap = new LinkedHashMap<>();
                respMap.put("status", "SUCCESS");
                respMap.put("mode", "analyzed");
                respMap.put("segmentsData", segmentsDTO);
                respMap.put("transcript", transcriptDTO);
                if (cutPointsDTO != null) {
                    respMap.put("cutPoints", cutPointsDTO);
                }
                respMap.put("message", "Đã phân tích AI và xuất duy nhất 1 file json segment vào folder segments!");

                saveSegmentsToSegmentsFolder(segmentsDTO, lessonName, videoName);
                updateAnalyzeProgress(
                        analysisId,
                        100.0,
                        "completed",
                        "Hoàn tất phân tích AI 100%!",
                        null,
                        null,
                        "completed"
                );
                return ResponseEntity.ok(respMap);

            } else {

                String tail = processLog == null ? ""
                        : (processLog.length() <= 400 ? processLog
                        : processLog.substring(processLog.length() - 400));
                pythonFailure = (finished ? "exit=" + process.exitValue() : "TIMEOUT")
                        + " | " + tail.strip();

                log.warn("Module Python AI trả về mã lỗi {} (hoặc quá thời gian). Log: {}",

                        finished ? process.exitValue() : "TIMEOUT", processLog);

            }

        } catch (Exception e) {

            pythonFailure = e.getMessage();

            log.warn("Không thể thực thi module Python AI ({}), chuyển sang chế độ phân đoạn dự phòng.", e.getMessage());

        } finally {

            try {

                Files.deleteIfExists(tempOut);

            } catch (IOException ignored) {

                // Bỏ qua lỗi xóa file tạm

            }

        }

        // 2. Kiểm tra xem có file transcript thật trong thư mục transcripts/ hoặc cache

        String canonicalStem = sanitizeStem(videoName);

        String safeStem = sanitizeToSafeSlug(videoName);

        String videoStem = stripExtension(videoName);

        Path transcriptsDir = resolveProjectRoot().resolve("transcripts");

        Path candidateTranscript = transcriptsDir.resolve(canonicalStem + "_transcript.json");

        if (!Files.exists(candidateTranscript)) {

            candidateTranscript = transcriptsDir.resolve(safeStem + "_transcript.json");

        }

        if (!Files.exists(candidateTranscript)) {

            candidateTranscript = transcriptsDir.resolve(videoStem + "_transcript.json");

        }

        if (!Files.exists(candidateTranscript)) {

            candidateTranscript = transcriptsDir.resolve(videoStem + " (1)_transcript.json");

        }

        if (!Files.exists(candidateTranscript)) {
            java.util.regex.Matcher m = java.util.regex.Pattern.compile("\\(([^)]+)\\)").matcher(videoName);
            if (m.find()) {
                String innerStem = stripExtension(m.group(1).trim());
                Path innerP = transcriptsDir.resolve(innerStem + "_transcript.json");
                if (Files.exists(innerP)) {
                    candidateTranscript = innerP;
                }
            }
        }

        if (!Files.exists(candidateTranscript) && Files.exists(transcriptsDir)) {
            String normKey = normalizeSearchKey(videoStem);
            java.util.regex.Matcher m = java.util.regex.Pattern.compile("\\(([^)]+)\\)").matcher(videoName);
            String innerNorm = m.find() ? normalizeSearchKey(stripExtension(m.group(1).trim())) : "";

            try (var stream = Files.list(transcriptsDir)) {
                List<Path> files = stream.filter(p -> p.getFileName().toString().endsWith("_transcript.json")).toList();
                for (Path p : files) {
                    String base = p.getFileName().toString().replace("_transcript.json", "");
                    String fileNorm = normalizeSearchKey(base);
                    if (!fileNorm.isBlank() && (fileNorm.equals(normKey) || (!innerNorm.isBlank() && fileNorm.equals(innerNorm)))) {
                        candidateTranscript = p;
                        break;
                    }
                }
            } catch (Exception ignored) {}
        }

        if (!force && Files.exists(candidateTranscript)) {
            try {
                TranscriptDTO existingDto = objectMapper.readValue(candidateTranscript.toFile(), TranscriptDTO.class);
                boolean isDummyPlaceholder = existingDto != null && existingDto.sentences() != null &&
                        (existingDto.sentences().isEmpty() ||
                        (existingDto.sentences().size() <= 1 && existingDto.sentences().get(0).text() != null &&
                                existingDto.sentences().get(0).text().contains("Nội dung bóc băng của video")));
                if (existingDto != null && existingDto.sentences() != null && !existingDto.sentences().isEmpty() && !isDummyPlaceholder) {
                    double transDur = existingDto.duration();
                    // Chỉ sử dụng transcript nếu khớp chính xác tên video hoặc slug
                    boolean matchesVideo = (existingDto.video() != null && (
                            sanitizeToSafeSlug(existingDto.video()).equals(safeStem) ||
                            existingDto.video().equalsIgnoreCase(videoName) ||
                            existingDto.video().equalsIgnoreCase(videoStem)
                    )) || candidateTranscript.getFileName().toString().replace("_transcript.json", "").equalsIgnoreCase(safeStem);

                    if (matchesVideo) {
                        List<Sentence> rawSents = existingDto.sentences();
                        double totalDur = (duration > 0) ? duration : (transDur > 0 ? transDur : 120.0);

                        // 1. Giữ nguyên các câu thoại thực tế và đánh lại mã câu S0001..Sxxxx (không chèn chữ nhạc nền giả)
                        List<Sentence> sents = normalizeFallbackSentences(rawSents);

                        // 2. Chia phân đoạn liên tục 100% - Tuyệt đối không để khoảng trống (Zero Gaps) và ràng buộc cứng <= 7 phút (420.0s)
                        int minSegs = (int) Math.ceil(totalDur / 420.0);
                        int segCount = Math.max(minSegs, Math.min(10, Math.max(2, (int) Math.ceil(sents.size() / 3.0))));
                        int chunkSize = (int) Math.ceil((double) sents.size() / segCount);
                        List<Segment> segList = new ArrayList<>();
                        double currentStart = 0.0;

                        for (int i = 0; i < segCount; i++) {
                            int sIdx = i * chunkSize;
                            if (sIdx >= sents.size()) break;
                            int eIdx = Math.min((i + 1) * chunkSize - 1, sents.size() - 1);
                            Sentence fSent = sents.get(sIdx);
                            Sentence lSent = sents.get(eIdx);

                            double sStart = currentStart;
                            double sEnd;
                            if (i == segCount - 1 || eIdx == sents.size() - 1) {
                                sEnd = totalDur;
                            } else {
                                int nextSIdx = (i + 1) * chunkSize;
                                Sentence nextSent = sents.get(Math.min(nextSIdx, sents.size() - 1));
                                sEnd = Math.round(((lSent.end() + nextSent.start()) / 2.0) * 10.0) / 10.0;
                                if (sEnd <= sStart) {
                                    sEnd = Math.round(lSent.end() * 10.0) / 10.0;
                                }
                            }
                            // Đảm bảo ràng buộc cứng <= 7 phút (420.0s) cho mỗi phân đoạn
                            if (sEnd - sStart > 420.0 && i < segCount - 1) {
                                sEnd = Math.round((sStart + 420.0) * 10.0) / 10.0;
                            }
                            currentStart = sEnd;

                            String secFolder = String.format("%02d_Doan_%d", i + 1, i + 1);
                            String topName = fSent.text().length() > 35 ? fSent.text().substring(0, 35) + "..." : fSent.text();

                            segList.add(new Segment(
                                    "seg_ai_" + (i + 1),
                                    i + 1,
                                    secFolder,
                                    i + 1,
                                    topName,
                                    "doan-" + (i + 1),
                                    fSent.id(),
                                    lSent.id(),
                                    Math.round(sStart * 10.0) / 10.0,
                                    Math.round(sEnd * 10.0) / 10.0,
                                    List.of(new VideoPart(1, sStart, sEnd, String.format("%02d_doan-%d.mp4", i + 1, i + 1)))
                            ));
                        }

                        TranscriptDTO normalizedDto = new TranscriptDTO(existingDto.video(), totalDur, sents);
                        SegmentsDTO segsDto = new SegmentsDTO(videoName, lessonName, "analyzed", false, segList);
                        if (!hash.isBlank()) {
                            cacheService.saveTranscriptCache(hash, normalizedDto);
                        }

                        saveSegmentsToSegmentsFolder(segsDto, lessonName, videoName);
                        saveTranscriptToTranscripts(normalizedDto, videoName);
                        updateAnalyzeProgress(
                                analysisId,
                                100.0,
                                "completed",
                                "Hoàn tất phân tích từ bản bóc băng có sẵn!",
                                null,
                                null,
                                "completed"
                        );

                        return ResponseEntity.ok(Map.of(
                                "status", "SUCCESS",
                                "mode", "analyzed",
                                "segmentsData", segsDto,
                                "transcript", normalizedDto,
                                "message", "Đã phân tích AI và xuất duy nhất 1 file json segment vào folder segments!"
                        ));
                    } else {
                        log.info("Transcript {} (thời lượng: {}s) không khớp với video {} (thời lượng: {}s), tạo phân đoạn chuẩn theo đúng độ dài video.",
                                candidateTranscript.getFileName(), transDur, videoName, duration);
                    }
                }
            } catch (Exception ex) {
                log.warn("Không thể parse transcript {}: {}", candidateTranscript, ex.getMessage());
            }
        }

        // Module AI chết VÀ cũng không có transcript thật nào dùng được: đến đây
        // mới là lúc không có dữ liệu. Trả lỗi thay vì bịa phân đoạn rồi báo
        // SUCCESS — giao diện sẽ hiện "thành công" mà màn hình không đổi gì.
        if (pythonFailure != null) {
            log.error("AI pipeline thất bại và không có transcript dự phòng: {}", pythonFailure);
            updateAnalyzeProgress(
                    analysisId,
                    -1.0,
                    "failed",
                    "Module AI gặp lỗi trong quá trình phân tích.",
                    null,
                    null,
                    "failed"
            );
            return ResponseEntity.status(HttpStatus.BAD_GATEWAY).body(Map.of(
                    "status", "ERROR",
                    "mode", "analyzed",
                    "error", "AI_PIPELINE_FAILED",
                    "message", "Module AI không chạy được và không tìm thấy transcript nào cho video này. "
                            + "Kiểm tra PYTHON_EXE hoặc thư mục backend/.venv.",
                    "detail", abbreviate(pythonFailure)));
        }

        // 3. Chế độ dự phòng (Fallback) nếu chưa có transcript thật
        int fallbackSegCount = Math.max(4, (int) Math.ceil(duration / 420.0));
        double partDur = duration / fallbackSegCount;
        List<Segment> segments = new ArrayList<>();
        List<Sentence> sentences = new ArrayList<>();
        double curS = 0.0;
        for (int i = 1; i <= fallbackSegCount; i++) {
            double curE = (i == fallbackSegCount) ? duration : Math.round((curS + partDur) * 10.0) / 10.0;
            String secFolder = String.format("%02d_Doan%d", i, i);
            String topName = "Phân đoạn " + i;
            String topSlug = "doan-" + i;
            String sId = String.format("S%04d", i);
            segments.add(new Segment(
                    "seg_ai_" + String.format("%02d", i),
                    i,
                    secFolder,
                    i,
                    topName,
                    topSlug,
                    sId,
                    sId,
                    curS,
                    curE,
                    List.of(new VideoPart(1, curS, curE, String.format("%02d_%s.mp4", i, topSlug)))
            ));
            sentences.add(new Sentence(sId, curS, curE, "Nội dung phần " + i + " của " + videoName));
            curS = curE;
        }

        TranscriptDTO transcriptDTO = new TranscriptDTO(videoName, duration, sentences);

        if (!hash.isBlank()) {
            cacheService.saveTranscriptCache(hash, transcriptDTO);
        }

        SegmentsDTO segmentsDTO = new SegmentsDTO(videoName, lessonName, "analyzed", false, segments);

        saveSegmentsToSegmentsFolder(segmentsDTO, lessonName, videoName);
        saveTranscriptToTranscripts(transcriptDTO, videoName);

        return ResponseEntity.ok(Map.of(
                "status", "FALLBACK",
                "mode", "fallback",
                "segmentsData", segmentsDTO,
                "transcript", transcriptDTO,
                "message", "AI bóc băng âm thanh chưa thành công, đang sử dụng phân đoạn dự phòng!"
        ));

    }



    /**
     * API Lưu dự án phân lập theo người dùng và đồng bộ Cloudflare R2 (Thẻ 3.1).
     * Tạo thư mục: output/users/{user}/{lesson}/
     * Ghi 2 file: project.json và segments.json
     * Đồng bộ metadata project.json lên Cloudflare R2: autocut/users/{user}/{lesson}/project.json
     */
    @PostMapping("/save")
    public ResponseEntity<?> saveProject(@RequestBody Map<String, Object> payload) {
        String rawUser = String.valueOf(payload.getOrDefault("user", "admin"));
        String rawLesson = String.valueOf(payload.getOrDefault("lesson", "BaiGiang"));

        String safeUser = rawUser.replaceAll("[^a-zA-Z0-9._-]", "_");
        String safeLesson = rawLesson.replaceAll("[^a-zA-Z0-9._-]", "_");
        if (safeUser.isBlank()) safeUser = "admin";
        if (safeLesson.isBlank()) safeLesson = "BaiGiang";

        try {
            Path userDir = resolveProjectRoot().resolve("output").resolve("users").resolve(safeUser).resolve(safeLesson);
            if (!Files.exists(userDir)) {
                Files.createDirectories(userDir);
            }

            // 1. Ghi file segments.json
            Path segmentsFile = userDir.resolve("segments.json");
            Object segmentsData = payload.get("segments");
            if (segmentsData != null) {
                objectMapper.writerWithDefaultPrettyPrinter().writeValue(segmentsFile.toFile(), segmentsData);
            }

            // 1b. Ghi file peaks.json cạnh file segments.json
            Path peaksFile = userDir.resolve("peaks.json");
            Object peaksPayload = payload.get("peaks");
            if (peaksPayload != null) {
                Map<String, Object> peaksJson = new LinkedHashMap<>();
                peaksJson.put("lesson", safeLesson);
                peaksJson.put("hasAudio", true);
                peaksJson.put("peaks", peaksPayload);
                peaksJson.put("generatedAt", System.currentTimeMillis());
                objectMapper.writerWithDefaultPrettyPrinter().writeValue(peaksFile.toFile(), peaksJson);
                log.info("Đã lưu file peaks.json cạnh segments.json tại: {}", peaksFile.toAbsolutePath());
            }

            // 2. Ghi file project.json
            Path projectFile = userDir.resolve("project.json");
            Map<String, Object> projectMeta = new HashMap<>(payload);
            long nowMs = System.currentTimeMillis();
            projectMeta.put("savedAt", nowMs);
            projectMeta.put("savedDate", java.time.Instant.now().toString());
            projectMeta.put("schemaVersion", "2.0");
            objectMapper.writerWithDefaultPrettyPrinter().writeValue(projectFile.toFile(), projectMeta);

            // 3. Đồng bộ project.json lên Cloudflare R2
            String r2Url = null;
            try {
                if (r2Service != null) {
                    String relativeKey = "users/" + safeUser + "/" + safeLesson + "/project.json";
                    r2Url = r2Service.uploadFile(projectFile, relativeKey);
                    log.info("Đã đồng bộ project.json lên Cloudflare R2: {}", r2Url);
                }
            } catch (Exception r2Ex) {
                log.warn("Không thể đồng bộ dự án lên Cloudflare R2: {}", r2Ex.getMessage());
            }

            // 4. Đồng bộ lưu vào Database Neon Postgres (Thẻ 3.4) nếu tìm thấy VideoEntity
            int dbTopicsCount = 0;
            if (segmentPersistenceService != null && segmentsData != null) {
                try {
                    String videoTarget = String.valueOf(payload.getOrDefault("video", ""));
                    Optional<VideoEntity> matchedVideo = segmentPersistenceService.findVideo(videoTarget);
                    if (matchedVideo.isEmpty()) {
                        matchedVideo = segmentPersistenceService.findVideo(safeLesson);
                    }
                    if (matchedVideo.isPresent()) {
                        List<Segment> segs = objectMapper.convertValue(
                            segmentsData,
                            objectMapper.getTypeFactory().constructCollectionType(List.class, Segment.class)
                        );
                        dbTopicsCount = segmentPersistenceService.saveSegmentsToDatabase(matchedVideo.get().getId(), segs);
                        log.info("Đã đồng bộ {} chủ đề vào Database Neon Postgres cho video id={}", dbTopicsCount, matchedVideo.get().getId());
                    }
                } catch (Exception dbEx) {
                    log.warn("Không thể đồng bộ segments vào Database Neon: {}", dbEx.getMessage());
                }
            }

            log.info("Đã lưu dự án của user '{}' tại: {}", safeUser, userDir.toAbsolutePath());

            Map<String, Object> respMap = new LinkedHashMap<>();
            respMap.put("status", "SAVED");
            respMap.put("user", safeUser);
            respMap.put("lesson", safeLesson);
            respMap.put("directory", userDir.toAbsolutePath().toString());
            respMap.put("localDirectory", userDir.toAbsolutePath().toString());
            respMap.put("r2Url", r2Url != null ? r2Url : "");
            respMap.put("cloudUrl", r2Url != null ? r2Url : "");
            respMap.put("dbTopicsSaved", dbTopicsCount);
            respMap.put("files", List.of(
                "output/users/" + safeUser + "/" + safeLesson + "/project.json",
                "output/users/" + safeUser + "/" + safeLesson + "/segments.json"
            ));
            respMap.put("savedAt", nowMs);
            respMap.put("message", "Đã lưu dự án vào thư mục người dùng: output/users/" + safeUser + "/" + safeLesson);

            return ResponseEntity.ok(respMap);
        } catch (Exception e) {
            log.error("Lỗi khi lưu dự án cho user '{}': {}", safeUser, e.getMessage(), e);
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                    .body(Map.of("error", "Không thể lưu dự án: " + e.getMessage()));
        }
    }

    /**
     * API Lấy cấu trúc phân đoạn từ Database Neon Postgres theo Video ID (Thẻ 3.4).
     */
    @GetMapping("/{id}/segments")
    public ResponseEntity<?> getSegmentsFromDatabase(@PathVariable("id") Long id) {
        if (segmentPersistenceService == null) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(Map.of("error", "Database service chưa kích hoạt"));
        }
        SegmentsDTO segments = segmentPersistenceService.getSegmentsFromDatabase(id);
        if (segments == null) {
            return ResponseEntity.notFound().build();
        }
        return ResponseEntity.ok(segments);
    }

    /**
     * API Lưu trực tiếp cấu trúc phân đoạn vào Database Neon Postgres theo Video ID (Thẻ 3.4).
     */
    @PostMapping("/{id}/segments")
    public ResponseEntity<?> saveSegmentsToDatabase(@PathVariable("id") Long id, @RequestBody List<Segment> segments) {
        if (segmentPersistenceService == null) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(Map.of("error", "Database service chưa kích hoạt"));
        }
        int count = segmentPersistenceService.saveSegmentsToDatabase(id, segments);
        return ResponseEntity.ok(Map.of(
            "status", "SUCCESS",
            "videoId", id,
            "totalTopics", count,
            "message", "Đã lưu " + count + " chủ đề vào Database Neon Postgres thành công!"
        ));
    }

    /**
     * API xóa một phân đoạn (segment) khỏi video trong cơ sở dữ liệu (Thẻ 3.4).
     */
    @DeleteMapping("/{id}/segments/{segmentId}")
    public ResponseEntity<?> deleteSegmentFromDatabase(@PathVariable("id") Long id, @PathVariable("segmentId") String segmentId) {
        if (segmentPersistenceService == null) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(Map.of("error", "Database service chưa kích hoạt"));
        }
        boolean deleted = segmentPersistenceService.deleteSegment(id, segmentId);
        SegmentsDTO updated = segmentPersistenceService.getSegmentsFromDatabase(id);
        return ResponseEntity.ok(Map.of(
            "deleted", deleted,
            "segmentId", segmentId,
            "message", deleted ? ("Đã xóa phân đoạn " + segmentId + " thành công") : ("Không tìm thấy phân đoạn " + segmentId),
            "segments", updated != null ? updated.segments() : List.of()
        ));
    }

    /**
     * API Lấy toàn bộ dữ liệu dự án (segments + transcript) từ Database Neon Postgres (Thẻ 3.4).
     */
    @GetMapping("/{id}/db-project")
    public ResponseEntity<?> getDbProject(@PathVariable("id") Long id) {
        if (segmentPersistenceService == null) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(Map.of("error", "Database service chưa kích hoạt"));
        }
        SegmentsDTO segments = segmentPersistenceService.getSegmentsFromDatabase(id);
        TranscriptDTO transcript = segmentPersistenceService.getTranscriptFromDatabase(id);
        if (segments == null && transcript == null) {
            return ResponseEntity.notFound().build();
        }
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("status", "SUCCESS");
        resp.put("videoId", id);
        resp.put("segments", segments);
        resp.put("transcript", transcript);
        return ResponseEntity.ok(resp);
    }

    /**
     * API Lấy dữ liệu transcript từ bảng transcripts của Database Neon Postgres (Thẻ 3.4).
     */
    @GetMapping("/{id}/transcripts")
    public ResponseEntity<?> getTranscriptFromDatabase(@PathVariable("id") Long id) {
        if (segmentPersistenceService == null) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(Map.of("error", "Database service chưa kích hoạt"));
        }
        TranscriptDTO transcript = segmentPersistenceService.getTranscriptFromDatabase(id);
        if (transcript == null) {
            return ResponseEntity.notFound().build();
        }
        return ResponseEntity.ok(transcript);
    }

    /**
     * API Nạp lại dự án đã lưu của User (Thẻ 3.1 & Phục hồi Workspace Studio).
     * Trả về project.json, segments.json và transcript tương ứng nếu có.
     */
    @GetMapping({"/project", "/load"})
    public ResponseEntity<?> loadProject(
            @RequestParam(value = "lesson", required = false) String rawLesson,
            @RequestParam(value = "user", defaultValue = "admin") String rawUser,
            @RequestParam(value = "video", required = false) String rawVideo) {

        String safeUser = rawUser != null ? rawUser.replaceAll("[^a-zA-Z0-9._-]", "_") : "admin";
        if (safeUser.isBlank()) safeUser = "admin";

        List<String> lessonCandidates = new ArrayList<>();
        if (rawLesson != null && !rawLesson.isBlank()) {
            lessonCandidates.add(rawLesson.replaceAll("[^a-zA-Z0-9._-]", "_"));
            lessonCandidates.add(sanitizeToSafeSlug(rawLesson));
        }
        if (rawVideo != null && !rawVideo.isBlank()) {
            lessonCandidates.add(rawVideo.replaceAll("[^a-zA-Z0-9._-]", "_"));
            lessonCandidates.add(sanitizeToSafeSlug(rawVideo));
            String stem = rawVideo.contains(".") ? rawVideo.substring(0, rawVideo.lastIndexOf('.')) : rawVideo;
            lessonCandidates.add(sanitizeToSafeSlug(stem));
        }

        Path projectRoot = resolveProjectRoot();
        Path foundDir = null;

        for (String candidate : lessonCandidates) {
            Path direct = Paths.get("output", "users", safeUser, candidate);
            if (Files.exists(direct) && Files.isDirectory(direct)) {
                foundDir = direct;
                break;
            }
            Path fromRoot = projectRoot.resolve("output").resolve("users").resolve(safeUser).resolve(candidate);
            if (Files.exists(fromRoot) && Files.isDirectory(fromRoot)) {
                foundDir = fromRoot;
                break;
            }
        }

        if (foundDir == null) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of(
                "status", "NOT_FOUND",
                "message", "Chưa có dự án nào được lưu cho bài học này",
                "user", safeUser
            ));
        }

        try {
            Map<String, Object> responseData = new LinkedHashMap<>();
            responseData.put("status", "SUCCESS");
            responseData.put("user", safeUser);
            responseData.put("directory", foundDir.toAbsolutePath().toString());

            Path projectFile = foundDir.resolve("project.json");
            if (Files.exists(projectFile)) {
                JsonNode projectNode = objectMapper.readTree(projectFile.toFile());
                responseData.put("project", projectNode);
            }

            Path segmentsFile = foundDir.resolve("segments.json");
            if (Files.exists(segmentsFile)) {
                JsonNode segmentsNode = objectMapper.readTree(segmentsFile.toFile());
                responseData.put("segments", segmentsNode);
            }

            Path peaksFile = foundDir.resolve("peaks.json");
            if (Files.exists(peaksFile)) {
                JsonNode peaksNode = objectMapper.readTree(peaksFile.toFile());
                responseData.put("peaks", peaksNode);
            }

            // Tìm transcript tương ứng nếu có
            String videoName = rawVideo;
            if ((videoName == null || videoName.isBlank()) && responseData.containsKey("project")) {
                JsonNode proj = (JsonNode) responseData.get("project");
                if (proj.has("video")) {
                    videoName = proj.get("video").asText();
                }
            }

            if (videoName != null && !videoName.isBlank()) {
                String safeSlug = sanitizeToSafeSlug(videoName);
                Path transP = projectRoot.resolve("transcripts").resolve(safeSlug + "_transcript.json");
                if (!Files.exists(transP)) {
                    transP = Paths.get("transcripts", safeSlug + "_transcript.json");
                }
                if (Files.exists(transP)) {
                    JsonNode transNode = objectMapper.readTree(transP.toFile());
                    responseData.put("transcript", transNode);
                }
            }

            return ResponseEntity.ok(responseData);
        } catch (Exception e) {
            log.error("Lỗi khi nạp dự án từ {}: {}", foundDir, e.getMessage(), e);
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body(Map.of(
                "status", "ERROR",
                "error", "Lỗi đọc tệp dự án: " + e.getMessage()
            ));
        }
    }

    /**
     * API Đọc dữ liệu sóng âm thật (peaks.json) cho Frontend (SV4) vẽ Timeline.
     * Đọc file peaks.json nằm cạnh file segments.json hoặc trích xuất bằng ffmpeg nếu chưa có.
     */
    @GetMapping("/peaks")
    public ResponseEntity<?> getPeaks(
            @RequestParam(value = "lesson", defaultValue = "BaiGiang") String rawLesson,
            @RequestParam(value = "user", defaultValue = "admin") String rawUser,
            @RequestParam(value = "video", required = false) String rawVideo) {

        // F20: lesson là tiêu đề bài học thật (tiếng Việt, khoảng trắng, ngoặc),
        // nên phải dùng isSafeSegment — isSafeSlug chỉ cho ASCII nên trả 400 nhầm.
        // isSafeSegment vẫn cấm dấu phân cách và "." / ".." nên không thoát thư mục được.
        if (rawLesson == null || !SafePaths.isSafeSegment(rawLesson)) {
            log.warn("Chặn getPeaks: lesson không hợp lệ ('{}')", rawLesson);
            return ResponseEntity.badRequest().body(Map.of(
                    "status", "BAD_REQUEST",
                    "error", "Tên bài học không hợp lệ"));
        }
        if (rawUser == null || !SafePaths.isSafeSlug(rawUser)) {
            log.warn("Chặn getPeaks: user không hợp lệ ('{}')", rawUser);
            return ResponseEntity.badRequest().body(Map.of(
                    "status", "BAD_REQUEST",
                    "error", "Tên user không hợp lệ"));
        }

        // Giữ đúng quy ước thư mục của saveProject: tên thư mục là bản đã lọc ASCII.
        // Không lọc thì getPeaks không tìm thấy peaks.json mà saveProject vừa ghi.
        String safeUser = rawUser.replaceAll("[^a-zA-Z0-9._-]", "_");
        String safeLesson = rawLesson.replaceAll("[^a-zA-Z0-9._-]", "_");
        if (safeUser.isBlank()) safeUser = "admin";
        if (safeLesson.isBlank()) safeLesson = "BaiGiang";

        Path projectRoot = resolveProjectRoot();
        Path userDir = projectRoot.resolve("output").resolve("users").resolve(safeUser).resolve(safeLesson);
        Path peaksFile = userDir.resolve("peaks.json");

        // 1. Kiểm tra nếu file peaks.json đã tồn tại cạnh segments.json
        if (Files.exists(peaksFile)) {
            try {
                JsonNode node = objectMapper.readTree(peaksFile.toFile());
                return ResponseEntity.ok(node);
            } catch (Exception e) {
                log.warn("Không thể đọc file peaks.json tại {}: {}", peaksFile, e.getMessage());
            }
        }

        // 2. Nếu chưa có peaks.json, tìm video nguồn trong uploads để trích xuất và lưu vào peaks.json
        Path videoPath = null;
        if (rawVideo != null && !rawVideo.isBlank()) {
            // F04: resolve thẳng không chặn được đường dẫn tuyệt đối — Path.resolve trả về
            // chính path tuyệt đối, nên ?video=C:/Windows/win.ini đọc được ngoài uploads.
            try {
                Path candidate = SafePaths.resolveWithin(rootFor("uploads"), rawVideo);
                if (Files.isRegularFile(candidate)) {
                    videoPath = candidate;
                }
            } catch (PathOutsideRootException e) {
                log.warn("Chặn getPeaks: video nằm ngoài thư mục uploads ('{}'), ip={}",
                        abbreviate(rawVideo), currentRequestIp());
            }
        }

        if (videoPath != null && Files.exists(videoPath)) {
            WaveformResult result = waveformGenerator.extractPeaksWithCache(videoPath, 10, peaksFile, cacheService, safeLesson);
            if (Files.exists(peaksFile)) {
                try {
                    JsonNode node = objectMapper.readTree(peaksFile.toFile());
                    return ResponseEntity.ok(node);
                } catch (Exception ignored) {}
            }
            return ResponseEntity.ok(result);
        }

        return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of(
                "status", "NOT_FOUND",
                "message", "Chưa có dữ liệu sóng âm peaks.json cho bài học " + safeLesson
        ));
    }

    public ResponseEntity<?> renderSegments(SegmentsDTO segments) {
        if (segments == null) {
            return ResponseEntity.badRequest().body(Map.of("error", "Payload segments null"));
        }
        Map<String, Object> map = objectMapper.convertValue(segments, Map.class);
        return renderSegments(map);
    }

    /**
     * Tiếp nhận segments đã duyệt từ Frontend gửi sang để thực hiện cắt video vật lý bằng FFmpeg (B10).
     */
    public ResponseEntity<?> renderSegments(Map<String, Object> payload) {
        return renderSegments(payload, false);
    }

    @PostMapping("/render")
    public ResponseEntity<?> renderSegments(
            @RequestBody Map<String, Object> payload,
            @RequestParam(value = "async", defaultValue = "false") boolean async) {
        if (async || isAsyncPayload(payload)) {
            return submitAsyncExport(() -> executeRenderSegments(payload));
        }
        return executeRenderSegments(payload);
    }

    private ResponseEntity<?> executeRenderSegments(Map<String, Object> payload) {
        String lesson = (String) payload.getOrDefault("lesson", "Bai05_VongLap");
        String videoName = (String) payload.getOrDefault("video", "vibe_short.mp4");
        String defaultVideoHash = payload.get("videoHash") != null ? String.valueOf(payload.get("videoHash")).trim() : "";
        String defaultVideoUrl = payload.get("videoUrl") != null ? String.valueOf(payload.get("videoUrl")).trim() : "";
        List<?> rawSegments = (List<?>) payload.getOrDefault("segments", List.of());
        String user = (String) payload.get("user");
        log.info("Tiếp nhận yêu cầu cắt video: user={}, lesson={}, video={}, số phân đoạn={}", user, lesson, videoName, rawSegments.size());

        // F04: chặn path traversal (/, \, ..) trong lesson; đồng thời chuẩn hoá ký tự đặc biệt Windows (:, *, ?...)
        // để tiêu đề video thực tế không bị từ chối 400 oan.
        if (isInvalidLessonParam(lesson)) {
            log.warn("Chặn cắt video: lesson không hợp lệ ('{}'), ip={}",
                    abbreviate(lesson), currentRequestIp());
            return ResponseEntity.badRequest().body(Map.of(
                    "status", "ERROR",
                    "error", "Tên bài học không hợp lệ"));
        }
        String safeLessonDir = sanitizeFolderSegment(lesson);

        try {
            Path root = outputRoot();
            Path scope = root;
            if (user != null && !user.isBlank()) {
                String safeUser = user.replaceAll("[^a-zA-Z0-9_.-]", "_");
                scope = root.resolve("users").resolve(safeUser);
            }
            Path outputDir = SafePaths.resolveWithin(scope, safeLessonDir);

            if (!Files.exists(outputDir)) {
                Files.createDirectories(outputDir);
            }

            List<Map<String, Object>> renderedFiles = new ArrayList<>();
            int successCount = 0;
            String lastCutError = null;

            for (Object segObj : rawSegments) {
                if (!(segObj instanceof Map<?, ?> rawMap)) continue;
                @SuppressWarnings("unchecked")
                Map<String, Object> segMap = (Map<String, Object>) rawMap;

                String segVideoName = firstNonBlankString(segMap.get("videoName"), videoName);
                String segVideoHash = firstNonBlankString(segMap.get("videoHash"), defaultVideoHash);
                String segVideoUrl = firstNonBlankString(segMap.get("videoUrl"), defaultVideoUrl);
                String segSourcePath = resolveMergeVideoSource(segVideoName, segVideoHash, segVideoUrl);
                if (segSourcePath == null || segSourcePath.isBlank()) {
                    return ResponseEntity.badRequest().body(Map.of(
                            "status", "ERROR",
                            "error", "Không tìm thấy video nguồn khớp với '" + abbreviate(segVideoName)
                                    + "'. Vui lòng kiểm tra hoặc tải video lên trước."));
                }
                log.info("Nguồn video để cắt đoạn: {}", segSourcePath);

                Object partsObj = segMap.get("parts");
                if (partsObj instanceof List<?> partsList && !partsList.isEmpty()) {
                    for (Object pObj : partsList) {
                        if (!(pObj instanceof Map<?, ?> rawPMap)) continue;
                        @SuppressWarnings("unchecked")
                        Map<String, Object> pMap = (Map<String, Object>) rawPMap;
                        String rawRelFile = pMap.get("file") != null ? String.valueOf(pMap.get("file")) : "";
                        String relFile = sanitizeRelativeClipPath(rawRelFile, "part_" + (successCount + 1) + ".mp4");
                        double start = pMap.get("start") instanceof Number n ? n.doubleValue() : 0.0;
                        double end = pMap.get("end") instanceof Number n ? n.doubleValue() : 0.0;

                        File outFile = SafePaths.resolveWithin(outputDir, relFile).toFile();
                        log.info("Đang thực hiện cắt clip: {} [{} -> {}]", relFile, start, end);
                        CutResult cutResult = videoCutter.cut(segSourcePath, outFile.getAbsolutePath(), start, end);

                        if (cutResult.success()) {
                            successCount++;
                            renderedFiles.add(Map.of(
                                "file", relFile,
                                "sizeBytes", cutResult.outputSizeBytes(),
                                "executionMs", cutResult.executionTimeMs(),
                                "path", outFile.getAbsolutePath()
                            ));
                        } else {
                            lastCutError = cutResult.errorMessage();
                        }
                    }
                } else {
                    String slug = segMap.get("slug") != null ? String.valueOf(segMap.get("slug")) : "clip";
                    double start = segMap.get("start") instanceof Number n ? n.doubleValue() : 0.0;
                    double end = segMap.get("end") instanceof Number n ? n.doubleValue() : 0.0;
                    String relFile = sanitizeRelativeClipPath(slug + ".mp4", "clip_" + (successCount + 1) + ".mp4");

                    File outFile = SafePaths.resolveWithin(outputDir, relFile).toFile();
                    CutResult cutResult = videoCutter.cut(segSourcePath, outFile.getAbsolutePath(), start, end);
                    if (cutResult.success()) {
                        successCount++;
                        renderedFiles.add(Map.of(
                            "file", relFile,
                            "sizeBytes", cutResult.outputSizeBytes(),
                            "executionMs", cutResult.executionTimeMs(),
                            "path", outFile.getAbsolutePath()
                        ));
                    } else {
                        lastCutError = cutResult.errorMessage();
                    }
                }
            }

            if (!rawSegments.isEmpty() && successCount == 0) {
                String errMsg = (lastCutError != null && !lastCutError.isBlank())
                        ? lastCutError
                        : "Không thể cắt phân đoạn video nào. Vui lòng kiểm tra nguồn video và FFmpeg.";
                return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body(Map.of(
                        "status", "ERROR",
                        "error", errMsg
                ));
            }

            // Chỉ ghép nối thêm file tổng hợp khi client yêu cầu tường minh (autoConcat=true) để cắt nhanh tối đa
            boolean autoConcat = Boolean.parseBoolean(String.valueOf(payload.getOrDefault("autoConcat", "false")));
            String combinedFilePath = null;
            if (autoConcat && renderedFiles.size() >= 2) {
                List<File> clipsToConcat = new ArrayList<>();
                for (Map<String, Object> rf : renderedFiles) {
                    Object p = rf.get("path");
                    if (p != null) {
                        clipsToConcat.add(new File(String.valueOf(p)));
                    }
                }
                File combinedOut = SafePaths.resolveWithin(outputDir, safeLessonDir + "_full.mp4").toFile();
                com.autocut.video.ConcatResult concatRes = videoConcat.concat(clipsToConcat, combinedOut);
                if (concatRes.success()) {
                    combinedFilePath = combinedOut.getAbsolutePath();
                    log.info("Đã tự động ghép thành công {} clip thành: {}", clipsToConcat.size(), combinedFilePath);
                } else {
                    log.warn("Tự động ghép nối {} clip thất bại: {}", clipsToConcat.size(), concatRes.errorMessage());
                }
            }

            Map<String, Object> respMap = new HashMap<>();
            respMap.put("status", "COMPLETED");
            respMap.put("engine", "FFmpeg libx264 (SV1)");
            respMap.put("lesson", safeLessonDir);
            respMap.put("totalRendered", successCount);
            respMap.put("renderedFiles", renderedFiles);
            respMap.put("outputDirectory", outputDir.toAbsolutePath().toString());
            respMap.put("message", "Đã cắt thành công " + successCount + " clip bằng FFmpeg! Lưu tại thư mục output/" + safeLessonDir);
            if (combinedFilePath != null) {
                respMap.put("combinedFile", combinedFilePath);
            }

            return ResponseEntity.ok(respMap);
        } catch (PathOutsideRootException e) {
            return ResponseEntity.badRequest().body(Map.of(
                    "status", "ERROR",
                    "error", "Đường dẫn đầu ra không hợp lệ"
            ));
        } catch (Exception e) {
            log.error("Không thể hoàn tất cắt video: {}", e.getMessage(), e);
            return ResponseEntity.internalServerError().body(Map.of(
                "status", "ERROR",
                "error", e.getMessage() != null ? e.getMessage() : "Lỗi máy chủ khi cắt video"
            ));
        }
    }

    private static boolean isInvalidLessonParam(String lesson) {
        return lesson == null || lesson.isBlank() || ".".equals(lesson) || "..".equals(lesson)
                || lesson.contains("/") || lesson.contains("\\") || lesson.contains("..");
    }

    private static String sanitizeFolderSegment(String value) {
        String clean = value.replaceAll("[<>:\"|?*\\x00-\\x1f]+", "_").trim();
        clean = clean.replaceAll("[. ]+$", "");
        return clean.isBlank() ? "lesson" : clean;
    }

    private static String sanitizeRelativeClipPath(String rawRelFile, String fallbackFile) {
        if (rawRelFile == null || rawRelFile.isBlank() || "null".equalsIgnoreCase(rawRelFile.trim())) {
            return fallbackFile;
        }
        String normalized = rawRelFile.trim().replace('\\', '/');
        String[] segments = normalized.split("/");
        List<String> safeSegments = new ArrayList<>();
        for (String seg : segments) {
            if (seg == null || seg.isBlank() || ".".equals(seg)) {
                continue;
            }
            if ("..".equals(seg)) {
                throw new PathOutsideRootException("Đường dẫn tệp con chứa '..'");
            }
            safeSegments.add(sanitizeFolderSegment(seg));
        }
        if (safeSegments.isEmpty()) {
            return fallbackFile;
        }
        return String.join("/", safeSegments);
    }

    /**
     * API Khởi tạo tác vụ cắt video bài giảng theo lô bất đồng bộ (Thẻ 3.3).
     * Phản hồi ngay HTTP 202 ACCEPTED với jobId để Client theo dõi tiến trình.
     */
    @PostMapping("/cut")
    public ResponseEntity<?> startBatchCut(@RequestBody CutRequestDTO request) {
        try {
            CutJobResponse response = batchVideoCutService.submitCutJob(request);
            return ResponseEntity.status(HttpStatus.ACCEPTED).body(response);
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
        } catch (Exception e) {
            log.error("Lỗi khi khởi tạo job cắt video: {}", e.getMessage(), e);
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                    .body(Map.of("error", "Lỗi máy chủ nội bộ: " + e.getMessage()));
        }
    }

    /**
     * Tải về clip con đã cắt trong thư mục output (GET /api/video/download-clip?path=...).
     */
    @GetMapping("/download-clip")
    public ResponseEntity<?> downloadClip(@RequestParam("path") String filePath,
                                          @RequestParam(value = "inline", defaultValue = "false") boolean inline,
                                          @RequestHeader(value = HttpHeaders.RANGE, required = false) String rangeHeader,
                                          jakarta.servlet.http.HttpServletResponse response) {
        Path root = outputRoot();

        // F04: trước đây `Paths.get(filePath)` được dùng trước tiên nên
        // ?path=.env trả về nguyên nội dung tệp — lộ toàn bộ key.
        Path target;
        try {
            target = SafePaths.resolveWithin(root, filePath);
        } catch (PathOutsideRootException e) {
            log.warn("Chặn tải clip ngoài thư mục cho phép: input='{}', gốc='{}', ip={}",
                    abbreviate(filePath), root, currentRequestIp());
            return ResponseEntity.badRequest().build();
        }

        if (!Files.isRegularFile(target)) {
            log.warn("Không tìm thấy tệp clip để tải về: {}", abbreviate(filePath));
            return ResponseEntity.notFound().build();
        }
        if (!hasAllowedClipExtension(target)) {
            log.warn("Chặn tải tệp có đuôi không cho phép: {}", target.getFileName());
            return ResponseEntity.badRequest().build();
        }

        String fileName = target.getFileName().toString();
        return serveMediaFile(target, fileName, inline ? "inline" : "attachment", rangeHeader, response);
    }

    /**
     * Dọn thư mục clip đã xuất (DELETE /api/video/export-dir?path=...).
     *
     * <p>Clip đã cắt chỉ cần tồn tại trong lúc người dùng mở bảng kết quả để xem trước / tải về.
     * Đóng bảng xong thì xoá, tránh để rác tích tụ trong {@code output/}. Chỉ xoá bên trong
     * thư mục output và không bao giờ xoá chính các thư mục gốc dùng chung.
     */
    @DeleteMapping("/export-dir")
    public ResponseEntity<Map<String, Object>> deleteExportDirectory(@RequestParam("path") String dirPath) {
        Path root = outputRoot();
        Path target;
        try {
            target = SafePaths.resolveWithin(root, dirPath).toAbsolutePath().normalize();
        } catch (PathOutsideRootException e) {
            log.warn("Chặn xoá thư mục ngoài output: input='{}'", abbreviate(dirPath));
            return ResponseEntity.badRequest().body(Map.of("status", "FAILED", "error", "Đường dẫn không hợp lệ"));
        }

        Path rootAbs = root.toAbsolutePath().normalize();
        Path relative = rootAbs.relativize(target);
        String firstSegment = relative.getNameCount() > 0 ? relative.getName(0).toString() : "";
        if (target.equals(rootAbs) || firstSegment.isBlank()
                || (relative.getNameCount() < 2 && SHARED_OUTPUT_DIRS.contains(firstSegment))) {
            log.warn("Chặn xoá thư mục gốc dùng chung trong output: {}", relative);
            return ResponseEntity.badRequest().body(Map.of("status", "FAILED", "error", "Không được xoá thư mục gốc"));
        }

        if (!Files.exists(target)) {
            // Đã xoá trước đó (người dùng đóng/mở bảng nhiều lần) — coi như thành công.
            return ResponseEntity.ok(Map.of("status", "SUCCESS", "deletedFiles", 0));
        }

        long deleted = 0;
        try (var paths = Files.walk(target)) {
            List<Path> all = paths.sorted(Comparator.reverseOrder()).collect(Collectors.toList());
            for (Path p : all) {
                if (Files.isRegularFile(p)) {
                    deleted++;
                }
                Files.deleteIfExists(p);
            }
        } catch (IOException e) {
            log.warn("Không dọn được thư mục xuất '{}': {}", abbreviate(dirPath), e.getMessage());
            return ResponseEntity.internalServerError().body(Map.of("status", "FAILED", "error", "Không xoá được thư mục xuất"));
        }

        log.info("Đã dọn thư mục xuất '{}' ({} mục)", abbreviate(dirPath), deleted);
        return ResponseEntity.ok(Map.of("status", "SUCCESS", "deletedFiles", deleted));
    }

    private static final long MAX_OPEN_RANGE_CHUNK_BYTES = 2L * 1024 * 1024;

    /**
     * Trả tệp media kèm hỗ trợ HTTP Range (206) để trình duyệt tải nối tiếp,
     * resume khi mất mạng và tua được khi phát. Không có Range → trả 200 như cũ.
     */
    private ResponseEntity<?> serveMediaFile(Path target, String fileName, String dispositionType, String rangeHeader,
                                             jakarta.servlet.http.HttpServletResponse response) {
        long length;
        try {
            length = Files.size(target);
        } catch (IOException e) {
            log.warn("Không đọc được kích thước tệp {}: {}", fileName, e.getMessage());
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).build();
        }

        String disposition = dispositionType + "; filename=\"" + fileName + "\"";
        long start = 0;
        long end = length - 1;
        boolean partial = false;

        if (rangeHeader != null && rangeHeader.startsWith("bytes=")) {
            String spec = rangeHeader.substring("bytes=".length()).trim();
            int comma = spec.indexOf(',');
            if (comma >= 0) {
                spec = spec.substring(0, comma).trim();
            }
            int dash = spec.indexOf('-');
            if (dash >= 0) {
                String rawStart = spec.substring(0, dash).trim();
                String rawEnd = spec.substring(dash + 1).trim();
                try {
                    if (!rawStart.isEmpty()) {
                        start = Long.parseLong(rawStart);
                        if (!rawEnd.isEmpty()) {
                            end = Long.parseLong(rawEnd);
                        } else {
                            // Giới hạn mỗi chunk mở (bytes=start-) tối đa 2MB để kéo tua nhanh không nghẽn luồng Tomcat
                            end = Math.min(length - 1, start + MAX_OPEN_RANGE_CHUNK_BYTES - 1);
                        }
                    } else if (!rawEnd.isEmpty()) {
                        // "bytes=-500" = 500 byte cuối
                        start = Math.max(0, length - Long.parseLong(rawEnd));
                    }
                    partial = true;
                } catch (NumberFormatException e) {
                    partial = false;
                }
            }
        }

        if (partial && (start >= length || start > end)) {
            // Range không hợp lệ hoặc vượt kích thước tệp
            response.setStatus(HttpStatus.REQUESTED_RANGE_NOT_SATISFIABLE.value());
            response.setHeader(HttpHeaders.CONTENT_RANGE, "bytes */" + length);
            return null;
        }

        if (partial) {
            end = Math.min(end, length - 1);
            long contentLength = end - start + 1;

            response.setStatus(HttpStatus.PARTIAL_CONTENT.value());
            response.setContentType("video/mp4");
            response.setHeader(HttpHeaders.ACCEPT_RANGES, "bytes");
            response.setHeader(HttpHeaders.CONTENT_RANGE, "bytes " + start + "-" + end + "/" + length);
            response.setHeader(HttpHeaders.CONTENT_DISPOSITION, disposition);
            response.setContentLengthLong(contentLength);

            // Ghi trực tiếp bằng RandomAccessFile: seek O(1), không cần bộ chuyển đổi message của Spring
            try (java.io.RandomAccessFile raf = new java.io.RandomAccessFile(target.toFile(), "r")) {
                raf.seek(start);
                jakarta.servlet.ServletOutputStream out = response.getOutputStream();
                byte[] buffer = new byte[64 * 1024];
                long remaining = contentLength;
                while (remaining > 0) {
                    int read = raf.read(buffer, 0, (int) Math.min(buffer.length, remaining));
                    if (read == -1) {
                        break;
                    }
                    out.write(buffer, 0, read);
                    remaining -= read;
                }
                out.flush();
            } catch (IOException e) {
                log.warn("Lỗi khi gửi phần Range của {}: {}", fileName, e.getMessage());
            }
            return null;
        }

        response.setStatus(HttpStatus.OK.value());
        response.setContentType("video/mp4");
        response.setHeader(HttpHeaders.ACCEPT_RANGES, "bytes");
        response.setHeader(HttpHeaders.CONTENT_DISPOSITION, disposition);
        response.setContentLengthLong(length);
        try (InputStream in = Files.newInputStream(target)) {
            in.transferTo(response.getOutputStream());
            response.getOutputStream().flush();
        } catch (IOException e) {
            log.warn("Lỗi khi gửi tệp {}: {}", fileName, e.getMessage());
        }
        return null;
    }

    /**
     * API Thăm dò trạng thái tiến trình cắt video theo jobId (Thẻ 3.3).
     */
    @GetMapping("/cut/status")
    public ResponseEntity<?> getCutJobStatus(@RequestParam("jobId") String jobId) {
        CutJobResponse response = batchVideoCutService.getJobStatus(jobId);
        if (response == null) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND)
                    .body(Map.of("error", "Không tìm thấy tác vụ với mã: " + jobId));
        }
        return ResponseEntity.ok(response);
    }

    /**
     * Nén toàn bộ các clip đã cắt trong thư mục output của bài học thành file ZIP và tải về (GET /api/video/download-zip?lesson=...).
     */
    @GetMapping("/download-zip")
    public ResponseEntity<byte[]> downloadZip(
            @RequestParam("lesson") String lesson,
            @RequestParam(value = "user", required = false) String user,
            @RequestParam(value = "paths", required = false) List<String> paths) {
        if (isInvalidLessonParam(lesson)) {
            log.warn("Chặn nén ZIP: lesson không hợp lệ ('{}'), ip={}",
                    abbreviate(lesson), currentRequestIp());
            return ResponseEntity.badRequest().build();
        }
        try {
            Path root = outputRoot();
            Path scope = root;
            if (user != null && !user.isBlank()) {
                String safeUser = user.replaceAll("[^a-zA-Z0-9_.-]", "_");
                scope = scope.resolve("users").resolve(safeUser);
            }
            Path outputDir = SafePaths.resolveWithin(scope, sanitizeFolderSegment(lesson));

            if (paths != null && !paths.isEmpty()) {
                List<Path> selectedFiles = new ArrayList<>();
                for (String rawPath : paths) {
                    Path resolved = SafePaths.resolveWithin(root, rawPath);
                    if (Files.isRegularFile(resolved) && hasAllowedClipExtension(resolved)) {
                        selectedFiles.add(resolved);
                    }
                }
                if (selectedFiles.isEmpty()) {
                    return ResponseEntity.notFound().build();
                }

                ByteArrayOutputStream baos = new ByteArrayOutputStream();
                Set<String> usedEntries = new HashSet<>();
                try (ZipOutputStream zos = new ZipOutputStream(baos)) {
                    for (Path p : selectedFiles) {
                        String entryName = p.startsWith(outputDir)
                                ? outputDir.relativize(p).toString().replace("\\", "/")
                                : p.getFileName().toString();
                        if (!usedEntries.add(entryName)) {
                            entryName = usedEntries.size() + "_" + entryName;
                            usedEntries.add(entryName);
                        }
                        zos.putNextEntry(new ZipEntry(entryName));
                        Files.copy(p, zos);
                        zos.closeEntry();
                    }
                }
                return buildZipResponse(lesson, baos.toByteArray());
            }

            if (!Files.isDirectory(outputDir)) {
                log.warn("Không tìm thấy thư mục xuất bản để nén ZIP: {}", outputDir.toAbsolutePath());
                return ResponseEntity.notFound().build();
            }

            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            try (ZipOutputStream zos = new ZipOutputStream(baos)) {
                final Path base = outputDir;
                try (var stream = Files.walk(base)) {
                    stream.filter(Files::isRegularFile).forEach(p -> {
                        String entryName = base.relativize(p).toString().replace("\\", "/");
                        try {
                            zos.putNextEntry(new ZipEntry(entryName));
                            Files.copy(p, zos);
                            zos.closeEntry();
                        } catch (IOException ex) {
                            log.warn("Lỗi thêm file vào ZIP: {}", ex.getMessage());
                        }
                    });
                }
            }

            return buildZipResponse(lesson, baos.toByteArray());
        } catch (PathOutsideRootException e) {
            return ResponseEntity.badRequest().build();
        } catch (Exception e) {
            log.error("Lỗi nén ZIP các file clip: {}", e.getMessage(), e);
            return ResponseEntity.internalServerError().build();
        }
    }

    private ResponseEntity<byte[]> buildZipResponse(String lesson, byte[] zipBytes) {
        String zipFileName = lesson.replaceAll("[^a-zA-Z0-9_.-]", "_") + "_exported_clips.zip";
        ContentDisposition contentDisposition = ContentDisposition.attachment()
            .filename(zipFileName, StandardCharsets.UTF_8)
            .build();

        return ResponseEntity.ok()
            .header(HttpHeaders.CONTENT_DISPOSITION, contentDisposition.toString())
            .header(HttpHeaders.CONTENT_TYPE, "application/zip")
            .body(zipBytes);
    }

    /**
     * API Chấm điểm điểm cắt âm học ứng viên (P05 / Thẻ 3.2):
     * Tính toán cut_points.json từ transcript theo khoảng lặng và cụm từ nối.
     */
    @PostMapping("/cut-points")
    public ResponseEntity<?> calculateCutPointsEndpoint(@RequestBody(required = false) Map<String, Object> request) {
        String videoName = request != null ? (String) request.getOrDefault("videoName", "") : "";
        TranscriptDTO transcript = null;

        if (request != null && request.containsKey("transcript")) {
            try {
                transcript = objectMapper.convertValue(request.get("transcript"), TranscriptDTO.class);
            } catch (Exception ignored) {}
        }

        if (transcript == null && !videoName.isBlank()) {
            Path projectRoot = resolveProjectRoot();
            String safeSlug = sanitizeToSafeSlug(videoName);
            Path transP = projectRoot.resolve("transcripts").resolve(safeSlug + "_transcript.json");
            if (Files.exists(transP)) {
                try {
                    transcript = objectMapper.readValue(transP.toFile(), TranscriptDTO.class);
                } catch (Exception ignored) {}
            }
        }

        if (transcript == null) {
            Path rootTrans = resolveProjectRoot().resolve("transcript.json");
            if (Files.exists(rootTrans)) {
                try {
                    transcript = objectMapper.readValue(rootTrans.toFile(), TranscriptDTO.class);
                } catch (Exception ignored) {}
            }
        }

        if (transcript == null) {
            return ResponseEntity.badRequest().body(Map.of("error", "Không tìm thấy transcript để tính cut_points!"));
        }

        CutPointsDTO cutPoints = cutPointService.calculateCutPoints(transcript);
        try {
            Path cutPointsFile = resolveProjectRoot().resolve("cut_points.json");
            cutPointService.exportCutPointsJson(cutPoints, cutPointsFile);
        } catch (Exception ex) {
            log.warn("Lỗi lưu cut_points.json: {}", ex.getMessage());
        }

        return ResponseEntity.ok(cutPoints);
    }

    /**
     * API Đọc file cut_points.json hiện tại (Thẻ 3.2).
     */
    @GetMapping("/cut-points")
    public ResponseEntity<?> getCutPointsEndpoint() {
        Path cutPointsFile = resolveProjectRoot().resolve("cut_points.json");
        if (Files.exists(cutPointsFile)) {
            try {
                CutPointsDTO cutPoints = objectMapper.readValue(cutPointsFile.toFile(), CutPointsDTO.class);
                return ResponseEntity.ok(cutPoints);
            } catch (Exception ex) {
                return ResponseEntity.status(500).body(Map.of("error", "Không thể đọc file cut_points.json: " + ex.getMessage()));
            }
        }
        return ResponseEntity.notFound().build();
    }

    /**
     * API ghép nối các video thành 1 video tổng hợp (Mục 4 SV1).
     * Hỗ trợ tự động fallback sang Concat Filter khi ghép các video khác nguồn/chuẩn thông số.
     */
    @PostMapping("/concat")
    public ResponseEntity<?> concatVideos(@RequestBody Map<String, Object> payload) {
        List<?> rawClips = (List<?>) payload.get("clips");
        if (rawClips == null || rawClips.isEmpty()) {
            return ResponseEntity.badRequest().body(Map.of(
                "status", "ERROR",
                "error", "Danh sách clips không được để trống"
            ));
        }

        String rawOutput = (String) payload.get("output");
        if (rawOutput != null && !rawOutput.isBlank()) {
            // F04: trước đây `output` do client gửi được dùng thẳng làm đích ghi,
            // cho phép ghi đè bất kỳ tệp nào trên máy chủ. Tên tệp giờ do server
            // sinh; giá trị client gửi chỉ được ghi log để không phá client cũ.
            log.info("Bỏ qua 'output' do client gửi khi ghép video: {}", abbreviate(rawOutput));
        }

        boolean forceReencode = Boolean.TRUE.equals(payload.get("forceReencode"));

        Path root = outputRoot();
        Path combinedDir;
        Path outputFile;
        try {
            combinedDir = SafePaths.resolveWithin(root, "combined");
            Files.createDirectories(combinedDir);
            outputFile = SafePaths.resolveWithin(
                    combinedDir, "combined_" + System.currentTimeMillis() + ".mp4");
        } catch (IOException e) {
            log.error("Không tạo được thư mục ghép video: {}", e.getMessage(), e);
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body(Map.of(
                    "status", "ERROR",
                    "error", "Không tạo được thư mục đầu ra"));
        }

        List<File> clipFiles = new ArrayList<>();
        for (Object item : rawClips) {
            String pathStr = String.valueOf(item);
            Path clip;
            try {
                clip = SafePaths.resolveWithin(root, pathStr);
            } catch (PathOutsideRootException e) {
                log.warn("Chặn ghép video: clip nằm ngoài thư mục cho phép ('{}'), ip={}",
                        abbreviate(pathStr), currentRequestIp());
                return ResponseEntity.badRequest().body(Map.of(
                        "status", "ERROR",
                        "error", "Đường dẫn clip không hợp lệ"));
            }
            clipFiles.add(clip.toFile());
        }

        File outFile = outputFile.toFile();
        com.autocut.video.ConcatResult result = videoConcat.concat(clipFiles, outFile, forceReencode);

        if (result.success()) {
            return ResponseEntity.ok(Map.of(
                "status", "SUCCESS",
                "message", "Ghép video thành công!",
                "outputFile", result.outputFile(),
                "outputSizeBytes", result.outputSizeBytes(),
                "executionTimeMs", result.executionTimeMs(),
                "totalClips", clipFiles.size()
            ));
        } else {
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body(Map.of(
                "status", "ERROR",
                "errorCode", result.errorCode() != null ? result.errorCode().name() : "UNKNOWN",
                "error", result.errorMessage() != null ? result.errorMessage() : "Ghép video thất bại"
            ));
        }
    }

    private record MergeSegmentRequest(
            double start,
            double end,
            String videoName,
            String videoHash,
            String videoUrl
    ) {
    }

    /**
     * Cắt và ghép các phân đoạn bất kỳ được người dùng tích chọn trên timeline
     * (liền kề hoặc cách quãng, trên 1 hoặc nhiều video nối tiếp) thành 1 tệp video MP4 duy nhất trong output/combined.
     */
    public ResponseEntity<?> mergeSelectedClips(Map<String, Object> payload) {
        return mergeSelectedClips(payload, false);
    }

    @PostMapping("/merge-clips")
    public ResponseEntity<?> mergeSelectedClips(
            @RequestBody(required = false) Map<String, Object> payload,
            @RequestParam(value = "async", defaultValue = "false") boolean async) {
        if (async || isAsyncPayload(payload)) {
            return submitAsyncExport(() -> executeMergeSelectedClips(payload));
        }
        return executeMergeSelectedClips(payload);
    }

    private static boolean isAsyncPayload(Map<String, Object> payload) {
        return payload != null && Boolean.parseBoolean(String.valueOf(payload.getOrDefault("async", "false")));
    }

    @GetMapping("/export-status/{jobId}")
    public ResponseEntity<?> getExportJobStatus(@PathVariable String jobId) {
        Map<String, Object> job = exportJobs.get(jobId);
        if (job == null) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of(
                    "status", "ERROR",
                    "error", "Không tìm thấy tiến trình export: " + jobId
            ));
        }
        return ResponseEntity.ok(job);
    }

    private ResponseEntity<?> submitAsyncExport(Supplier<ResponseEntity<?>> task) {
        String jobId = UUID.randomUUID().toString();
        Map<String, Object> initial = new LinkedHashMap<>();
        initial.put("jobId", jobId);
        initial.put("status", "PROCESSING");
        exportJobs.put(jobId, initial);

        exportExecutor.submit(() -> {
            try {
                ResponseEntity<?> res = task.get();
                Map<String, Object> done = new LinkedHashMap<>();
                done.put("jobId", jobId);
                Object body = res.getBody();
                if (res.getStatusCode().is2xxSuccessful()) {
                    done.put("status", "COMPLETED");
                    done.put("result", body);
                } else {
                    done.put("status", "ERROR");
                    String err = "Export thất bại (HTTP " + res.getStatusCode().value() + ")";
                    if (body instanceof Map<?, ?> errMap && errMap.get("error") != null) {
                        err = String.valueOf(errMap.get("error"));
                    }
                    done.put("error", err);
                }
                exportJobs.put(jobId, done);
            } catch (Exception e) {
                log.error("Lỗi tiến trình export bất đồng bộ {}: {}", jobId, e.getMessage(), e);
                Map<String, Object> failed = new LinkedHashMap<>();
                failed.put("jobId", jobId);
                failed.put("status", "ERROR");
                failed.put("error", e.getMessage() != null ? e.getMessage() : "Lỗi máy chủ khi export");
                exportJobs.put(jobId, failed);
            }
        });

        return ResponseEntity.status(HttpStatus.ACCEPTED).body(Map.of(
                "status", "PROCESSING",
                "jobId", jobId
        ));
    }

    private ResponseEntity<?> executeMergeSelectedClips(Map<String, Object> payload) {
        if (payload == null) {
            return ResponseEntity.badRequest().body(Map.of(
                "status", "ERROR",
                "error", "Thiếu dữ liệu yêu cầu gộp clip"
            ));
        }

        String defaultVideoName = payload.get("videoName") != null ? String.valueOf(payload.get("videoName")).trim() : "";
        String defaultVideoHash = payload.get("videoHash") != null ? String.valueOf(payload.get("videoHash")).trim() : "";
        String defaultVideoUrl = payload.get("videoUrl") != null ? String.valueOf(payload.get("videoUrl")).trim() : "";
        String rawLesson = payload.get("lesson") != null && !String.valueOf(payload.get("lesson")).isBlank()
                ? String.valueOf(payload.get("lesson")).trim()
                : "clips";
        String rawUser = payload.get("user") != null ? String.valueOf(payload.get("user")).trim() : "admin";

        if (!SafePaths.isSafeSegment(rawLesson) || rawUser.contains("..") || rawUser.contains("/") || rawUser.contains("\\")) {
            return ResponseEntity.badRequest().body(Map.of(
                "status", "ERROR",
                "error", "Tên bài học hoặc người dùng không hợp lệ"
            ));
        }

        Object rawSegmentsObj = payload.get("segments");
        if (!(rawSegmentsObj instanceof List<?> rawSegments) || rawSegments.size() < 2) {
            return ResponseEntity.badRequest().body(Map.of(
                "status", "ERROR",
                "error", "Cần chọn ít nhất 2 phân đoạn để gộp clip"
            ));
        }

        List<MergeSegmentRequest> requests = new ArrayList<>();
        List<String> resolvedSources = new ArrayList<>();
        Set<String> distinctSources = new java.util.LinkedHashSet<>();

        for (Object item : rawSegments) {
            if (!(item instanceof Map<?, ?> segMap)) {
                return ResponseEntity.badRequest().body(Map.of(
                    "status", "ERROR",
                    "error", "Định dạng phân đoạn không hợp lệ"
                ));
            }
            double start = segMap.get("start") instanceof Number n1 ? n1.doubleValue() : -1;
            double end = segMap.get("end") instanceof Number n2 ? n2.doubleValue() : -1;
            if (start < 0 || end <= start) {
                return ResponseEntity.badRequest().body(Map.of(
                    "status", "ERROR",
                    "error", "Khoảng thời gian phân đoạn không hợp lệ"
                ));
            }

            String segVideoName = firstNonBlankString(segMap.get("videoName"), defaultVideoName);
            String segVideoHash = firstNonBlankString(segMap.get("videoHash"), defaultVideoHash);
            String segVideoUrl = firstNonBlankString(segMap.get("videoUrl"), defaultVideoUrl);

            String sourceVideo = resolveMergeVideoSource(segVideoName, segVideoHash, segVideoUrl);
            if (sourceVideo == null || sourceVideo.isBlank()) {
                return ResponseEntity.badRequest().body(Map.of(
                    "status", "ERROR",
                    "error", "Không tìm thấy video nguồn khớp với '" + abbreviate(segVideoName) + "'. Vui lòng kiểm tra hoặc tải video lên trước."
                ));
            }

            double probedDuration = videoCutter.probeDuration(sourceVideo);
            if (probedDuration > 0.0 && start >= probedDuration + 1.0) {
                return ResponseEntity.badRequest().body(Map.of(
                    "status", "ERROR",
                    "error", String.format(Locale.US,
                            "Mốc bắt đầu (%.1fs) vượt quá thời lượng video '%s' (%.1fs).",
                            start, abbreviate(segVideoName), probedDuration)
                ));
            }

            requests.add(new MergeSegmentRequest(start, end, segVideoName, segVideoHash, segVideoUrl));
            resolvedSources.add(sourceVideo);
            distinctSources.add(sourceVideo);
        }

        Path root = outputRoot();
        Path combinedDir;
        Path outputFile;
        String fileName = "merged_" + System.currentTimeMillis() + ".mp4";
        try {
            combinedDir = SafePaths.resolveWithin(root, "combined");
            Files.createDirectories(combinedDir);
            outputFile = SafePaths.resolveWithin(combinedDir, fileName);
        } catch (IOException e) {
            log.error("Không tạo được thư mục gộp clip: {}", e.getMessage(), e);
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body(Map.of(
                "status", "ERROR",
                "error", "Không tạo được thư mục đầu ra"
            ));
        }

        Path tempDir = null;
        List<File> tempClips = new ArrayList<>();
        try {
            tempDir = Files.createTempDirectory("autocut_merge_");
            for (int i = 0; i < requests.size(); i++) {
                MergeSegmentRequest r = requests.get(i);
                String src = resolvedSources.get(i);
                Path tempClipPath = tempDir.resolve("part_" + i + ".mp4");
                // Gộp phân đoạn = cắt chính xác tuyệt đối: không đệm thở, không stream-copy,
                // để file kết quả chứa đúng đoạn người dùng đã chọn (không dài hơn).
                // Video nguồn là URL từ xa thì vẫn dùng đường cắt có hỗ trợ URL.
                boolean remoteSource = src.startsWith("http://") || src.startsWith("https://");
                CutResult cutResult = remoteSource
                    ? videoCutter.cut(src, tempClipPath.toAbsolutePath().toString(), r.start(), r.end())
                    : videoCutter.cutExact(new File(src), tempClipPath.toFile(), r.start(), r.end());
                if (!cutResult.success()) {
                    return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body(Map.of(
                        "status", "ERROR",
                        "error", "Cắt đoạn #" + (i + 1) + " thất bại: " + cutResult.errorMessage()
                    ));
                }
                tempClips.add(tempClipPath.toFile());
            }

            boolean forceReencode = distinctSources.size() > 1;
            com.autocut.video.ConcatResult concatResult = videoConcat.concat(tempClips, outputFile.toFile(), forceReencode);
            if (!concatResult.success()) {
                return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body(Map.of(
                    "status", "ERROR",
                    "error", concatResult.errorMessage() != null ? concatResult.errorMessage() : "Ghép clip thất bại"
                ));
            }

            String relPath = "combined/" + fileName;
            Map<String, Object> responseBody = new HashMap<>();
            responseBody.put("status", "SUCCESS");
            responseBody.put("message", "Đã gộp thành công " + requests.size() + " đoạn thành 1 clip!");
            responseBody.put("file", fileName);
            responseBody.put("outputFile", relPath);
            responseBody.put("downloadUrl", "/api/video/download-clip?path=" + relPath);
            responseBody.put("outputSizeBytes", concatResult.outputSizeBytes());
            responseBody.put("executionTimeMs", concatResult.executionTimeMs());
            responseBody.put("mergedCount", requests.size());
            return ResponseEntity.ok(responseBody);
        } catch (IOException e) {
            log.error("Lỗi I/O khi gộp clip: {}", e.getMessage(), e);
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body(Map.of(
                "status", "ERROR",
                "error", "Lỗi máy chủ khi xử lý gộp clip"
            ));
        } finally {
            if (tempDir != null) {
                for (File f : tempClips) {
                    try {
                        Files.deleteIfExists(f.toPath());
                    } catch (IOException ignored) {
                    }
                }
                try {
                    Files.deleteIfExists(tempDir);
                } catch (IOException ignored) {
                }
            }
        }
    }

    private static String firstNonBlankString(Object preferred, String fallback) {
        if (preferred != null) {
            String s = String.valueOf(preferred).trim();
            if (!s.isBlank()) {
                return s;
            }
        }
        return fallback != null ? fallback : "";
    }

    private String resolveMergeVideoSource(String videoName, String videoHash, String videoUrl) {
        String effectiveName = videoName != null ? videoName.trim() : "";
        String effectiveUrl = videoUrl != null ? videoUrl.trim() : "";
        String urlStreamHash = null;

        // 1. Khớp theo URL cục bộ từ UI (/videos/... hoặc /api/stream?file=... hoặc /api/video/stream/<hash>)
        if (!effectiveUrl.isBlank()) {
            java.util.regex.Matcher streamMatcher = java.util.regex.Pattern
                    .compile("/api/video/stream/([a-fA-F0-9]{64})")
                    .matcher(effectiveUrl);
            if (streamMatcher.find()) {
                urlStreamHash = streamMatcher.group(1);
            }

            int videosIdx = effectiveUrl.indexOf("/videos/");
            if (videosIdx >= 0) {
                String relVideo = effectiveUrl.substring(videosIdx + "/videos/".length());
                int qIdx = relVideo.indexOf('?');
                if (qIdx >= 0) relVideo = relVideo.substring(0, qIdx);
                try {
                    relVideo = java.net.URLDecoder.decode(relVideo, StandardCharsets.UTF_8);
                } catch (Exception ignored) {
                }
                Path foundStatic = findLocalVideoByExactOrStem(relVideo);
                if (foundStatic != null) {
                    return foundStatic.toAbsolutePath().toString();
                }
            }

            if (effectiveUrl.contains("/api/stream") && effectiveUrl.contains("file=")) {
                java.util.regex.Matcher fileMatcher = java.util.regex.Pattern
                        .compile("[?&]file=([^&]+)")
                        .matcher(effectiveUrl);
                if (fileMatcher.find()) {
                    try {
                        String decodedFile = java.net.URLDecoder.decode(fileMatcher.group(1), StandardCharsets.UTF_8);
                        if (!decodedFile.isBlank()) {
                            Path foundParam = findLocalVideoByExactOrStem(decodedFile);
                            if (foundParam != null) {
                                return foundParam.toAbsolutePath().toString();
                            }
                            if (effectiveName.isBlank()) {
                                effectiveName = decodedFile;
                            }
                        }
                    } catch (Exception ignored) {
                    }
                }
            }
        }

        // 2. Ưu tiên khớp videoName trên đĩa (tránh để hash cũ ghi đè video đang mở)
        if (!effectiveName.isBlank()) {
            Path foundByName = findLocalVideoByExactOrStem(effectiveName);
            if (foundByName != null) {
                return foundByName.toAbsolutePath().toString();
            }
        }

        // 3. Nếu videoName hoặc videoUrl là URL HTTP/HTTPS từ xa thật (không phải /api/video/stream/), dùng trực tiếp
        if (effectiveName.startsWith("http://") || effectiveName.startsWith("https://")) {
            return effectiveName;
        }
        if ((effectiveUrl.startsWith("http://") || effectiveUrl.startsWith("https://"))
                && !effectiveUrl.contains("/api/video/stream/")) {
            return effectiveUrl;
        }

        // 4. Tra cứu theo videoRepository khớp chính xác tên hoặc stem chuẩn (KHÔNG fallback bừa về vibe_short.mp4)
        if (!effectiveName.isBlank() && videoRepository != null) {
            String targetStem = sanitizeStem(effectiveName);
            for (VideoEntity v : videoRepository.findAll()) {
                if (v.getFileName() == null || v.getFileName().isBlank()) continue;
                boolean exactName = effectiveName.equalsIgnoreCase(v.getFileName());
                boolean exactStem = !targetStem.isBlank() && targetStem.equals(sanitizeStem(v.getFileName()));
                if (exactName || exactStem) {
                    if (SafePaths.isSha256(v.getSha256Hash())) {
                        Path byDbHash = findUploadFileByHash(v.getSha256Hash());
                        if (byDbHash != null) {
                            return byDbHash.toAbsolutePath().toString();
                        }
                    }
                    if (v.getCloudUrl() != null && !v.getCloudUrl().isBlank() && !v.getCloudUrl().contains("/api/video/stream/")) {
                        return v.getCloudUrl();
                    }
                }
            }
        }

        // 5. Cuối cùng mới dùng hash từ URL stream hoặc hash truyền lên (khi không tìm được theo tên)
        String fallbackHash = SafePaths.isSha256(urlStreamHash) ? urlStreamHash : videoHash;
        if (SafePaths.isSha256(fallbackHash)) {
            Path foundByHash = findUploadFileByHash(fallbackHash);
            if (foundByHash != null) {
                return foundByHash.toAbsolutePath().toString();
            }
            Optional<VideoEntity> byHash = videoRepository != null
                    ? videoRepository.findBySha256Hash(fallbackHash.toLowerCase(Locale.ROOT))
                    : Optional.empty();
            if (byHash.isPresent() && byHash.get().getCloudUrl() != null && !byHash.get().getCloudUrl().isBlank()) {
                String cUrl = byHash.get().getCloudUrl();
                if (!cUrl.contains("/api/video/stream/")) {
                    return cUrl;
                }
            }
        }

        return null;
    }

    private Path findUploadFileByHash(String sha256) {
        if (!SafePaths.isSha256(sha256)) {
            return null;
        }
        String lowerHash = sha256.toLowerCase(Locale.ROOT);
        for (Path uploadDir : List.of(rootFor("uploads"), Paths.get("uploads"), resolveProjectRoot().resolve("uploads"))) {
            if (Files.exists(uploadDir)) {
                try (var stream = Files.list(uploadDir)) {
                    Optional<Path> found = stream
                            .filter(Files::isRegularFile)
                            .filter(p -> {
                                String name = p.getFileName().toString().toLowerCase(Locale.ROOT);
                                return name.equals(lowerHash)
                                        || name.equals(lowerHash + ".mp4")
                                        || name.startsWith(lowerHash + "_");
                            })
                            .findFirst();
                    if (found.isPresent()) {
                        return found.get();
                    }
                } catch (IOException ignored) {
                }
            }
        }
        return null;
    }

    private Path findLocalVideoByExactOrStem(String videoName) {
        if (videoName == null || videoName.isBlank() || !SafePaths.isSafeSegment(videoName)) {
            return null;
        }
        Path projectRoot = resolveProjectRoot();
        List<Path> candidateDirs = List.of(
                rootFor("input"),
                rootFor("uploads"),
                outputRoot(),
                projectRoot.resolve("frontend").resolve("public").resolve("videos"),
                Paths.get("frontend", "public", "videos"),
                Paths.get("..", "frontend", "public", "videos")
        );

        for (Path base : candidateDirs) {
            try {
                Path exact = SafePaths.resolveWithin(base, videoName);
                if (Files.isRegularFile(exact)) {
                    return exact;
                }
            } catch (PathOutsideRootException ignored) {
            }
        }

        String lowerName = videoName.toLowerCase(Locale.ROOT);
        String targetStem = sanitizeStem(videoName);

        for (Path dir : List.of(
                rootFor("uploads"),
                Paths.get("uploads"),
                projectRoot.resolve("uploads"),
                projectRoot.resolve("frontend").resolve("public").resolve("videos"),
                Paths.get("frontend", "public", "videos"),
                Paths.get("..", "frontend", "public", "videos"))) {
            if (!Files.exists(dir)) continue;
            try (var stream = Files.list(dir)) {
                Optional<Path> matched = stream
                        .filter(Files::isRegularFile)
                        .filter(p -> {
                            String fname = p.getFileName().toString();
                            String stripped = fname.replaceFirst("^[0-9a-fA-F]{64}_", "");
                            if (stripped.equalsIgnoreCase(lowerName)) {
                                return true;
                            }
                            return !targetStem.isBlank() && targetStem.equals(sanitizeStem(stripped));
                        })
                        .findFirst();
                if (matched.isPresent()) {
                    return matched.get();
                }
            } catch (IOException ignored) {
            }
        }
        return null;
    }

    private String resolveVideoSource(String videoName) {
        if (videoName != null && (videoName.startsWith("http://") || videoName.startsWith("https://"))) {
            return videoName;
        }

        // 1. Ưu tiên tệp video cục bộ trên đĩa (input/, uploads/) trước để đọc siêu tốc từ SSD
        if (videoName != null && !videoName.isBlank()) {
            // F04: danh sách cũ có Paths.get(videoName) nên client gửi đường dẫn
            // tuyệt đối bất kỳ là ffmpeg đọc được tệp đó.
            for (Path base : List.of(rootFor("input"), rootFor("uploads"), outputRoot())) {
                try {
                    Path p = SafePaths.resolveWithin(base, videoName);
                    if (Files.isRegularFile(p)) {
                        return p.toString();
                    }
                } catch (PathOutsideRootException ignored) {
                    // Không nằm trong thư mục này thì thử thư mục kế tiếp.
                }
            }
        }

        // 2. Tra cứu URL đám mây Cloudflare R2 từ cơ sở dữ liệu VideoRepository
        if (videoName != null && !videoName.isBlank()) {
            String lower = videoName.toLowerCase();
            List<VideoEntity> all = videoRepository.findAll();
            for (VideoEntity v : all) {
                if (v.getCloudUrl() != null && !v.getCloudUrl().isBlank()) {
                    if (videoName.equalsIgnoreCase(v.getFileName())
                            || (v.getFileName() != null && lower.contains(v.getFileName().toLowerCase()))) {
                        return v.getCloudUrl();
                    }
                }
            }

            if (lower.contains("vibe-coding-4") || lower.contains("vibe_coding_4") || lower.contains("2-gio") || lower.contains("2 gio")) {
                return "https://pub-603b1f9629e046de80cf86f3f046ca84.r2.dev/autocut/sample_videos/Vibe-Coding-4.mp4";
            }
        }

        return "https://pub-603b1f9629e046de80cf86f3f046ca84.r2.dev/autocut/sample_videos/vibe_short.mp4";
    }



    private String resolvePythonExecutable() {
        // F14 FR-4: uỷ quyền cho PythonRuntime — không còn đường dẫn tuyệt đối
        // gắn với thư mục người dùng, không còn khái niệm "máy của tác giả".
        return PythonRuntime.resolvePythonExecutable();
    }

    private Path resolveProjectRoot() {
        // F14 FR-5: AUTOCUT_HOME được ưu tiên (container), sau đó dò ngược.
        return PythonRuntime.resolveProjectRoot();
    }



    private Path findFilePath(String relativePath) {

        Path p = Paths.get(relativePath);

        if (Files.exists(p)) return p;

        p = Paths.get("..", relativePath);

        if (Files.exists(p)) return p;

        return Paths.get(relativePath);

    }

    /** F04 — chỉ cho tải về các đuôi tệp mà Studio sinh ra. */
    private static final Set<String> ALLOWED_CLIP_EXTENSIONS =
            Set.of(".mp4", ".txt", ".vtt", ".srt", ".json");

    /**
     * Thư mục gốc chứa kết quả cắt. Đọc từ {@code STORAGE_OUTPUT_DIR};
     * nếu là đường dẫn tương đối thì ưu tiên thư mục tồn tại thật.
     */
    private Path outputRoot() {
        return rootFor("output");
    }

    private Path rootFor(String defaultName) {
        String envKey = "STORAGE_" + defaultName.toUpperCase(Locale.ROOT) + "_DIR";
        String configured = configService.getEnv(envKey, defaultName);
        if (configured == null || configured.isBlank()) {
            configured = defaultName;
        }
        Path candidate = Paths.get(configured);
        if (candidate.isAbsolute()) {
            return candidate.normalize();
        }

        // F04: ưu tiên thư mục gốc dự án. Trước đây endpoint dò "output" theo thư
        // mục làm việc trước, nên khi chạy từ backend/ thì đọc nhầm
        // backend/output (rỗng) thay vì output thật ở gốc repo.
        Path fromProjectRoot = resolveProjectRoot().resolve(configured).toAbsolutePath().normalize();
        if (Files.isDirectory(fromProjectRoot)) {
            return fromProjectRoot;
        }

        Path fromCwd = candidate.toAbsolutePath().normalize();
        if (Files.isDirectory(fromCwd)) {
            return fromCwd;
        }
        return fromProjectRoot;
    }

    private static boolean hasAllowedClipExtension(Path path) {
        String name = path.getFileName().toString().toLowerCase(Locale.ROOT);
        return ALLOWED_CLIP_EXTENSIONS.stream().anyMatch(name::endsWith);
    }

    /** Cắt ngắn giá trị client gửi trước khi ghi log để không phình log. */
    private static String abbreviate(String value) {
        if (value == null) {
            return "null";
        }
        String oneLine = value.replace('\n', ' ').replace('\r', ' ');
        return oneLine.length() <= 200 ? oneLine : oneLine.substring(0, 200) + "...";
    }

    /** IP người gọi, dùng cho log khi chặn đường dẫn. */
    private static String currentRequestIp() {
        try {
            var attributes = (ServletRequestAttributes) RequestContextHolder.getRequestAttributes();
            return attributes == null ? "unknown" : attributes.getRequest().getRemoteAddr();
        } catch (RuntimeException e) {
            return "unknown";
        }
    }

    static List<Sentence> normalizeFallbackSentences(List<Sentence> rawSents) {
        if (rawSents == null || rawSents.isEmpty()) {
            return List.of();
        }
        List<Sentence> sents = new ArrayList<>(rawSents.size());
        for (int i = 0; i < rawSents.size(); i++) {
            Sentence item = rawSents.get(i);
            sents.add(new Sentence(
                    String.format("S%04d", i + 1),
                    item.start(),
                    item.end(),
                    item.text(),
                    item.words()
            ));
        }
        return sents;
    }

    public static String sanitizeToSafeSlug(String raw) {
        if (raw == null || raw.isBlank()) return "video";
        String name = raw;
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("\\(([^)]+)\\)").matcher(raw);
        if (m.find()) {
            String inner = m.group(1).trim();
            if (inner.contains(".")) {
                name = inner;
            }
        }
        name = stripExtension(name);
        String nfd = java.text.Normalizer.normalize(name, java.text.Normalizer.Form.NFD);
        String ascii = nfd.replaceAll("\\p{InCombiningDiacriticalMarks}+", "")
                          .replace('đ', 'd').replace('Đ', 'D');
        String slug = ascii.replaceAll("[^a-zA-Z0-9]+", "_")
                           .replaceAll("^_+|_+$", "")
                           .toLowerCase(Locale.ROOT);
        return slug.isBlank() ? "video" : slug;
    }

    private String normalizeSearchKey(String str) {
        if (str == null) return "";
        String nfd = java.text.Normalizer.normalize(str, java.text.Normalizer.Form.NFD);
        return nfd.replaceAll("\\p{InCombiningDiacriticalMarks}+", "")
                .replace('đ', 'd').replace('Đ', 'D')
                .replaceAll("[^a-zA-Z0-9]", "")
                .toLowerCase();
    }
}


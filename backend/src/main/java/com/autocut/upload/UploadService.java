package com.autocut.upload;

import com.autocut.entity.VideoEntity;
import com.autocut.job.JobEntity;
import com.autocut.job.JobService;
import com.autocut.job.JobType;
import com.autocut.repository.VideoRepository;
import com.autocut.service.CloudflareR2Service;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import software.amazon.awssdk.services.s3.model.CompletedPart;

import java.time.Duration;
import java.time.Instant;
import java.util.*;

/**
 * Service điều phối upload chia khúc, tiếp tục (resume) và hoàn tất trực tiếp lên R2 (F11).
 */
@Service
public class UploadService {

    public static final int DEFAULT_PART_SIZE = 16 * 1024 * 1024; // 16 MB
    public static final long DEFAULT_MAX_BYTES = 10L * 1024 * 1024 * 1024; // 10 GB
    private static final Set<String> ALLOWED_EXTENSIONS = Set.of(".mp4", ".mov", ".mkv", ".webm", ".m4v");
    private static final int MAX_PARTS_PER_PRESIGN = 20;

    private final UploadRepository uploadRepository;
    private final VideoRepository videoRepository;
    private final CloudflareR2Service r2Service;
    private final JobService jobService;
    private final long maxBytes;

    @Autowired
    public UploadService(UploadRepository uploadRepository,
                         VideoRepository videoRepository,
                         CloudflareR2Service r2Service,
                         JobService jobService,
                         @Value("${autocut.upload.max-bytes:" + DEFAULT_MAX_BYTES + "}") long maxBytes) {
        this.uploadRepository = uploadRepository;
        this.videoRepository = videoRepository;
        this.r2Service = r2Service;
        this.jobService = jobService;
        this.maxBytes = maxBytes > 0 ? maxBytes : DEFAULT_MAX_BYTES;
    }

    public UploadService(UploadRepository uploadRepository,
                         VideoRepository videoRepository,
                         CloudflareR2Service r2Service,
                         JobService jobService) {
        this(uploadRepository, videoRepository, r2Service, jobService, DEFAULT_MAX_BYTES);
    }

    public Map<String, Object> initUpload(Long ownerId,
                                          String fileName,
                                          long fileSize,
                                          String contentType,
                                          String fingerprint) {
        // F02/AD-5: mọi phiên upload phải thuộc một người dùng thật. Cho phép
        // ownerId null thì mọi khách ẩn danh dùng chung thư mục 'guest' và đọc
        // được phiên của nhau.
        if (ownerId == null) {
            throw new UploadException(HttpStatus.UNAUTHORIZED,
                    "AUTH_REQUIRED", "Cần đăng nhập để tải video lên");
        }
        String ext = extractAllowedExtension(fileName);
        if (ext == null || contentType == null || !contentType.toLowerCase(Locale.ROOT).startsWith("video/")) {
            throw new UploadException(HttpStatus.UNSUPPORTED_MEDIA_TYPE,
                    "FILE_TYPE_NOT_ALLOWED", "Định dạng tệp không phải video được hỗ trợ (.mp4, .mov, .mkv, .webm, .m4v)");
        }
        if (fileSize <= 0 || fileSize > maxBytes) {
            throw new UploadException(HttpStatus.PAYLOAD_TOO_LARGE,
                    "FILE_TOO_LARGE", "Kích thước tệp vượt quá giới hạn cho phép");
        }
        if (!r2Service.isConfigured()) {
            throw new UploadException(HttpStatus.SERVICE_UNAVAILABLE,
                    "STORAGE_NOT_CONFIGURED", "Cloudflare R2 chưa được cấu hình");
        }
        if (fingerprint == null || fingerprint.isBlank()) {
            throw new UploadException(HttpStatus.BAD_REQUEST,
                    "INVALID_FINGERPRINT", "Thiếu fingerprint tệp video");
        }

        List<UploadStatus> activeStatuses = List.of(UploadStatus.IN_PROGRESS, UploadStatus.COMPLETING);
        Optional<UploadEntity> existingOpt = uploadRepository
                .findFirstByOwnerIdAndFingerprintAndStatusIn(ownerId, fingerprint, activeStatuses);

        if (existingOpt.isPresent()) {
            UploadEntity existing = existingOpt.get();
            List<Integer> completed = r2Service.listParts(existing.getR2Key(), existing.getR2UploadId())
                    .stream()
                    .map(CompletedPart::partNumber)
                    .sorted()
                    .toList();
            return buildInitResponse(existing, completed, true);
        }

        int totalParts = Math.max(1, (int) Math.ceil((double) fileSize / DEFAULT_PART_SIZE));
        String r2Key = "autocut/users/" + ownerId + "/originals/" + UUID.randomUUID() + ext;
        String r2UploadId = r2Service.createMultipartUpload(r2Key, contentType);

        UploadEntity entity = new UploadEntity();
        entity.setOwnerId(ownerId);
        entity.setFileName(fileName);
        entity.setFileSize(fileSize);
        entity.setContentType(contentType);
        entity.setFingerprint(fingerprint);
        entity.setR2Key(r2Key);
        entity.setR2UploadId(r2UploadId);
        entity.setPartSize(DEFAULT_PART_SIZE);
        entity.setTotalParts(totalParts);
        entity.setStatus(UploadStatus.IN_PROGRESS);
        Instant now = Instant.now();
        entity.setCreatedAt(now);
        entity.setUpdatedAt(now);

        UploadEntity saved = uploadRepository.save(entity);
        return buildInitResponse(saved, List.of(), false);
    }

    public Map<String, Object> getUploadStatus(UUID id, Long requesterId, boolean isAdmin) {
        UploadEntity upload = loadAuthorizedUpload(id, requesterId, isAdmin);
        List<Integer> completed = upload.getStatus() == UploadStatus.COMPLETED
                ? List.of()
                : r2Service.listParts(upload.getR2Key(), upload.getR2UploadId())
                        .stream()
                        .map(CompletedPart::partNumber)
                        .sorted()
                        .toList();

        Map<String, Object> res = new LinkedHashMap<>();
        res.put("uploadId", upload.getId().toString());
        res.put("status", upload.getStatus().name());
        res.put("partSize", upload.getPartSize());
        res.put("totalParts", upload.getTotalParts());
        res.put("completedParts", completed);
        res.put("videoId", upload.getVideoId());
        res.put("jobId", upload.getJobId() != null ? upload.getJobId().toString() : null);
        return res;
    }

    public Map<String, Object> presignParts(UUID id, Long requesterId, boolean isAdmin, List<Integer> partNumbers) {
        UploadEntity upload = loadAuthorizedUpload(id, requesterId, isAdmin);
        if (upload.getStatus() != UploadStatus.IN_PROGRESS) {
            throw new UploadException(HttpStatus.CONFLICT,
                    "UPLOAD_NOT_IN_PROGRESS", "Phiên upload không ở trạng thái đang tải");
        }
        if (partNumbers == null || partNumbers.isEmpty() || partNumbers.size() > MAX_PARTS_PER_PRESIGN) {
            throw new UploadException(HttpStatus.BAD_REQUEST,
                    "INVALID_PART_NUMBERS", "Danh sách partNumbers phải từ 1 đến " + MAX_PARTS_PER_PRESIGN + " khúc");
        }

        Duration expiry = Duration.ofHours(1);
        Instant expiresAt = Instant.now().plus(expiry);
        List<Map<String, Object>> urls = new ArrayList<>();
        for (Integer partNo : partNumbers) {
            if (partNo == null || partNo < 1 || partNo > upload.getTotalParts()) {
                throw new UploadException(HttpStatus.BAD_REQUEST,
                        "INVALID_PART_NUMBER", "Số thứ tự khúc không hợp lệ: " + partNo);
            }
            String signedUrl = r2Service.presignUploadPart(upload.getR2Key(), upload.getR2UploadId(), partNo, expiry);
            urls.add(Map.of(
                    "partNumber", partNo,
                    "url", signedUrl,
                    "expiresAt", expiresAt.toString()
            ));
        }

        return Map.of("urls", urls);
    }

    @Transactional
    public Map<String, Object> completeUpload(UUID id, Long requesterId, boolean isAdmin) {
        UploadEntity upload = loadAuthorizedUpload(id, requesterId, isAdmin);
        Instant now = Instant.now();

        int marked = uploadRepository.markCompleting(id, now);
        if (marked == 0) {
            if (upload.getStatus() == UploadStatus.COMPLETED) {
                return buildCompleteResponse(upload.getVideoId(), upload.getJobId());
            }
            if (upload.getStatus() == UploadStatus.COMPLETING) {
                throw new UploadException(HttpStatus.CONFLICT,
                        "UPLOAD_COMPLETING", "Phiên upload đang được hoàn tất bởi một yêu cầu khác");
            }
            throw new UploadException(HttpStatus.CONFLICT,
                    "UPLOAD_INVALID_STATUS", "Không thể hoàn tất upload ở trạng thái: " + upload.getStatus());
        }

        try {
            List<CompletedPart> parts = r2Service.listParts(upload.getR2Key(), upload.getR2UploadId());
            Set<Integer> present = new HashSet<>();
            for (CompletedPart p : parts) {
                present.add(p.partNumber());
            }

            List<Integer> missing = new ArrayList<>();
            for (int p = 1; p <= upload.getTotalParts(); p++) {
                if (!present.contains(p)) {
                    missing.add(p);
                }
            }
            if (!missing.isEmpty()) {
                uploadRepository.revertToInProgress(id, Instant.now());
                throw new UploadException(HttpStatus.CONFLICT,
                        "UPLOAD_PARTS_MISSING", "Còn thiếu " + missing.size() + " khúc chưa tải lên R2",
                        Map.of("missing", missing));
            }

            List<CompletedPart> sortedParts = parts.stream()
                    .sorted(Comparator.comparingInt(CompletedPart::partNumber))
                    .toList();
            r2Service.completeMultipartUpload(upload.getR2Key(), upload.getR2UploadId(), sortedParts);
            long realSize = r2Service.headObjectSize(upload.getR2Key());

            VideoEntity video = new VideoEntity(
                    upload.getFileName(),
                    upload.getFingerprint(),
                    "UPLOADED",
                    realSize > 0 ? realSize : upload.getFileSize()
            );
            video.setOwnerId(upload.getOwnerId());
            video.setR2Key(upload.getR2Key());
            VideoEntity savedVideo = videoRepository.save(video);

            String payload = "{\"videoId\":" + savedVideo.getId() + ",\"r2Key\":\"" + upload.getR2Key() + "\"}";
            JobEntity job = jobService.enqueue(JobType.TRANSCRIBE, upload.getOwnerId(), savedVideo.getId(), payload, 0);

            upload.setStatus(UploadStatus.COMPLETED);
            upload.setVideoId(savedVideo.getId());
            upload.setJobId(job.getId());
            upload.setUpdatedAt(Instant.now());
            uploadRepository.save(upload);

            return buildCompleteResponse(savedVideo.getId(), job.getId());
        } catch (UploadException ue) {
            throw ue;
        } catch (Exception e) {
            uploadRepository.revertToInProgress(id, Instant.now());
            throw new UploadException(HttpStatus.INTERNAL_SERVER_ERROR,
                    "UPLOAD_COMPLETE_FAILED", "Không thể hoàn tất upload trên R2: " + e.getMessage());
        }
    }

    @Transactional
    public void abortUpload(UUID id, Long requesterId, boolean isAdmin) {
        UploadEntity upload = loadAuthorizedUpload(id, requesterId, isAdmin);
        if (upload.getStatus() == UploadStatus.COMPLETED) {
            throw new UploadException(HttpStatus.CONFLICT,
                    "UPLOAD_ALREADY_COMPLETED", "Không thể huỷ upload đã hoàn tất");
        }
        if (upload.getStatus() != UploadStatus.ABORTED) {
            if (r2Service.isConfigured()) {
                r2Service.abortMultipartUpload(upload.getR2Key(), upload.getR2UploadId());
            }
            upload.setStatus(UploadStatus.ABORTED);
            upload.setUpdatedAt(Instant.now());
            uploadRepository.save(upload);
        }
    }

    private UploadEntity loadAuthorizedUpload(UUID id, Long requesterId, boolean isAdmin) {
        UploadEntity upload = uploadRepository.findById(id)
                .orElseThrow(() -> new UploadException(HttpStatus.NOT_FOUND,
                        "UPLOAD_NOT_FOUND", "Không tìm thấy phiên upload: " + id));
        // F02/AD-2: không có quyền thì trả 404 để không lộ phiên có thật.
        // Trước đây còn điều kiện `getOwnerId() != null` nên mọi phiên ownerId null
        // (toàn bộ phiên guest) bỏ qua kiểm quyền: biết uploadId là xem và ghi tiếp được.
        if (!isAdmin && !java.util.Objects.equals(upload.getOwnerId(), requesterId)) {
            throw new UploadException(HttpStatus.NOT_FOUND,
                    "UPLOAD_NOT_FOUND", "Không tìm thấy phiên upload: " + id);
        }
        return upload;
    }

    private static String extractAllowedExtension(String fileName) {
        if (fileName == null || fileName.isBlank()) return null;
        String lower = fileName.trim().toLowerCase(Locale.ROOT);
        for (String ext : ALLOWED_EXTENSIONS) {
            if (lower.endsWith(ext)) return ext;
        }
        return null;
    }

    private static Map<String, Object> buildInitResponse(UploadEntity upload, List<Integer> completedParts, boolean resumed) {
        Map<String, Object> res = new LinkedHashMap<>();
        res.put("uploadId", upload.getId().toString());
        res.put("partSize", upload.getPartSize());
        res.put("totalParts", upload.getTotalParts());
        res.put("completedParts", completedParts);
        res.put("resumed", resumed);
        return res;
    }

    private static Map<String, Object> buildCompleteResponse(Long videoId, UUID jobId) {
        Map<String, Object> res = new LinkedHashMap<>();
        res.put("videoId", videoId);
        res.put("jobId", jobId != null ? jobId.toString() : null);
        res.put("status", "UPLOADED");
        res.put("eventsUrl", "/api/v1/videos/" + videoId + "/events");
        return res;
    }
}

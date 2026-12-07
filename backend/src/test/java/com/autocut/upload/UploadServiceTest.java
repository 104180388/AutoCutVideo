package com.autocut.upload;

import com.autocut.entity.VideoEntity;
import com.autocut.job.JobEntity;
import com.autocut.job.JobService;
import com.autocut.job.JobType;
import com.autocut.repository.VideoRepository;
import com.autocut.service.CloudflareR2Service;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.http.HttpStatus;
import software.amazon.awssdk.services.s3.model.CompletedPart;

import java.time.Duration;
import java.time.Instant;
import java.util.*;

class UploadServiceTest {

    private UploadRepository uploadRepository;
    private VideoRepository videoRepository;
    private CloudflareR2Service r2Service;
    private JobService jobService;
    private UploadService uploadService;

    @BeforeEach
    void setUp() {
        uploadRepository = Mockito.mock(UploadRepository.class);
        videoRepository = Mockito.mock(VideoRepository.class);
        r2Service = Mockito.mock(CloudflareR2Service.class);
        jobService = Mockito.mock(JobService.class);
        Mockito.when(r2Service.isConfigured()).thenReturn(true);

        uploadService = new UploadService(uploadRepository, videoRepository, r2Service, jobService);
    }

    @Test
    @DisplayName("init tạo multipart upload và tính đúng totalParts (16MB/part)")
    void init_createsMultipart_andComputesTotalParts() {
        long fileSize = 160L * 1024 * 1024; // 160 MB -> 10 parts
        Mockito.when(uploadRepository.findFirstByOwnerIdAndFingerprintAndStatusIn(
                Mockito.eq(1L), Mockito.eq("fp123"), Mockito.anyCollection()
        )).thenReturn(Optional.empty());
        Mockito.when(r2Service.createMultipartUpload(Mockito.anyString(), Mockito.eq("video/mp4")))
                .thenReturn("r2-up-1");
        Mockito.when(uploadRepository.save(Mockito.any(UploadEntity.class)))
                .thenAnswer(inv -> {
                    UploadEntity e = inv.getArgument(0);
                    e.setId(UUID.randomUUID());
                    return e;
                });

        Map<String, Object> res = uploadService.initUpload(1L, "BaiGiang.mp4", fileSize, "video/mp4", "fp123");

        Assertions.assertEquals(false, res.get("resumed"));
        Assertions.assertEquals(10, res.get("totalParts"));
        Assertions.assertEquals(UploadService.DEFAULT_PART_SIZE, res.get("partSize"));
        Assertions.assertEquals(List.of(), res.get("completedParts"));
    }

    @Test
    @DisplayName("Ngắt mạng ở 60% (6/10 parts): init lại hoặc kiểm tra trạng thái phải resume từ part 7")
    void init_disconnectAt60Percent_resumesExistingParts() {
        UUID existingId = UUID.randomUUID();
        UploadEntity existing = new UploadEntity();
        existing.setId(existingId);
        existing.setOwnerId(1L);
        existing.setFileName("BaiGiang.mp4");
        existing.setFileSize(160L * 1024 * 1024);
        existing.setPartSize(UploadService.DEFAULT_PART_SIZE);
        existing.setTotalParts(10);
        existing.setR2Key("autocut/users/1/originals/abc.mp4");
        existing.setR2UploadId("r2-up-60");
        existing.setStatus(UploadStatus.IN_PROGRESS);

        Mockito.when(uploadRepository.findFirstByOwnerIdAndFingerprintAndStatusIn(
                Mockito.eq(1L), Mockito.eq("fp-60"), Mockito.anyCollection()
        )).thenReturn(Optional.of(existing));

        List<CompletedPart> uploaded60Percent = List.of(
                CompletedPart.builder().partNumber(1).eTag("e1").build(),
                CompletedPart.builder().partNumber(2).eTag("e2").build(),
                CompletedPart.builder().partNumber(3).eTag("e3").build(),
                CompletedPart.builder().partNumber(4).eTag("e4").build(),
                CompletedPart.builder().partNumber(5).eTag("e5").build(),
                CompletedPart.builder().partNumber(6).eTag("e6").build()
        );
        Mockito.when(r2Service.listParts("autocut/users/1/originals/abc.mp4", "r2-up-60"))
                .thenReturn(uploaded60Percent);

        Map<String, Object> res = uploadService.initUpload(1L, "BaiGiang.mp4", 160L * 1024 * 1024, "video/mp4", "fp-60");

        Assertions.assertEquals(true, res.get("resumed"));
        Assertions.assertEquals(existingId.toString(), res.get("uploadId"));
        Assertions.assertEquals(List.of(1, 2, 3, 4, 5, 6), res.get("completedParts"));
        Mockito.verify(r2Service, Mockito.never()).createMultipartUpload(Mockito.anyString(), Mockito.anyString());
    }

    @Test
    @DisplayName("complete khi thiếu part (chỉ mới 60%) trả 409 UPLOAD_PARTS_MISSING và đưa về IN_PROGRESS")
    void complete_missingParts_throws409WithMissingList() {
        UUID id = UUID.randomUUID();
        UploadEntity upload = new UploadEntity();
        upload.setId(id);
        upload.setOwnerId(1L);
        upload.setTotalParts(10);
        upload.setR2Key("autocut/k.mp4");
        upload.setR2UploadId("up-1");
        upload.setStatus(UploadStatus.IN_PROGRESS);

        Mockito.when(uploadRepository.findById(id)).thenReturn(Optional.of(upload));
        Mockito.when(uploadRepository.markCompleting(Mockito.eq(id), Mockito.any(Instant.class))).thenReturn(1);
        Mockito.when(r2Service.listParts("autocut/k.mp4", "up-1")).thenReturn(List.of(
                CompletedPart.builder().partNumber(1).eTag("e1").build(),
                CompletedPart.builder().partNumber(2).eTag("e2").build(),
                CompletedPart.builder().partNumber(3).eTag("e3").build(),
                CompletedPart.builder().partNumber(4).eTag("e4").build(),
                CompletedPart.builder().partNumber(5).eTag("e5").build(),
                CompletedPart.builder().partNumber(6).eTag("e6").build()
        ));

        UploadException ex = Assertions.assertThrows(UploadException.class,
                () -> uploadService.completeUpload(id, 1L, false));

        Assertions.assertEquals(HttpStatus.CONFLICT, ex.getHttpStatus());
        Assertions.assertEquals("UPLOAD_PARTS_MISSING", ex.getErrorCode());
        Assertions.assertEquals(List.of(7, 8, 9, 10), ex.getDetails().get("missing"));
        Mockito.verify(uploadRepository).revertToInProgress(Mockito.eq(id), Mockito.any(Instant.class));
    }

    @Test
    @DisplayName("complete thành công tạo VideoEntity, Job TRANSCRIBE và hỗ trợ gọi lại idempotent")
    void complete_success_andIdempotentSecondCall() {
        UUID id = UUID.randomUUID();
        UploadEntity upload = new UploadEntity();
        upload.setId(id);
        upload.setOwnerId(1L);
        upload.setFileName("demo.mp4");
        upload.setFileSize(1000L);
        upload.setFingerprint("a".repeat(64));
        upload.setTotalParts(2);
        upload.setR2Key("autocut/demo.mp4");
        upload.setR2UploadId("up-2");
        upload.setStatus(UploadStatus.IN_PROGRESS);

        Mockito.when(uploadRepository.findById(id)).thenReturn(Optional.of(upload));
        Mockito.when(uploadRepository.markCompleting(Mockito.eq(id), Mockito.any(Instant.class))).thenReturn(1);
        Mockito.when(r2Service.listParts("autocut/demo.mp4", "up-2")).thenReturn(List.of(
                CompletedPart.builder().partNumber(1).eTag("e1").build(),
                CompletedPart.builder().partNumber(2).eTag("e2").build()
        ));
        Mockito.when(r2Service.headObjectSize("autocut/demo.mp4")).thenReturn(1000L);
        Mockito.when(videoRepository.save(Mockito.any(VideoEntity.class))).thenAnswer(inv -> {
            VideoEntity v = inv.getArgument(0);
            v.setId(42L);
            return v;
        });
        UUID jobId = UUID.randomUUID();
        JobEntity job = new JobEntity();
        job.setId(jobId);
        job.setType(JobType.TRANSCRIBE);
        Mockito.when(jobService.enqueue(Mockito.eq(JobType.TRANSCRIBE), Mockito.eq(1L), Mockito.eq(42L), Mockito.anyString(), Mockito.anyInt()))
                .thenReturn(job);

        Map<String, Object> first = uploadService.completeUpload(id, 1L, false);
        Assertions.assertEquals(42L, first.get("videoId"));
        Assertions.assertEquals(jobId.toString(), first.get("jobId"));
        Assertions.assertEquals("UPLOADED", first.get("status"));

        // Gọi lại lần 2 khi status đã COMPLETED -> trả đúng response cũ (idempotent)
        upload.setStatus(UploadStatus.COMPLETED);
        upload.setVideoId(42L);
        upload.setJobId(jobId);
        Mockito.when(uploadRepository.markCompleting(Mockito.eq(id), Mockito.any(Instant.class))).thenReturn(0);

        Map<String, Object> second = uploadService.completeUpload(id, 1L, false);
        Assertions.assertEquals(42L, second.get("videoId"));
        Assertions.assertEquals(jobId.toString(), second.get("jobId"));
    }

    @Test
    @DisplayName("Định dạng không hợp lệ bị từ chối 415 FILE_TYPE_NOT_ALLOWED; R2 chưa cấu hình trả 503")
    void validationErrors_415And503() {
        UploadException ex415 = Assertions.assertThrows(UploadException.class,
                () -> uploadService.initUpload(1L, "baigiang.pdf", 1024L, "application/pdf", "fp"));
        Assertions.assertEquals(HttpStatus.UNSUPPORTED_MEDIA_TYPE, ex415.getHttpStatus());
        Assertions.assertEquals("FILE_TYPE_NOT_ALLOWED", ex415.getErrorCode());

        Mockito.when(r2Service.isConfigured()).thenReturn(false);
        UploadException ex503 = Assertions.assertThrows(UploadException.class,
                () -> uploadService.initUpload(1L, "video.mp4", 1024L, "video/mp4", "fp"));
        Assertions.assertEquals(HttpStatus.SERVICE_UNAVAILABLE, ex503.getHttpStatus());
        Assertions.assertEquals("STORAGE_NOT_CONFIGURED", ex503.getErrorCode());
    }

    @Test
    @DisplayName("Người khác gọi presignParts nhận 404 UPLOAD_NOT_FOUND")
    void otherUser_gets404() {
        UUID id = UUID.randomUUID();
        UploadEntity upload = new UploadEntity();
        upload.setId(id);
        upload.setOwnerId(1L);
        upload.setStatus(UploadStatus.IN_PROGRESS);
        Mockito.when(uploadRepository.findById(id)).thenReturn(Optional.of(upload));

        UploadException ex = Assertions.assertThrows(UploadException.class,
                () -> uploadService.presignParts(id, 2L, false, List.of(1)));
        Assertions.assertEquals(HttpStatus.NOT_FOUND, ex.getHttpStatus());
        Assertions.assertEquals("UPLOAD_NOT_FOUND", ex.getErrorCode());
    }

    @Test
    @DisplayName("F02: khởi tạo upload khi chưa đăng nhập bị từ chối 401")
    void initUpload_anonymous_gets401() {
        UploadException ex = Assertions.assertThrows(UploadException.class,
                () -> uploadService.initUpload(null, "a.mp4", 1024L, "video/mp4", "fp"));
        Assertions.assertEquals(HttpStatus.UNAUTHORIZED, ex.getHttpStatus());
        Assertions.assertEquals("AUTH_REQUIRED", ex.getErrorCode());
    }

    @Test
    @DisplayName("F02: không đọc được phiên upload có ownerId null (phiên guest cũ) nếu không phải admin")
    void legacyGuestUpload_notReadableByOthers() {
        UUID id = UUID.randomUUID();
        UploadEntity legacy = new UploadEntity();
        legacy.setId(id);
        legacy.setOwnerId(null);          // phiên guest cũ trước khi vá
        legacy.setStatus(UploadStatus.IN_PROGRESS);
        Mockito.when(uploadRepository.findById(id)).thenReturn(Optional.of(legacy));

        UploadException ex = Assertions.assertThrows(UploadException.class,
                () -> uploadService.getUploadStatus(id, 2L, false));
        Assertions.assertEquals(HttpStatus.NOT_FOUND, ex.getHttpStatus(),
                "Phiên ownerId null không được coi là 'của mọi người'");
    }
}

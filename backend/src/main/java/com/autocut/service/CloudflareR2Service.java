package com.autocut.service;

import io.github.cdimascio.dotenv.Dotenv;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3Configuration;
import software.amazon.awssdk.services.s3.model.*;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;
import software.amazon.awssdk.services.s3.presigner.model.PresignedUploadPartRequest;
import software.amazon.awssdk.services.s3.presigner.model.UploadPartPresignRequest;

import java.io.File;
import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

@Service
public class CloudflareR2Service {

    private static final Logger log = LoggerFactory.getLogger(CloudflareR2Service.class);
    public static final long MAX_STORAGE_LIMIT_BYTES = 8L * 1024 * 1024 * 1024; // Trần an toàn 8GB (tránh vượt 10GB free của Cloudflare)
    public static final String ROOT_FOLDER = "autocut/";
    private final String endpoint;
    private final String bucketName;
    private final String accessKeyId;
    private final String secretAccessKey;
    private final String publicUrl;
    /**
     * Địa chỉ dạng {@code endpoint/bucket/key} thay vì {@code bucket.endpoint/key}.
     * Cloudflare R2 hiểu cả hai; S3 tự dựng (MinIO, s3mock, Ceph) thường chỉ
     * hiểu path-style. Mặc định tắt để không đổi hành vi trên production.
     */
    private final boolean pathStyle;
    private S3Client s3Client;
    private S3Presigner s3Presigner;

    @org.springframework.beans.factory.annotation.Autowired
    public CloudflareR2Service(ConfigService configService, org.springframework.core.env.Environment springEnv) {
        Dotenv dotenv = configService.getDotenv();
        // Thứ tự ưu tiên: Spring Environment (cho phép test trỏ vào MinIO cục bộ
        // bằng @DynamicPropertySource) → .env (runtime thật) → giá trị mặc định.
        // Trước đây chỉ đọc .env nên test buộc phải dùng credential thật trên
        // Cloudflare, và đỏ ngay trên CI vì không có secret production (FR-10).
        this.endpoint = resolve(springEnv, dotenv, "R2_ENDPOINT",
                "https://7b8d9e6bf945add2f99f39d0746a42f3.r2.cloudflarestorage.com");
        this.bucketName = resolve(springEnv, dotenv, "R2_BUCKET_NAME", "autocut");
        this.accessKeyId = resolve(springEnv, dotenv, "R2_ACCESS_KEY_ID", "");
        this.secretAccessKey = resolve(springEnv, dotenv, "R2_SECRET_ACCESS_KEY", "");
        this.publicUrl = resolve(springEnv, dotenv, "R2_PUBLIC_URL", "");
        this.pathStyle = Boolean.parseBoolean(
                resolve(springEnv, dotenv, "R2_PATH_STYLE", "false"));

        if (!accessKeyId.isBlank() && !secretAccessKey.isBlank()) {
            initClient();
        } else {
            log.warn("Cloudflare R2 chưa cấu hình R2_ACCESS_KEY_ID hoặc R2_SECRET_ACCESS_KEY trong .env");
        }
    }

    /** Constructor dùng cho unit test với mock S3Client / S3Presigner. */
    CloudflareR2Service(S3Client s3Client, S3Presigner s3Presigner, String bucketName) {
        this.endpoint = "";
        this.bucketName = bucketName;
        this.accessKeyId = "";
        this.secretAccessKey = "";
        this.publicUrl = "";
        this.pathStyle = false;
        this.s3Client = s3Client;
        this.s3Presigner = s3Presigner;
    }

    /** Lấy giá trị theo thứ tự: Spring Environment → .env → mặc định. */
    private static String resolve(org.springframework.core.env.Environment env,
                                  Dotenv dotenv, String key, String fallback) {
        String fromSpring = env.getProperty(key);
        if (fromSpring != null && !fromSpring.isBlank()) {
            return fromSpring;
        }
        String fromDotenv = dotenv.get(key);
        return (fromDotenv != null && !fromDotenv.isBlank()) ? fromDotenv : fallback;
    }

    private void initClient() {
        try {
            StaticCredentialsProvider creds = StaticCredentialsProvider.create(
                    AwsBasicCredentials.create(accessKeyId, secretAccessKey)
            );
            S3Configuration s3Config = S3Configuration.builder()
                    .pathStyleAccessEnabled(pathStyle)
                    .build();
            URI endpointUri = URI.create(endpoint);

            this.s3Client = S3Client.builder()
                    .endpointOverride(endpointUri)
                    .credentialsProvider(creds)
                    .region(Region.of("auto"))
                    .serviceConfiguration(s3Config)
                    .build();
            this.s3Presigner = S3Presigner.builder()
                    .endpointOverride(endpointUri)
                    .credentialsProvider(creds)
                    .region(Region.of("auto"))
                    .serviceConfiguration(s3Config)
                    .build();
            log.info("Khởi tạo Cloudflare R2 S3Client & S3Presigner thành công cho bucket: {}", bucketName);
        } catch (Exception e) {
            log.error("Lỗi khi kết nối Cloudflare R2: {}", e.getMessage());
        }
    }

    /**
     * Tính tổng dung lượng hiện tại đang lưu trữ trong bucket (bytes)
     */
    public long getCurrentUsageBytes() {
        if (s3Client == null) return 0;
        long totalBytes = 0;
        String continuationToken = null;

        do {
            ListObjectsV2Request.Builder builder = ListObjectsV2Request.builder()
                    .bucket(bucketName)
                    .prefix(ROOT_FOLDER);
            if (continuationToken != null) {
                builder.continuationToken(continuationToken);
            }

            ListObjectsV2Response res = s3Client.listObjectsV2(builder.build());
            for (S3Object obj : res.contents()) {
                totalBytes += obj.size();
            }
            continuationToken = res.nextContinuationToken();
        } while (continuationToken != null);

        return totalBytes;
    }

    /**
     * Tải một file lên Cloudflare R2 bên trong folder "autocut/"
     * Tự động kiểm tra trần dung lượng 8GB để bảo vệ tài khoản, tránh phát sinh phí ngoài ý muốn.
     *
     * @param localFilePath Đường dẫn file trên ổ cứng máy
     * @param relativeKey   Đường dẫn tương đối bên trong folder autocut (vd: uploads/Bai05.mp4)
     * @return URL truy cập file
     */
    public String uploadFile(Path localFilePath, String relativeKey) {
        if (s3Client == null) {
            throw new IllegalStateException("Cloudflare R2 chua duoc cau hinh Access Key!");
        }

        File file = localFilePath.toFile();
        if (!file.exists()) {
            throw new IllegalArgumentException("File nguồn không tồn tại: " + localFilePath);
        }

        long fileSize = file.length();
        long currentUsage = getCurrentUsageBytes();

        // Kiểm tra trần 8GB
        if (currentUsage + fileSize > MAX_STORAGE_LIMIT_BYTES) {
            double currentGb = (double) currentUsage / (1024 * 1024 * 1024);
            double incomingGb = (double) fileSize / (1024 * 1024 * 1024);
            String err = String.format("CẢNH BÁO: Dung lượng lưu trữ Cloudflare R2 đã đạt %.2f GB / 8.00 GB giới hạn an toàn. Không thể upload thêm file %.2f GB để tránh phát sinh chi phí!",
                    currentGb, incomingGb);
            log.error(err);
            throw new IllegalStateException(err);
        }

        // Tự động ghim tiền tố folder autocut/
        String finalKey = relativeKey.startsWith("/") ? relativeKey.substring(1) : relativeKey;
        if (!finalKey.startsWith(ROOT_FOLDER)) {
            finalKey = ROOT_FOLDER + finalKey;
        }

        PutObjectRequest request = PutObjectRequest.builder()
                .bucket(bucketName)
                .key(finalKey)
                .build();

        log.info("Bắt đầu upload lên Cloudflare R2: {} -> {}/{}", file.getName(), bucketName, finalKey);
        s3Client.putObject(request, RequestBody.fromFile(file));
        log.info("Upload hoàn tất lên R2: {}", finalKey);

        if (publicUrl != null && !publicUrl.isBlank()) {
            return publicUrl.endsWith("/") ? publicUrl + finalKey : publicUrl + "/" + finalKey;
        }
        return endpoint + "/" + bucketName + "/" + finalKey;
    }

    public boolean isConfigured() {
        return s3Client != null;
    }

    /** Khởi tạo phiên upload chia khúc trên R2 (F11). */
    public String createMultipartUpload(String key, String contentType) {
        requireConfigured();
        CreateMultipartUploadResponse res = s3Client.createMultipartUpload(
                CreateMultipartUploadRequest.builder()
                        .bucket(bucketName)
                        .key(key)
                        .contentType(contentType)
                        .build()
        );
        return res.uploadId();
    }

    /** Ký sẵn URL PUT cho 1 khúc upload trực tiếp từ trình duyệt lên R2 (F11). */
    public String presignUploadPart(String key, String uploadId, int partNumber, Duration expiry) {
        if (s3Presigner == null) {
            throw new IllegalStateException("Cloudflare R2 S3Presigner chưa được cấu hình!");
        }
        UploadPartRequest partReq = UploadPartRequest.builder()
                .bucket(bucketName)
                .key(key)
                .uploadId(uploadId)
                .partNumber(partNumber)
                .build();
        UploadPartPresignRequest presignReq = UploadPartPresignRequest.builder()
                .signatureDuration(expiry != null ? expiry : Duration.ofHours(1))
                .uploadPartRequest(partReq)
                .build();
        PresignedUploadPartRequest presigned = s3Presigner.presignUploadPart(presignReq);
        return presigned.url().toString();
    }

    /** Lấy toàn bộ danh sách các khúc đã upload thành công trên R2 (tự động phân trang). */
    public List<CompletedPart> listParts(String key, String uploadId) {
        requireConfigured();
        List<CompletedPart> parts = new ArrayList<>();
        Integer marker = null;

        do {
            ListPartsRequest.Builder builder = ListPartsRequest.builder()
                    .bucket(bucketName)
                    .key(key)
                    .uploadId(uploadId)
                    .maxParts(1000);
            if (marker != null) {
                builder.partNumberMarker(marker);
            }
            ListPartsResponse res = s3Client.listParts(builder.build());
            for (Part p : res.parts()) {
                parts.add(CompletedPart.builder()
                        .partNumber(p.partNumber())
                        .eTag(p.eTag())
                        .build());
            }
            marker = Boolean.TRUE.equals(res.isTruncated()) ? res.nextPartNumberMarker() : null;
        } while (marker != null);

        return parts;
    }

    /** Hoàn tất ghép các khúc trên R2 thành đối tượng hoàn chỉnh. */
    public void completeMultipartUpload(String key, String uploadId, List<CompletedPart> parts) {
        requireConfigured();
        s3Client.completeMultipartUpload(
                CompleteMultipartUploadRequest.builder()
                        .bucket(bucketName)
                        .key(key)
                        .uploadId(uploadId)
                        .multipartUpload(CompletedMultipartUpload.builder().parts(parts).build())
                        .build()
        );
    }

    /** Huỷ phiên upload dở trên R2 và giải phóng các khúc tạm. */
    public void abortMultipartUpload(String key, String uploadId) {
        requireConfigured();
        s3Client.abortMultipartUpload(
                AbortMultipartUploadRequest.builder()
                        .bucket(bucketName)
                        .key(key)
                        .uploadId(uploadId)
                        .build()
        );
    }

    /** Kiểm tra kích thước đối tượng đã ghép trên R2. */
    public long headObjectSize(String key) {
        requireConfigured();
        HeadObjectResponse head = s3Client.headObject(
                HeadObjectRequest.builder()
                        .bucket(bucketName)
                        .key(key)
                        .build()
        );
        return head.contentLength() != null ? head.contentLength() : 0L;
    }

    private void requireConfigured() {
        if (s3Client == null) {
            throw new IllegalStateException("Cloudflare R2 chưa được cấu hình Access Key!");
        }
    }
}

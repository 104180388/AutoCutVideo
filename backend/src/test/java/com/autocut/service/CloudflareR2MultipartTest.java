package com.autocut.service;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.*;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;

import java.net.URI;
import java.time.Duration;
import java.util.List;

class CloudflareR2MultipartTest {

    @Test
    @DisplayName("presignUploadPart tạo URL ký sẵn chứa partNumber, uploadId và X-Amz-Signature (không gọi mạng)")
    void presignUploadPart_containsPartNumberAndUploadId() {
        S3Client mockS3 = Mockito.mock(S3Client.class);
        S3Presigner presigner = S3Presigner.builder()
                .endpointOverride(URI.create("https://example.r2.cloudflarestorage.com"))
                .credentialsProvider(StaticCredentialsProvider.create(
                        AwsBasicCredentials.create("test-key", "test-secret")
                ))
                .region(Region.of("auto"))
                .build();

        CloudflareR2Service service = new CloudflareR2Service(mockS3, presigner, "autocut");
        String url = service.presignUploadPart(
                "autocut/users/1/originals/video.mp4",
                "upload-xyz",
                5,
                Duration.ofHours(1)
        );

        Assertions.assertTrue(url.contains("partNumber=5"), "URL phải có partNumber=5: " + url);
        Assertions.assertTrue(url.contains("uploadId=upload-xyz"), "URL phải có uploadId=upload-xyz: " + url);
        Assertions.assertTrue(url.contains("X-Amz-Signature="), "URL phải có chữ ký SigV4: " + url);
        presigner.close();
    }

    @Test
    @DisplayName("listParts tự động đi hết các trang phân trang từ R2")
    void listParts_followsPagination() {
        S3Client mockS3 = Mockito.mock(S3Client.class);
        S3Presigner mockPresigner = Mockito.mock(S3Presigner.class);
        CloudflareR2Service service = new CloudflareR2Service(mockS3, mockPresigner, "autocut");

        Part p1 = Part.builder().partNumber(1).eTag("\"etag1\"").size(16L * 1024 * 1024).build();
        Part p2 = Part.builder().partNumber(2).eTag("\"etag2\"").size(16L * 1024 * 1024).build();

        ListPartsResponse page1 = ListPartsResponse.builder()
                .parts(p1)
                .isTruncated(true)
                .nextPartNumberMarker(1)
                .build();
        ListPartsResponse page2 = ListPartsResponse.builder()
                .parts(p2)
                .isTruncated(false)
                .build();

        Mockito.when(mockS3.listParts(Mockito.any(ListPartsRequest.class)))
                .thenReturn(page1)
                .thenReturn(page2);

        List<CompletedPart> result = service.listParts("autocut/users/1/originals/v.mp4", "up-1");

        Assertions.assertEquals(2, result.size());
        Assertions.assertEquals(1, result.get(0).partNumber());
        Assertions.assertEquals("\"etag1\"", result.get(0).eTag());
        Assertions.assertEquals(2, result.get(1).partNumber());
        Assertions.assertEquals("\"etag2\"", result.get(1).eTag());
        Mockito.verify(mockS3, Mockito.times(2)).listParts(Mockito.any(ListPartsRequest.class));
    }

    @Test
    @DisplayName("createMultipartUpload, completeMultipartUpload, abortMultipartUpload, headObjectSize gọi đúng S3Client")
    void createCompleteAbortHead_delegateToS3Client() {
        S3Client mockS3 = Mockito.mock(S3Client.class);
        S3Presigner mockPresigner = Mockito.mock(S3Presigner.class);
        CloudflareR2Service service = new CloudflareR2Service(mockS3, mockPresigner, "autocut");

        Mockito.when(mockS3.createMultipartUpload(Mockito.any(CreateMultipartUploadRequest.class)))
                .thenReturn(CreateMultipartUploadResponse.builder().uploadId("u-999").build());
        Mockito.when(mockS3.headObject(Mockito.any(HeadObjectRequest.class)))
                .thenReturn(HeadObjectResponse.builder().contentLength(32000L).build());

        String uploadId = service.createMultipartUpload("autocut/users/1/originals/a.mp4", "video/mp4");
        Assertions.assertEquals("u-999", uploadId);

        List<CompletedPart> parts = List.of(
                CompletedPart.builder().partNumber(1).eTag("\"e1\"").build()
        );
        service.completeMultipartUpload("autocut/users/1/originals/a.mp4", "u-999", parts);
        Mockito.verify(mockS3).completeMultipartUpload(Mockito.any(CompleteMultipartUploadRequest.class));

        long size = service.headObjectSize("autocut/users/1/originals/a.mp4");
        Assertions.assertEquals(32000L, size);

        service.abortMultipartUpload("autocut/users/1/originals/a.mp4", "u-999");
        Mockito.verify(mockS3).abortMultipartUpload(Mockito.any(AbortMultipartUploadRequest.class));
    }

    @Test
    @DisplayName("Chưa cấu hình R2 ném IllegalStateException khi gọi multipart")
    void unconfiguredService_throwsIllegalState() {
        CloudflareR2Service unconfigured = new CloudflareR2Service(null, null, "autocut");
        Assertions.assertFalse(unconfigured.isConfigured());
        Assertions.assertThrows(IllegalStateException.class,
                () -> unconfigured.createMultipartUpload("k", "video/mp4"));
    }
}

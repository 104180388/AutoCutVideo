package com.autocut.upload;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import com.autocut.auth.AuthPrincipal;
import org.mockito.Mockito;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.util.List;
import java.util.Map;
import java.util.UUID;

class UploadControllerTest {
    private UploadService uploadService;
    private UploadController controller;

    /** Danh tính người gọi — API upload bắt buộc đăng nhập (F02/AD-5). */
    private static AuthPrincipal owner() {
        return new AuthPrincipal(1L, "owner@test.local", "INSTRUCTOR", false, "jti-1");
    }

    @BeforeEach
    void setUp() {
        uploadService = Mockito.mock(UploadService.class);
        controller = new UploadController(uploadService);
    }

    @Test
    @DisplayName("POST /api/v1/uploads trả 201 khi tạo mới và 200 khi resume")
    void initUpload_returns201Or200() {
        Mockito.when(uploadService.initUpload(Mockito.any(), Mockito.eq("a.mp4"), Mockito.eq(100L), Mockito.eq("video/mp4"), Mockito.eq("fp")))
                .thenReturn(Map.of("uploadId", "u1", "resumed", false));

        ResponseEntity<?> created = controller.initUpload(Map.of(
                "fileName", "a.mp4",
                "fileSize", 100,
                "contentType", "video/mp4",
                "fingerprint", "fp"
        ), owner());
        Assertions.assertEquals(HttpStatus.CREATED, created.getStatusCode());

        Mockito.when(uploadService.initUpload(Mockito.any(), Mockito.eq("a.mp4"), Mockito.eq(100L), Mockito.eq("video/mp4"), Mockito.eq("fp")))
                .thenReturn(Map.of("uploadId", "u1", "resumed", true, "completedParts", List.of(1, 2)));

        ResponseEntity<?> resumed = controller.initUpload(Map.of(
                "fileName", "a.mp4",
                "fileSize", 100,
                "contentType", "video/mp4",
                "fingerprint", "fp"
        ), owner());
        Assertions.assertEquals(HttpStatus.OK, resumed.getStatusCode());
    }

    @Test
    @DisplayName("F02: request không có danh tính bị từ chối 401, không tạo phiên 'guest'")
    void initUpload_withoutPrincipal_isRejected() {
        Mockito.when(uploadService.initUpload(Mockito.isNull(), Mockito.any(), Mockito.anyLong(),
                        Mockito.any(), Mockito.any()))
                .thenThrow(new UploadException(HttpStatus.UNAUTHORIZED,
                        "AUTH_REQUIRED", "Cần đăng nhập để tải video lên"));

        UploadException ex = Assertions.assertThrows(UploadException.class,
                () -> controller.initUpload(Map.of(
                        "fileName", "a.mp4",
                        "fileSize", 100,
                        "contentType", "video/mp4",
                        "fingerprint", "fp"
                ), null));
        Assertions.assertEquals(HttpStatus.UNAUTHORIZED, ex.getHttpStatus());
    }

    @Test
    @DisplayName("UploadException được chuyển thành HTTP status tương ứng qua @ExceptionHandler")
    void exception_mapsToHttpStatus() throws Exception {
        UUID id = UUID.randomUUID();
        Mockito.when(uploadService.getUploadStatus(Mockito.eq(id), Mockito.any(), Mockito.anyBoolean()))
                .thenThrow(new UploadException(HttpStatus.NOT_FOUND, "UPLOAD_NOT_FOUND", "Không tìm thấy"));

        org.springframework.test.web.servlet.MockMvc mvc =
                org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup(controller)
                        .setCustomArgumentResolvers(
                                new org.springframework.security.web.method.annotation.AuthenticationPrincipalArgumentResolver()
                        )
                        .build();
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/api/v1/uploads/" + id))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isNotFound())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.error.code").value("UPLOAD_NOT_FOUND"));
    }
}

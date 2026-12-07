package com.autocut.auth;

import com.autocut.entity.VideoEntity;
import com.autocut.repository.VideoRepository;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.http.HttpStatus;

import java.util.List;
import java.util.Optional;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * F02 — kiểm luật quyền ở đúng một chỗ (AccessService).
 *
 * <p>Trọng tâm là phân biệt 404 và 403 theo AD-2: người không xem được thì phải
 * nhận 404, vì 403 sẽ nói cho họ biết video đó có tồn tại hay không.
 */
class AccessServiceTest {

    private static final long VIDEO_ID = 42L;

    private VideoAccessRepository accessRepo;
    private VideoRepository videoRepo;
    private AccessService service;
    private VideoEntity video;

    @BeforeEach
    void setUp() {
        accessRepo = Mockito.mock(VideoAccessRepository.class);
        videoRepo = Mockito.mock(VideoRepository.class);
        service = new AccessService(accessRepo, videoRepo);

        video = Mockito.mock(VideoEntity.class);
        when(video.getId()).thenReturn(VIDEO_ID);
        when(videoRepo.findById(VIDEO_ID)).thenReturn(Optional.of(video));
    }

    private static AuthPrincipal principal(long id, String role) {
        return new AuthPrincipal(id, "u" + id + "@x.vn", role, false, "jti");
    }

    private void grantRole(long userId, VideoAccessRole role) {
        when(accessRepo.findByVideoIdAndUserId(VIDEO_ID, userId))
                .thenReturn(Optional.of(new VideoAccessEntity(VIDEO_ID, userId, role, 1L)));
    }

    // ------------------------------------------------------------ OWNER

    @Test
    @DisplayName("Chủ sở hữu được sửa phân đoạn")
    void owner_canEdit() {
        grantRole(1L, VideoAccessRole.OWNER);
        Assertions.assertDoesNotThrow(() -> service.require(principal(1L, "INSTRUCTOR"), VIDEO_ID, Permission.EDIT));
    }

    @Test
    @DisplayName("Chủ sở hữu được cấp quyền cho người khác")
    void owner_canManage() {
        grantRole(1L, VideoAccessRole.OWNER);
        Assertions.assertDoesNotThrow(() -> service.require(principal(1L, "INSTRUCTOR"), VIDEO_ID, Permission.MANAGE));
    }

    // ------------------------------------------------------------ VIEWER

    @Test
    @DisplayName("VIEWER xem được nhưng sửa thì 403 FORBIDDEN_ACTION")
    void viewer_cannotEdit_throwsForbiddenAction() {
        grantRole(5L, VideoAccessRole.VIEWER);

        AuthException ex = Assertions.assertThrows(AuthException.class,
                () -> service.require(principal(5L, "VIEWER"), VIDEO_ID, Permission.EDIT));

        Assertions.assertEquals(HttpStatus.FORBIDDEN, ex.getStatus());
        Assertions.assertEquals("FORBIDDEN_ACTION", ex.getCode());
    }

    @Test
    @DisplayName("VIEWER vẫn xem được (AC-3 nửa sau: GET segments phải 200)")
    void viewer_canView() {
        grantRole(5L, VideoAccessRole.VIEWER);
        Assertions.assertDoesNotThrow(() -> service.require(principal(5L, "VIEWER"), VIDEO_ID, Permission.VIEW));
    }

    // ------------------------------------------------------------ REVIEWER

    @Test
    @DisplayName("REVIEWER duyệt được nhưng KHÔNG sửa được (AC-11)")
    void reviewer_canReview_cannotEdit() {
        grantRole(7L, VideoAccessRole.REVIEWER);
        AuthPrincipal reviewer = principal(7L, "INSTRUCTOR");

        Assertions.assertDoesNotThrow(() -> service.require(reviewer, VIDEO_ID, Permission.REVIEW));

        AuthException ex = Assertions.assertThrows(AuthException.class,
                () -> service.require(reviewer, VIDEO_ID, Permission.EDIT));
        Assertions.assertEquals("FORBIDDEN_ACTION", ex.getCode());
    }

    @Test
    @DisplayName("EDITOR sửa được nhưng KHÔNG duyệt được — REVIEW và EDIT không lồng nhau")
    void editor_canEdit_cannotReview() {
        grantRole(8L, VideoAccessRole.EDITOR);
        AuthPrincipal editor = principal(8L, "INSTRUCTOR");

        Assertions.assertDoesNotThrow(() -> service.require(editor, VIDEO_ID, Permission.EDIT));

        AuthException ex = Assertions.assertThrows(AuthException.class,
                () -> service.require(editor, VIDEO_ID, Permission.REVIEW));
        Assertions.assertEquals("FORBIDDEN_ACTION", ex.getCode());
    }

    // ------------------------------------------------------------ người lạ

    @Test
    @DisplayName("Người không được chia sẻ nhận 404 chứ không 403 (AC-1, AD-2)")
    void stranger_view_throwsNotFound() {
        when(accessRepo.findByVideoIdAndUserId(VIDEO_ID, 99L)).thenReturn(Optional.empty());

        AuthException ex = Assertions.assertThrows(AuthException.class,
                () -> service.require(principal(99L, "INSTRUCTOR"), VIDEO_ID, Permission.VIEW));

        Assertions.assertEquals(HttpStatus.NOT_FOUND, ex.getStatus(),
                "Phải là 404: trả 403 sẽ cho người lạ biết video này có tồn tại");
        Assertions.assertEquals("VIDEO_NOT_FOUND", ex.getCode());
    }

    @Test
    @DisplayName("Video không tồn tại cũng trả 404 cùng mã — không lộ sự khác biệt")
    void missingVideo_throwsNotFound() {
        when(videoRepo.findById(777L)).thenReturn(Optional.empty());

        AuthException ex = Assertions.assertThrows(AuthException.class,
                () -> service.require(principal(1L, "INSTRUCTOR"), 777L, Permission.VIEW));

        Assertions.assertEquals(HttpStatus.NOT_FOUND, ex.getStatus());
        Assertions.assertEquals("VIDEO_NOT_FOUND", ex.getCode());
    }

    @Test
    @DisplayName("Chưa đăng nhập thì 404, không phải 401 — controller lo phần 401")
    void nullPrincipal_throwsNotFound() {
        AuthException ex = Assertions.assertThrows(AuthException.class,
                () -> service.require(null, VIDEO_ID, Permission.VIEW));
        Assertions.assertEquals(HttpStatus.NOT_FOUND, ex.getStatus());
    }

    // ------------------------------------------------------------ ADMIN

    @Test
    @DisplayName("ADMIN xem và thao tác mọi video, không cần dòng video_access (AC-6)")
    void admin_canViewAll() {
        Assertions.assertDoesNotThrow(
                () -> service.require(principal(2L, "ADMIN"), VIDEO_ID, Permission.MANAGE));
        verify(accessRepo, never()).findByVideoIdAndUserId(any(), any());
    }

    @Test
    @DisplayName("ADMIN thấy mọi video trong /list")
    void admin_visibleIds_areAll() {
        VideoEntity other = Mockito.mock(VideoEntity.class);
        when(other.getId()).thenReturn(99L);
        when(videoRepo.findAll()).thenReturn(List.of(video, other));

        Assertions.assertEquals(List.of(VIDEO_ID, 99L),
                service.visibleVideoIds(principal(2L, "ADMIN")));
    }

    // ------------------------------------------------------------ /list

    @Test
    @DisplayName("/list của người thường chỉ có video được chia sẻ (AC-2)")
    void normalUser_visibleIds_onlyGranted() {
        when(accessRepo.findVideoIdsByUserId(1L)).thenReturn(List.of(11L, 12L));
        Assertions.assertEquals(List.of(11L, 12L), service.visibleVideoIds(principal(1L, "INSTRUCTOR")));
    }

    @Test
    @DisplayName("visibleOnly giữ nguyên thứ tự đầu vào, chỉ bỏ video không có quyền")
    void visibleOnly_filtersKeepingOrder() {
        VideoEntity a = Mockito.mock(VideoEntity.class);
        VideoEntity b = Mockito.mock(VideoEntity.class);
        when(a.getId()).thenReturn(12L);
        when(b.getId()).thenReturn(11L);
        when(accessRepo.findVideoIdsByUserId(1L)).thenReturn(List.of(11L, 12L));

        List<VideoEntity> result = service.visibleOnly(principal(1L, "INSTRUCTOR"), List.of(a, b));
        Assertions.assertEquals(List.of(a.getId(), b.getId()),
                result.stream().map(VideoEntity::getId).toList());
    }

    // ------------------------------------------------------------ cấp / thu hồi

    @Test
    @DisplayName("Cấp quyền cho người mới tạo dòng mới")
    void grant_createsNew() {
        when(accessRepo.findByVideoIdAndUserId(VIDEO_ID, 5L)).thenReturn(Optional.empty());

        service.grant(VIDEO_ID, 5L, VideoAccessRole.EDITOR, 1L);

        verify(accessRepo).save(Mockito.argThat(e ->
                e.getVideoId().equals(VIDEO_ID)
                        && e.getUserId().equals(5L)
                        && e.getPermission() == VideoAccessRole.EDITOR
                        && e.getGrantedBy().equals(1L)));
    }

    @Test
    @DisplayName("Đổi quyền là UPDATE dòng đã có, không phải INSERT (sẽ vi phạm khoá chính)")
    void grant_updatesExisting() {
        VideoAccessEntity existing = new VideoAccessEntity(VIDEO_ID, 5L, VideoAccessRole.VIEWER, 1L);
        when(accessRepo.findByVideoIdAndUserId(VIDEO_ID, 5L)).thenReturn(Optional.of(existing));

        service.grant(VIDEO_ID, 5L, VideoAccessRole.EDITOR, 3L);

        Assertions.assertEquals(VideoAccessRole.EDITOR, existing.getPermission());
        verify(accessRepo).save(existing);
    }

    @Test
    @DisplayName("Không thu hồi được quyền của OWNER (AC-4 tinh thần: OWNER không bị gỡ)")
    void revoke_ownerIsRefused() {
        VideoAccessEntity owner = new VideoAccessEntity(VIDEO_ID, 1L, VideoAccessRole.OWNER, 1L);
        when(accessRepo.findByVideoIdAndUserId(VIDEO_ID, 1L)).thenReturn(Optional.of(owner));

        AuthException ex = Assertions.assertThrows(AuthException.class,
                () -> service.revoke(VIDEO_ID, 1L));

        Assertions.assertEquals(HttpStatus.FORBIDDEN, ex.getStatus());
        Assertions.assertEquals("FORBIDDEN_ACTION", ex.getCode());
        verify(accessRepo, never()).delete(any());
    }

    @Test
    @DisplayName("Thu hồi quyền của EDITOR thì xoá được")
    void revoke_editorIsDeleted() {
        VideoAccessEntity editor = new VideoAccessEntity(VIDEO_ID, 5L, VideoAccessRole.EDITOR, 1L);
        when(accessRepo.findByVideoIdAndUserId(VIDEO_ID, 5L)).thenReturn(Optional.of(editor));

        service.revoke(VIDEO_ID, 5L);

        verify(accessRepo).delete(editor);
    }

    // ------------------------------------------------------------ bảng FR-2

    @Test
    @DisplayName("Bảng quyền FR-2: VIEWER chỉ xem và tải, không bình luận")
    void permissionMatrix_matchesSpec() {
        Assertions.assertTrue(VideoAccessRole.VIEWER.allows(Permission.VIEW));
        Assertions.assertTrue(VideoAccessRole.VIEWER.allows(Permission.DOWNLOAD));
        Assertions.assertFalse(VideoAccessRole.VIEWER.allows(Permission.COMMENT),
                "Bảng FR-2 ghi VIEWER KHÔNG được bình luận");

        Assertions.assertTrue(VideoAccessRole.REVIEWER.allows(Permission.COMMENT));
        Assertions.assertTrue(VideoAccessRole.REVIEWER.allows(Permission.REVIEW));
        Assertions.assertFalse(VideoAccessRole.REVIEWER.allows(Permission.EDIT));

        Assertions.assertTrue(VideoAccessRole.EDITOR.allows(Permission.EDIT));
        Assertions.assertFalse(VideoAccessRole.EDITOR.allows(Permission.REVIEW));
        Assertions.assertFalse(VideoAccessRole.EDITOR.allows(Permission.MANAGE),
                "EDITOR không được cấp quyền hay xoá video");

        for (Permission p : Permission.values()) {
            Assertions.assertTrue(VideoAccessRole.OWNER.allows(p), "OWNER phải có mọi quyền: " + p);
        }
    }
}

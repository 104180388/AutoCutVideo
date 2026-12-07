package com.autocut.auth;

import com.autocut.entity.VideoEntity;
import com.autocut.repository.VideoRepository;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Collection;
import java.util.Collections;
import java.util.EnumSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * Chỗ DUY NHẤT quyết định ai được làm gì trên video (F02 AD-1, NFR §5).
 *
 * <p>Mọi controller gọi vào đây thay vì tự so sánh {@code ownerId}. Lý do không
 * phải cho đẹp: sau này F41 (khoá học) và F49 (tổ chức) cắm thêm nhánh quyền,
 * nếu logic nằm rải ở từng controller thì phải sửa hàng chục chỗ và chắc chắn
 * sót một chỗ — sót một chỗ là rò rỉ dữ liệu.
 *
 * <p>Hai loại lỗi, phân biệt theo AD-2:
 * <ul>
 *   <li>Không có {@code VIEW} → 404 {@code VIDEO_NOT_FOUND}. Không phải 403, vì
 *       403 sẽ nói cho người lạ biết video đó có tồn tại.</li>
 *   <li>Có {@code VIEW} nhưng thiếu quyền hành động → 403 {@code FORBIDDEN_ACTION}.</li>
 * </ul>
 */
@Service
public class AccessService {

    /** ADMIN hệ thống có mọi quyền trên mọi video (FR-2). */
    private static final Set<Permission> ALL_PERMISSIONS =
            Collections.unmodifiableSet(EnumSet.allOf(Permission.class));

    private final VideoAccessRepository videoAccessRepository;
    private final VideoRepository videoRepository;

    public AccessService(VideoAccessRepository videoAccessRepository,
                         VideoRepository videoRepository) {
        this.videoAccessRepository = videoAccessRepository;
        this.videoRepository = videoRepository;
    }

    // ---------------------------------------------------------------- đọc quyền

    /**
     * Tập quyền hiệu lực của người gọi trên một video.
     *
     * <p>Đây là hàm mở rộng duy nhất: F49 thêm nhánh tổ chức, F41 thêm nhánh khoá
     * học, cả hai chỉ sửa trong thân hàm này. Kết quả là hợp (union) của các nhánh,
     * nên thêm nhánh không làm mất quyền đã có.
     */
    @Transactional(readOnly = true)
    public Set<Permission> effectivePermissions(AuthPrincipal principal, VideoEntity video) {
        if (principal == null || video == null) {
            return Set.of();
        }

        // Nhánh 1: ADMIN hệ thống. Không cần truy vấn video_access.
        if (isSystemAdmin(principal)) {
            return ALL_PERMISSIONS;
        }

        // Nhánh 2: dòng video_access của chính người này.
        return videoAccessRepository
                .findByVideoIdAndUserId(video.getId(), principal.userId())
                .map(access -> Collections.unmodifiableSet(EnumSet.copyOf(access.getPermission().permissions())))
                .orElseGet(Set::of);
    }

    @Transactional(readOnly = true)
    public Set<Permission> permissionsOf(AuthPrincipal principal, Long videoId) {
        return videoRepository.findById(videoId)
                .map(video -> effectivePermissions(principal, video))
                .orElseGet(Set::of);
    }

    /**
     * Kiểm tra quyền, ném lỗi nếu không đủ.
     *
     * @throws AuthException 404 {@code VIDEO_NOT_FOUND} khi không có VIEW,
     *                       403 {@code FORBIDDEN_ACTION} khi thiếu {@code required}
     */
    @Transactional(readOnly = true)
    public void require(AuthPrincipal principal, Long videoId, Permission required) {
        VideoEntity video = videoRepository.findById(videoId)
                .orElseThrow(() -> notFound(videoId));

        Set<Permission> granted = effectivePermissions(principal, video);

        // Không có VIEW thì coi như video không tồn tại — kể cả khi video có thật.
        // Trả 403 ở đây sẽ cho người lạ biết id nào là thật, đúng thứ AD-2 cấm.
        if (!granted.contains(Permission.VIEW)) {
            throw notFound(videoId);
        }

        if (!granted.contains(required)) {
            throw new AuthException(HttpStatus.FORBIDDEN, "FORBIDDEN_ACTION",
                    "Bạn không có quyền thực hiện thao tác này trên video.");
        }
    }

    /** Như {@link #require} nhưng nhận sẵn entity, tránh truy vấn lại khi đã có. */
    @Transactional(readOnly = true)
    public void require(AuthPrincipal principal, VideoEntity video, Permission required) {
        Set<Permission> granted = effectivePermissions(principal, video);
        if (!granted.contains(Permission.VIEW)) {
            throw notFound(video.getId());
        }
        if (!granted.contains(required)) {
            throw new AuthException(HttpStatus.FORBIDDEN, "FORBIDDEN_ACTION",
                    "Bạn không có quyền thực hiện thao tác này trên video.");
        }
    }

    /** Video id nào người này xem được. ADMIN thấy tất cả (FR-4). */
    @Transactional(readOnly = true)
    public List<Long> visibleVideoIds(AuthPrincipal principal) {
        if (principal == null) {
            return List.of();
        }
        if (isSystemAdmin(principal)) {
            return videoRepository.findAll().stream().map(VideoEntity::getId).toList();
        }
        return videoAccessRepository.findVideoIdsByUserId(principal.userId());
    }

    /** Lọc một tập video về những cái người này xem được, giữ nguyên thứ tự đầu vào. */
    @Transactional(readOnly = true)
    public List<VideoEntity> visibleOnly(AuthPrincipal principal, Collection<VideoEntity> videos) {
        if (principal == null) {
            return List.of();
        }
        if (isSystemAdmin(principal)) {
            return List.copyOf(videos);
        }
        Set<Long> allowed = new LinkedHashSet<>(videoAccessRepository.findVideoIdsByUserId(principal.userId()));
        return videos.stream().filter(v -> allowed.contains(v.getId())).toList();
    }

    public boolean canView(AuthPrincipal principal, Long videoId) {
        return permissionsOf(principal, videoId).contains(Permission.VIEW);
    }

    // ---------------------------------------------------------------- cấp quyền

    /**
     * Gán chủ sở hữu cho video vừa upload (FR-3).
     *
     * <p>Gọi trong cùng transaction với lúc tạo video: nếu tách transaction mà
     * bước này lỗi, ta có video mồ côi không ai xem được, kể cả người vừa upload.
     */
    @Transactional
    public void grantOwner(Long videoId, Long ownerId) {
        Optional<VideoAccessEntity> existing = videoAccessRepository.findByVideoIdAndUserId(videoId, ownerId);
        if (existing.isPresent()) {
            VideoAccessEntity access = existing.get();
            access.setPermission(VideoAccessRole.OWNER);
            videoAccessRepository.save(access);
            return;
        }
        videoAccessRepository.save(new VideoAccessEntity(videoId, ownerId, VideoAccessRole.OWNER, ownerId));
    }

    /**
     * Cấp hoặc đổi quyền (FR-2). Chỉ OWNER gọi được — controller đã kiểm MANAGE.
     */
    @Transactional
    public void grant(Long videoId, Long targetUserId, VideoAccessRole role, Long grantedBy) {
        VideoAccessEntity access = videoAccessRepository
                .findByVideoIdAndUserId(videoId, targetUserId)
                .orElseGet(() -> new VideoAccessEntity(videoId, targetUserId, role, grantedBy));
        access.setPermission(role);
        access.setGrantedBy(grantedBy);
        videoAccessRepository.save(access);
    }

    /**
     * Thu hồi quyền (FR-2). OWNER không thu hồi được — nếu cho thu hồi thì video
     * không còn ai quản lý và không ai xoá được nó nữa.
     */
    @Transactional
    public void revoke(Long videoId, Long targetUserId) {
        VideoAccessEntity access = videoAccessRepository
                .findByVideoIdAndUserId(videoId, targetUserId)
                .orElseThrow(() -> new AuthException(HttpStatus.NOT_FOUND, "ACCESS_NOT_FOUND",
                        "Người này không có quyền trên video."));

        if (access.getPermission().isOwner()) {
            throw new AuthException(HttpStatus.FORBIDDEN, "FORBIDDEN_ACTION",
                    "Không thu hồi được quyền của chủ sở hữu.");
        }
        videoAccessRepository.delete(access);
    }

    @Transactional(readOnly = true)
    public List<VideoAccessEntity> listAccess(Long videoId) {
        return videoAccessRepository.findByVideoId(videoId);
    }

    // ---------------------------------------------------------------- nội bộ

    public static boolean isSystemAdmin(AuthPrincipal principal) {
        return principal != null && "ADMIN".equalsIgnoreCase(principal.role());
    }

    private static AuthException notFound(Long videoId) {
        return new AuthException(HttpStatus.NOT_FOUND, "VIDEO_NOT_FOUND",
                "Không tìm thấy video " + videoId + ".");
    }
}

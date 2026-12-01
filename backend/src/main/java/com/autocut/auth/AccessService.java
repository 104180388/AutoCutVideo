package com.autocut.auth;

import com.autocut.entity.VideoEntity;
import com.autocut.repository.VideoRepository;
import org.springframework.stereotype.Service;

import java.util.Optional;

/**
 * Kiểm quyền trên một video theo AD-1/AD-2.
 *
 * <p><b>Đây là bản tối thiểu của F10</b>, chưa phải bản đầy đủ của F02 (nhóm,
 * chia sẻ, thành viên lớp). F02 thay ruột hai hàm dưới, giữ nguyên chữ ký, nên
 * phía gọi không phải sửa.
 *
 * <p>Quy tắc AD-2:
 * <ul>
 *   <li>Không xem được video (không tồn tại hoặc không có quyền xem) → ném 404.
 *       Trả 404 chứ không phải 403 để không tiết lộ video có tồn tại hay không.</li>
 *   <li>Xem được nhưng không đủ quyền thao tác → 403 FORBIDDEN_ACTION.</li>
 * </ul>
 */
@Service
public class AccessService {

    /** Hành động cần kiểm quyền. */
    public enum Action {
        /** Chỉ xem: được xem status, mở SSE. */
        VIEW,
        /** Sửa: được chạy lại analyze. */
        EDIT
    }

    /** Không tìm thấy hoặc không có quyền xem — luôn ánh xạ thành 404. */
    public static class VideoNotFoundException extends RuntimeException {
        public VideoNotFoundException(String message) {
            super(message);
        }
    }

    /** Xem được nhưng không được thao tác — ánh xạ thành 403. */
    public static class ForbiddenActionException extends RuntimeException {
        public ForbiddenActionException(String message) {
            super(message);
        }
    }

    private final VideoRepository videoRepository;

    public AccessService(VideoRepository videoRepository) {
        this.videoRepository = videoRepository;
    }

    /**
     * Trả video nếu người dùng được phép làm {@code action}, ném nếu không.
     *
     * @throws VideoNotFoundException     khi không xem được video
     * @throws ForbiddenActionException   khi xem được nhưng không được sửa
     */
    public VideoEntity require(AuthPrincipal user, Long videoId, Action action) {
        if (user == null || user.userId() == null) {
            throw new VideoNotFoundException("Không tìm thấy video.");
        }
        Optional<VideoEntity> found = videoRepository.findById(videoId);
        if (found.isEmpty()) {
            throw new VideoNotFoundException("Không tìm thấy video.");
        }
        VideoEntity video = found.get();

        // Video không có chủ (dữ liệu cũ trước F01) thì coi như công khai để đọc:
        // nếu chặn, mọi video cũ đều 404 và không ai sửa được.
        boolean isOwner = video.getOwnerId() == null || video.getOwnerId().equals(user.userId());
        boolean isAdmin = "ADMIN".equalsIgnoreCase(user.role());

        if (!isOwner && !isAdmin) {
            throw new VideoNotFoundException("Không tìm thấy video.");
        }
        if (action == Action.EDIT && "VIEWER".equalsIgnoreCase(user.role())) {
            throw new ForbiddenActionException("Tài khoản chỉ xem không được thao tác trên video này.");
        }
        return video;
    }
}

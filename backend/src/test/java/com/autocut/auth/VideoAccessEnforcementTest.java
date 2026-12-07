package com.autocut.auth;

import com.autocut.entity.UserEntity;
import com.autocut.entity.VideoEntity;
import com.autocut.repository.UserRepository;
import com.autocut.repository.VideoRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * F02 — chứng minh phân quyền có hiệu lực THẬT qua HTTP, không chỉ ở tầng service.
 *
 * <p>Ba điều phải chứng minh được, nếu không thì "phân quyền" chỉ là code chết:
 * <ol>
 *   <li>Người khác mở video của tôi → 404 (không phải 403, để không lộ id có thật).</li>
 *   <li>Người có VIEW nhưng không có EDIT → 403 khi sửa.</li>
 *   <li>{@code /list} chỉ trả video mình xem được.</li>
 * </ol>
 *
 * <p>Dùng MockMvc THẬT với Spring Security (không mock AccessService) vì đây là thứ
 * cần kiểm: dây nối giữa controller và AccessService có thật hay không.
 */
@SpringBootTest
class VideoAccessEnforcementTest {

    @Autowired private WebApplicationContext context;
    @Autowired private UserRepository userRepository;
    @Autowired private VideoRepository videoRepository;
    @Autowired private AccessService accessService;
    @Autowired private JwtService jwtService;

    private MockMvc mockMvc;
    private final ObjectMapper mapper = new ObjectMapper();

    private UserEntity owner;
    private UserEntity stranger;
    private UserEntity viewer;
    private VideoEntity video;

    /**
     * Dọn SAU mỗi bài. H2 `mem:autocut_test` dùng chung giữa các @SpringBootTest,
     * nên video còn `owner_id` ở đây sẽ làm `userRepository.deleteAll()` của test
     * khác bị khoá ngoại chặn — và test đó đỏ vì lỗi của BÀI NÀY, không phải của nó.
     * Đã tái hiện: JobQueueTest đỏ dây chuyền sau khi chạy class này.
     *
     * <p>Phải xoá video_access trước video, và video trước users, đúng thứ tự khoá ngoại.
     */
    @org.junit.jupiter.api.AfterEach
    void cleanUp() {
        videoAccessRepository.deleteAll();
        videoRepository.deleteAll();
        userRepository.deleteAll();
    }

    @Autowired private VideoAccessRepository videoAccessRepository;

    @BeforeEach
    void setUp() {
        mockMvc = MockMvcBuilders.webAppContextSetup(context)
                .apply(SecurityMockMvcConfigurers.springSecurity())
                .build();

        videoRepository.deleteAll();
        userRepository.deleteAll();

        owner = userRepository.saveAndFlush(
                new UserEntity("acc_owner@x.vn", "h", "Chủ", "INSTRUCTOR"));
        stranger = userRepository.saveAndFlush(
                new UserEntity("acc_stranger@x.vn", "h", "Người lạ", "INSTRUCTOR"));
        viewer = userRepository.saveAndFlush(
                new UserEntity("acc_viewer@x.vn", "h", "Người xem", "EDITOR"));

        video = new VideoEntity("rieng_tu.mp4", "hash_" + System.nanoTime(), "UPLOADED", 1000L);
        video.setOwnerId(owner.getId());
        video.setR2Key("k");
        video.setCloudUrl("http://x");
        video = videoRepository.saveAndFlush(video);

        accessService.grantOwner(video.getId(), owner.getId());
        accessService.grant(video.getId(), viewer.getId(), VideoAccessRole.VIEWER, owner.getId());
    }

    /** Tạo Bearer token thật cho user, để đi qua JwtAuthFilter như request thật. */
    private String tokenFor(UserEntity u) {
        return "Bearer " + jwtService.issueAccessToken(u).token();
    }

    // ---------------------------------------------------------------- FR-5: 404

    @Test
    @DisplayName("FR-5: người lạ mở video của tôi -> 404, KHÔNG phải 403")
    void stranger_getsNotFound_notForbidden() throws Exception {
        mockMvc.perform(get("/api/video/" + video.getId())
                        .header("Authorization", tokenFor(stranger)))
                .andExpect(status().isNotFound());

        // 403 cũng là sai: nó nói "video này có thật, chỉ là mày không được xem".
        // Đó đúng là thứ AD-2 cấm.
    }

    @Test
    @DisplayName("Chủ sở hữu mở video của mình -> 200")
    void owner_getsOk() throws Exception {
        mockMvc.perform(get("/api/video/" + video.getId())
                        .header("Authorization", tokenFor(owner)))
                .andExpect(status().isOk());
    }

    @Test
    @DisplayName("Người được cấp VIEWER mở được -> 200")
    void viewer_getsOk() throws Exception {
        mockMvc.perform(get("/api/video/" + video.getId())
                        .header("Authorization", tokenFor(viewer)))
                .andExpect(status().isOk());
    }

    @Test
    @DisplayName("Chưa đăng nhập mở video -> 404 (không có VIEW)")
    void anonymous_getsNotFound() throws Exception {
        mockMvc.perform(get("/api/video/" + video.getId()))
                .andExpect(status().isNotFound());
    }

    // ---------------------------------------------------------------- FR-6: 403

    @Test
    @DisplayName("FR-6: VIEWER xem được nhưng KHÔNG sửa được -> 403")
    void viewer_canView_cannotEdit() throws Exception {
        mockMvc.perform(post("/api/video/" + video.getId() + "/segments")
                        .header("Authorization", tokenFor(viewer))
                        .contentType("application/json")
                        .content("[]"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error.code").value("FORBIDDEN_ACTION"));
    }

    @Test
    @DisplayName("Chủ sở hữu sửa được (không bị 403)")
    void owner_canEdit() throws Exception {
        MvcResult r = mockMvc.perform(post("/api/video/" + video.getId() + "/segments")
                        .header("Authorization", tokenFor(owner))
                        .contentType("application/json")
                        .content("[]"))
                .andReturn();
        // 503 = segmentPersistenceService chưa bật trong profile test; quan trọng là
        // KHÔNG phải 403 — nghĩa là đã qua được bước kiểm quyền.
        Assertions.assertNotEquals(403, r.getResponse().getStatus(),
                "Chủ sở hữu không được bị chặn bởi chính bước kiểm quyền");
    }

    // ---------------------------------------------------------------- FR-4: /list

    @Test
    @DisplayName("FR-4: /list của người lạ không chứa video của tôi")
    void listDoesNotLeakOthersVideos() throws Exception {
        String body = mockMvc.perform(get("/api/video/list")
                        .header("Authorization", tokenFor(stranger)))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8);

        Assertions.assertFalse(body.contains("rieng_tu.mp4"),
                "Video của người khác không được xuất hiện trong /list: " + body);
    }

    @Test
    @DisplayName("FR-4: /list của chủ có video của mình")
    void listContainsOwnVideo() throws Exception {
        String body = mockMvc.perform(get("/api/video/list")
                        .header("Authorization", tokenFor(owner)))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8);

        Assertions.assertTrue(body.contains("rieng_tu.mp4"),
                "Chủ phải thấy video của mình: " + body);
    }

    @Test
    @DisplayName("FR-4: ADMIN thấy tất cả")
    void adminSeesAll() throws Exception {
        UserEntity admin = userRepository.saveAndFlush(
                new UserEntity("acc_admin@x.vn", "h", "Admin", "ADMIN"));

        String body = mockMvc.perform(get("/api/video/list")
                        .header("Authorization", tokenFor(admin)))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8);

        Assertions.assertTrue(body.contains("rieng_tu.mp4"), "ADMIN phải thấy video: " + body);
    }

    // ---------------------------------------------------------------- MANAGE

    @Test
    @DisplayName("Chỉ OWNER mới cấp được quyền; VIEWER cấp quyền -> 404/403")
    void onlyOwnerCanGrant() throws Exception {
        int status = mockMvc.perform(put("/api/v1/videos/" + video.getId() + "/access/" + stranger.getId())
                        .header("Authorization", tokenFor(viewer))
                        .contentType("application/json")
                        .content("{\"permission\":\"EDITOR\"}"))
                .andReturn().getResponse().getStatus();

        Assertions.assertTrue(status == 403 || status == 404,
                "VIEWER không được cấp quyền, nhưng nhận status=" + status);
    }

    @Test
    @DisplayName("OWNER cấp quyền EDITOR -> người đó sửa được ngay")
    void ownerGrantsEditor_thenCanEdit() throws Exception {
        mockMvc.perform(put("/api/v1/videos/" + video.getId() + "/access/" + stranger.getId())
                        .header("Authorization", tokenFor(owner))
                        .contentType("application/json")
                        .content("{\"permission\":\"EDITOR\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.permission").value("EDITOR"));

        // Trước khi cấp thì 404; sau khi cấp phải mở được — chứng minh quyền đổi
        // thật trong DB, không chỉ trả lời 200 cho vui.
        mockMvc.perform(get("/api/video/" + video.getId())
                        .header("Authorization", tokenFor(stranger)))
                .andExpect(status().isOk());
    }

    @Test
    @DisplayName("Quyền không hợp lệ -> 400, không phải 500")
    void invalidPermission_gets400() throws Exception {
        mockMvc.perform(put("/api/v1/videos/" + video.getId() + "/access/" + stranger.getId())
                        .header("Authorization", tokenFor(owner))
                        .contentType("application/json")
                        .content("{\"permission\":\"SUPERUSER\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.code").value("INVALID_PERMISSION"));
    }

    // ------------------------------------- F02: route đọc dữ liệu theo {id} phải kiểm quyền

    /**
     * Hai route dưới đây từng TRẢ 200 cho request không có token — chỉ cần đoán id
     * là đọc được segments/transcript của video người khác. Đã tái hiện bằng curl
     * trên Neon thật trước khi vá, nên test này khoá lại đúng lỗ hổng đó.
     *
     * <p><b>Vì sao phải kiểm {@code VIDEO_NOT_FOUND} trong body, không chỉ status:</b>
     * kiểm chứng ngược cho thấy nếu chỉ khẳng định {@code status == 404} thì gỡ dòng
     * {@code require(...)} vẫn XANH — vì video mẫu chưa có transcript nên bản chưa vá
     * cũng trả 404. Phải khẳng định đúng dấu hiệu bị CHẶN QUYỀN.
     */
    @Test
    @DisplayName("/{id}/db-project: guest và người lạ bị chặn quyền (404 VIDEO_NOT_FOUND)")
    void dbProject_requiresView() throws Exception {
        assertBlockedByPermission(get("/api/video/" + video.getId() + "/db-project"), null);
        assertBlockedByPermission(get("/api/video/" + video.getId() + "/db-project"),
                tokenFor(stranger));
    }

    @Test
    @DisplayName("/{id}/transcripts: guest và người lạ bị chặn quyền (404 VIDEO_NOT_FOUND)")
    void transcripts_requiresView() throws Exception {
        assertBlockedByPermission(get("/api/video/" + video.getId() + "/transcripts"), null);
        assertBlockedByPermission(get("/api/video/" + video.getId() + "/transcripts"),
                tokenFor(stranger));
    }

    /**
     * Dấu hiệu duy nhất phân biệt được "bị chặn quyền" với "video chưa có dữ liệu":
     * cả hai đều 404, nhưng bị chặn thì có body {@code error.code=VIDEO_NOT_FOUND},
     * còn thiếu dữ liệu thì body rỗng.
     */
    private void assertBlockedByPermission(
            org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder req,
            String authHeader) throws Exception {
        if (authHeader != null) {
            req = req.header("Authorization", authHeader);
        }
        MvcResult r = mockMvc.perform(req).andReturn();
        String body = r.getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8);

        Assertions.assertEquals(404, r.getResponse().getStatus(),
                "Phải là 404 (AD-2 giấu sự tồn tại), không phải 403. Body: " + body);
        Assertions.assertTrue(body.contains("VIDEO_NOT_FOUND"),
                "404 mà KHÔNG có VIDEO_NOT_FOUND nghĩa là chưa kiểm quyền (rơi vào nhánh "
                        + "'video chưa có dữ liệu'). Body: " + body);
    }

    /**
     * Mặt còn lại: người CÓ quyền không được bị chặn oan.
     *
     * <p><b>Vì sao không chỉ kiểm {@code status != 404}:</b> route dữ liệu còn trả 404
     * khi video KHÔNG CÓ segments/transcript — cùng mã, khác nguyên nhân. Bản đầu của
     * test này khẳng định {@code status != 404} và đỏ ngay ở {@code /transcripts} vì
     * video mẫu không có transcript, không phải vì bị chặn. Nếu chiều ngược lại (vá
     * sai, chặn tất cả) thì test đó lại xanh — vô dụng.
     *
     * <p>Cách phân biệt: bị CHẶN QUYỀN trả body {@code error.code=VIDEO_NOT_FOUND}
     * (AD-2 giấu sự tồn tại); KHÔNG CÓ DỮ LIỆU trả body rỗng. Nên khẳng định đúng
     * thứ cần khẳng định: không được có mã lỗi phân quyền.
     */
    @Test
    @DisplayName("/{id}/db-project + /{id}/transcripts: chủ sở hữu KHÔNG bị chặn quyền")
    void owner_passesAccessCheck_onDataRoutes() throws Exception {
        for (String path : new String[]{"/db-project", "/transcripts"}) {
            assertNotBlocked(get("/api/video/" + video.getId() + path), tokenFor(owner), path);
        }
    }

    /**
     * Người chỉ có VIEW (không có EDIT) vẫn phải đọc được.
     *
     * <p>Thiếu ca này thì đổi {@code require(VIEW)} thành {@code require(EDIT)} vẫn
     * xanh — đã bị kiểm chứng ngược bắt được. Đây đúng là loại lỗi "vá quá tay":
     * chặn cả người có quyền xem hợp lệ.
     */
    @Test
    @DisplayName("/{id}/db-project + /{id}/transcripts: VIEWER (chỉ VIEW) vẫn đọc được")
    void viewerOnly_canReadDataRoutes() throws Exception {
        for (String path : new String[]{"/db-project", "/transcripts"}) {
            assertNotBlocked(get("/api/video/" + video.getId() + path), tokenFor(viewer), path);
        }
    }

    /** Không 403, và nếu 404 thì KHÔNG phải do phân quyền (không có VIDEO_NOT_FOUND). */
    private void assertNotBlocked(
            org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder req,
            String authHeader,
            String path) throws Exception {
        MvcResult r = mockMvc.perform(req.header("Authorization", authHeader)).andReturn();
        int status = r.getResponse().getStatus();
        String body = r.getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8);

        Assertions.assertNotEquals(403, status, "Bị 403 ở " + path + ": " + body);
        Assertions.assertFalse(status == 404 && body.contains("VIDEO_NOT_FOUND"),
                "Bị chặn quyền ở " + path + " (404 VIDEO_NOT_FOUND): " + body);
    }
}

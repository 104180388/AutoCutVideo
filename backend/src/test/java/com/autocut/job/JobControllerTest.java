package com.autocut.job;

import com.autocut.auth.AuthPrincipal;
import com.autocut.entity.UserEntity;
import com.autocut.repository.UserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers;
import org.springframework.web.context.WebApplicationContext;

import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;

import java.util.List;
import java.util.UUID;

/**
 * Kiểm tra tầng HTTP của F09: mã trạng thái và mã lỗi theo AD-2.
 *
 * <p>Quy tắc quan trọng nhất: người không có quyền xem phải nhận <b>404</b> chứ
 * không phải 403, để không lộ job có tồn tại.
 */
@SpringBootTest
@ActiveProfiles("test")
class JobControllerTest {

    @Autowired
    private WebApplicationContext context;

    private MockMvc mvc;

    @Autowired
    private JobRepository jobRepository;

    @Autowired
    private JobService jobService;

    @Autowired
    private UserRepository userRepository;

    /** F02: can don video truoc users — xem chu thich trong setUp(). */
    @Autowired
    private com.autocut.repository.VideoRepository videoRepository;

    @Autowired
    private com.autocut.auth.VideoAccessRepository videoAccessRepository;

    private UserEntity owner;
    private UserEntity stranger;

    @BeforeEach
    void setUp() {
        mvc = MockMvcBuilders.webAppContextSetup(context)
                .apply(SecurityMockMvcConfigurers.springSecurity())
                .build();
        // F02: videos.owner_id -> users, nen phai xoa video truoc users.
        videoAccessRepository.deleteAll();
        videoRepository.deleteAll();
        jobRepository.deleteAll();
        userRepository.deleteAll();
        owner = userRepository.save(new UserEntity("job-ctl-owner@test.local", "x", "Chủ", "INSTRUCTOR"));
        stranger = userRepository.save(new UserEntity("job-ctl-stranger@test.local", "x", "Người lạ", "INSTRUCTOR"));
    }

    private static MockHttpServletRequestBuilder as(MockHttpServletRequestBuilder req, UserEntity user, String role) {
        AuthPrincipal principal = new AuthPrincipal(user.getId(), user.getEmail(), role, false, null);
        var auth = new UsernamePasswordAuthenticationToken(principal, null,
                List.of(new SimpleGrantedAuthority("ROLE_" + role)));
        return req.with(authentication(auth));
    }

    private JobEntity makeJob(UserEntity who) {
        return jobService.enqueue(JobType.CUT, who.getId(), null, "{}", 1);
    }

    @Test
    @DisplayName("Chưa đăng nhập: 401 AUTH_REQUIRED")
    void get_noLogin_returns401() throws Exception {
        mvc.perform(get("/api/v1/jobs/" + UUID.randomUUID()))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error.code").value("AUTH_REQUIRED"));
    }

    @Test
    @DisplayName("Chủ job xem được, trả đủ trường theo hợp đồng")
    void get_owner_returnsJob() throws Exception {
        JobEntity job = makeJob(owner);

        mvc.perform(as(get("/api/v1/jobs/" + job.getId()), owner, "INSTRUCTOR"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(job.getId().toString()))
                .andExpect(jsonPath("$.type").value("CUT"))
                .andExpect(jsonPath("$.status").value("QUEUED"))
                .andExpect(jsonPath("$.progress").value(0))
                .andExpect(jsonPath("$.attempts").value(0))
                .andExpect(jsonPath("$.maxAttempts").value(3));
    }

    @Test
    @DisplayName("Người lạ xem job: 404 chứ không phải 403 — không lộ job có tồn tại")
    void get_stranger_returns404NotForbidden() throws Exception {
        JobEntity job = makeJob(owner);

        mvc.perform(as(get("/api/v1/jobs/" + job.getId()), stranger, "INSTRUCTOR"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error.code").value("JOB_NOT_FOUND"));
    }

    @Test
    @DisplayName("Admin xem được job của người khác")
    void get_admin_returnsAnyJob() throws Exception {
        JobEntity job = makeJob(owner);

        mvc.perform(as(get("/api/v1/jobs/" + job.getId()), stranger, "ADMIN"))
                .andExpect(status().isOk());
    }

    @Test
    @DisplayName("Job không tồn tại: 404 JOB_NOT_FOUND")
    void get_missing_returns404() throws Exception {
        mvc.perform(as(get("/api/v1/jobs/" + UUID.randomUUID()), owner, "INSTRUCTOR"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error.code").value("JOB_NOT_FOUND"));
    }

    @Test
    @DisplayName("Danh sách chỉ trả job của chính mình, không lẫn của người khác")
    void list_onlyOwnJobs() throws Exception {
        makeJob(owner);
        makeJob(stranger);

        mvc.perform(as(get("/api/v1/jobs"), owner, "INSTRUCTOR"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.count").value(1))
                .andExpect(jsonPath("$.jobs[0].type").value("CUT"));
    }

    @Test
    @DisplayName("Huỷ job đang chờ: 200 và trạng thái CANCELLED")
    void cancel_queued_returnsCancelled() throws Exception {
        JobEntity job = makeJob(owner);

        mvc.perform(as(post("/api/v1/jobs/" + job.getId() + "/cancel"), owner, "INSTRUCTOR")
                        .contentType(MediaType.APPLICATION_JSON))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CANCELLED"));
    }

    @Test
    @DisplayName("Huỷ job đã kết thúc: 409 JOB_NOT_CANCELLABLE")
    void cancel_finished_returns409() throws Exception {
        JobEntity job = makeJob(owner);
        jobService.cancel(job.getId(), owner.getId(), false);

        mvc.perform(as(post("/api/v1/jobs/" + job.getId() + "/cancel"), owner, "INSTRUCTOR")
                        .contentType(MediaType.APPLICATION_JSON))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("JOB_NOT_CANCELLABLE"));
    }

    @Test
    @DisplayName("Người lạ huỷ job: 403 FORBIDDEN_ACTION (xem không được là 404, thao tác là 403)")
    void cancel_stranger_returns403() throws Exception {
        JobEntity job = makeJob(owner);

        mvc.perform(as(post("/api/v1/jobs/" + job.getId() + "/cancel"), stranger, "INSTRUCTOR")
                        .contentType(MediaType.APPLICATION_JSON))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error.code").value("FORBIDDEN_ACTION"));
    }

    @Test
    @DisplayName("Thử lại job chưa lỗi: 409 JOB_NOT_RETRYABLE")
    void retry_notFailed_returns409() throws Exception {
        JobEntity job = makeJob(owner);

        mvc.perform(as(post("/api/v1/jobs/" + job.getId() + "/retry"), owner, "INSTRUCTOR")
                        .contentType(MediaType.APPLICATION_JSON))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("JOB_NOT_RETRYABLE"));
    }
}

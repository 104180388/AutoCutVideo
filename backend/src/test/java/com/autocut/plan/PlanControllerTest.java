package com.autocut.plan;

import com.autocut.auth.AuthPrincipal;
import com.autocut.entity.UserEntity;
import com.autocut.repository.UserRepository;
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
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * F02b — endpoint hạn mức phải trả lời được cho khách CHƯA ĐĂNG NHẬP.
 *
 * <p>Đây là điểm quan trọng nhất của "phân hạng cho cả người dùng không đăng
 * nhập": nếu endpoint này 401 thì frontend không biết hạn mức của guest, và mọi
 * chỗ kiểm quyền phía client phải đoán — đoán sai thành lỗ hổng.
 */
@SpringBootTest
class PlanControllerTest {

    @Autowired
    private WebApplicationContext context;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private PlanRepository planRepository;

    @Autowired
    private PlanService planService;

    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        mockMvc = MockMvcBuilders.webAppContextSetup(context)
                .apply(SecurityMockMvcConfigurers.springSecurity())
                .build();
        userRepository.deleteAll();
    }

    @Test
    @DisplayName("Không có token: trả 200 với gói GUEST, không phải 401")
    void guest_gets200WithGuestPlan() throws Exception {
        MvcResult r = mockMvc.perform(get("/api/v1/plans/current"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value("GUEST"))
                .andExpect(jsonPath("$.is_guest").value(true))
                .andExpect(jsonPath("$.rank").value(0))
                .andExpect(jsonPath("$.watermark").value(true))
                .andExpect(jsonPath("$.allow_ai_analyze").value(true))
                // Guest KHÔNG được xuất bản. Đây là hạn mức thật sự có hiệu lực, đọc
                // từ bảng plans — kiểm qua endpoint chứ không chỉ qua enum, vì giá
                // trị cuối cùng người dùng thấy là cái endpoint trả.
                .andExpect(jsonPath("$.allow_export").value(false))
                .andReturn();

        String body = r.getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
        Assertions.assertTrue(body.contains("Khách chưa đăng nhập"),
                "Phải trả tên gói đọc từ bảng plans, body thật: " + body);
        // Jackson pretty-print chèn khoảng trắng quanh dấu hai chấm, nên so bằng
        // regex chứ không so chuỗi cứng — nếu không test đỏ vì định dạng, không
        // phải vì logic.
        Assertions.assertTrue(body.matches("(?s).*\"allow_export\"\\s*:\\s*false.*"),
                "Guest phải bị chặn xuất bản, body thật: " + body);
    }

    @Test
    @DisplayName("Hạn mức đọc từ bảng plans: sửa DB thì endpoint đổi ngay, không cần build lại")
    void endpoint_readsLiveFromPlansTable() throws Exception {
        // Đổi hạn mức của GUEST trong DB xuống mức khác, gọi lại endpoint.
        // Nếu service đang dùng hằng số trong enum thay vì đọc bảng plans thì
        // test này xanh giả — nên phải sửa thật rồi kiểm giá trị thật.
        PlanEntity guest = planRepository.findById("GUEST").orElseThrow();
        Integer aiCu = guest.getAiMinutesPerMonth();
        try {
            javax.sql.DataSource ds = context.getBean(javax.sql.DataSource.class);
            try (java.sql.Connection c = ds.getConnection();
                 java.sql.Statement s = c.createStatement()) {
                s.executeUpdate("UPDATE plans SET ai_minutes_per_month = 7 WHERE code = 'GUEST'");
            }

            mockMvc.perform(get("/api/v1/plans/current"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.ai_minutes_per_month").value(7));
        } finally {
            try (java.sql.Connection c = context.getBean(javax.sql.DataSource.class).getConnection();
                 java.sql.Statement s = c.createStatement()) {
                s.executeUpdate("UPDATE plans SET ai_minutes_per_month = " + aiCu + " WHERE code = 'GUEST'");
            }
        }
    }

    @Test
    @DisplayName("Không lộ thông tin riêng tư trong phản hồi cho guest")
    void guest_responseHasNoPrivateFields() throws Exception {
        String body = mockMvc.perform(get("/api/v1/plans/current"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8);

        Assertions.assertFalse(body.contains("email"), "Không được trả email: " + body);
        Assertions.assertFalse(body.contains("password"), "Không được trả gì về mật khẩu: " + body);
    }

    @Test
    @DisplayName("FREE trong bảng thật phải có watermark, PRO thì không")
    void realPlansTable_freeHasWatermark_proDoesNot() {
        // Test qua endpoint USER THẬT đọc từ bảng plans, không dùng mock. Đây là
        // thứ bắt được việc seed sai trong migration — mock không bắt được.
        UserEntity u = userRepository.saveAndFlush(
                new UserEntity("wm_free@x.vn", "h", "F", "INSTRUCTOR"));

        // Chưa có token thì không kiểm được FREE qua endpoint, nên kiểm qua service
        // với principal thật — nhưng vẫn đọc bảng plans thật, không mock.
        com.autocut.auth.AuthPrincipal p =
                new com.autocut.auth.AuthPrincipal(u.getId(), u.getEmail(), "INSTRUCTOR", false, "jti");

        Assertions.assertEquals(PlanCode.FREE, planService.planOf(p));
        Assertions.assertTrue(planService.requiresWatermark(p),
                "FREE phải có watermark theo seed trong migration");

        u.setPlanCode("PRO");
        userRepository.saveAndFlush(u);
        Assertions.assertFalse(planService.requiresWatermark(p),
                "PRO không được chèn watermark theo seed trong migration");
    }

    @Test
    @DisplayName("Bảng plans có đủ 5 gói sau migration")
    void plansTable_hasFiveRows() {
        long actual = planRepository.count();
        Assertions.assertEquals(5, actual,
                "Migration phải seed đủ GUEST/FREE/PRO/TEAM/ENTERPRISE, đang có " + actual);
    }

    @Test
    @DisplayName("Gói của user lấy từ DB: đổi plan_code thì đổi theo")
    void userPlan_readFromDatabase() {
        UserEntity u = userRepository.saveAndFlush(
                new UserEntity("plan_u@x.vn", "h", "U", "INSTRUCTOR"));
        Assertions.assertEquals("FREE", u.getPlanCode(), "User mới phải mặc định FREE");

        u.setPlanCode("PRO");
        userRepository.saveAndFlush(u);

        AuthPrincipal p = new AuthPrincipal(u.getId(), u.getEmail(), "INSTRUCTOR", false, "jti");
        Assertions.assertEquals(PlanCode.PRO, planService.planOf(p));
        Assertions.assertFalse(planService.requiresWatermark(p), "PRO không phải chèn logo");
    }
}

package com.autocut.controller;

import com.autocut.entity.ProviderSecretEntity;
import com.autocut.entity.UserEntity;
import com.autocut.repository.ProviderSecretRepository;
import com.autocut.repository.UserRepository;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

import java.util.UUID;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
class AdminManagementIntegrationTest {

    @Autowired
    private WebApplicationContext context;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private ProviderSecretRepository providerSecretRepository;

    @Autowired
    private PasswordEncoder passwordEncoder;

    private final ObjectMapper objectMapper = new ObjectMapper();
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        mvc = MockMvcBuilders.webAppContextSetup(context)
                .apply(SecurityMockMvcConfigurers.springSecurity())
                .build();
        providerSecretRepository.deleteAll();
    }

    private UserEntity createUser(String email, String role, String rawPassword) {
        UserEntity user = new UserEntity(email, passwordEncoder.encode(rawPassword), email, role);
        user.setIsActive(true);
        user.setMustChangePassword(false);
        return userRepository.save(user);
    }

    private String loginAs(String email, String rawPassword) throws Exception {
        MvcResult result = mvc.perform(post("/api/v1/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"" + email + "\",\"password\":\"" + rawPassword + "\"}"))
                .andExpect(status().isOk())
                .andReturn();
        return objectMapper.readTree(result.getResponse().getContentAsString()).get("access_token").asText();
    }

    @Test
    @DisplayName("Endpoint /api/v1/admin/** chan 401 khi chua dang nhap va 403 voi INSTRUCTOR")
    void adminEndpointsRequireAdminRole() throws Exception {
        mvc.perform(get("/api/v1/admin/users"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error.code").value("AUTH_REQUIRED"));

        mvc.perform(get("/api/v1/admin/ai-keys"))
                .andExpect(status().isUnauthorized());

        String instructorEmail = "inst_" + UUID.randomUUID() + "@autocut.ai";
        createUser(instructorEmail, "INSTRUCTOR", "MatKhau123");
        String instToken = loginAs(instructorEmail, "MatKhau123");

        mvc.perform(get("/api/v1/admin/users")
                        .header("Authorization", "Bearer " + instToken))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error.code").value("ACCESS_DENIED"));

        mvc.perform(put("/api/v1/admin/ai-keys/gemini")
                        .header("Authorization", "Bearer " + instToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"apiKey\":\"AIzaFake123456\"}"))
                .andExpect(status().isForbidden());
    }

    @Test
    @DisplayName("Admin xem danh sach user khong lo password va doi role hop le; chan tu ha quyen/admin cuoi")
    void adminUserListAndRoleUpdateWithSafetyGuards() throws Exception {
        userRepository.deleteAll();
        String adminEmail = "admin_" + UUID.randomUUID() + "@autocut.ai";
        String targetEmail = "user_" + UUID.randomUUID() + "@autocut.ai";
        UserEntity admin = createUser(adminEmail, "ADMIN", "AdminPass123");
        UserEntity member = createUser(targetEmail, "MEMBER", "UserPass123");
        String adminToken = loginAs(adminEmail, "AdminPass123");

        MvcResult listRes = mvc.perform(get("/api/v1/admin/users")
                        .header("Authorization", "Bearer " + adminToken))
                .andExpect(status().isOk())
                .andReturn();
        String rawListJson = listRes.getResponse().getContentAsString();
        Assertions.assertFalse(rawListJson.contains("password_hash"));
        Assertions.assertFalse(rawListJson.contains("passwordHash"));

        JsonNode usersArr = objectMapper.readTree(rawListJson).get("users");
        Assertions.assertTrue(usersArr.isArray() && usersArr.size() >= 2);

        // Chỉnh role user thường từ MEMBER -> EDITOR
        mvc.perform(patch("/api/v1/admin/users/" + member.getId() + "/role")
                        .header("Authorization", "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"role\":\"EDITOR\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.user.role").value("EDITOR"));

        UserEntity reloaded = userRepository.findById(member.getId()).orElseThrow();
        Assertions.assertEquals("EDITOR", reloaded.getRole());

        // Chặn role lạ
        mvc.perform(patch("/api/v1/admin/users/" + member.getId() + "/role")
                        .header("Authorization", "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"role\":\"ROOT_GOD\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.code").value("INVALID_ROLE"));

        // Chặn hạ quyền admin cuối cùng / tự hạ quyền bản thân
        mvc.perform(patch("/api/v1/admin/users/" + admin.getId() + "/role")
                        .header("Authorization", "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"role\":\"VIEWER\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.code").value("CANNOT_DEMOTE_LAST_ADMIN"));
    }

    @Test
    @DisplayName("Admin dan API key AI qua web duoc ma hoa DB, chi tra keyHint che va xoa quay ve env")
    void adminAiKeysSaveMaskAndDeleteFlow() throws Exception {
        String adminEmail = "admin_ai_" + UUID.randomUUID() + "@autocut.ai";
        createUser(adminEmail, "ADMIN", "AdminPass123");
        String adminToken = loginAs(adminEmail, "AdminPass123");

        String secretKey = "AIzaSyWebPastedKey987654WXYZ";
        mvc.perform(put("/api/v1/admin/ai-keys/gemini")
                        .header("Authorization", "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"apiKey\":\"" + secretKey + "\",\"defaultModel\":\"gemini-2.5-flash\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.provider.provider").value("gemini"))
                .andExpect(jsonPath("$.provider.source").value("DATABASE"))
                .andExpect(jsonPath("$.provider.keyHint").value("AIza\u2026WXYZ"))
                .andExpect(jsonPath("$.provider.defaultModel").value("gemini-2.5-flash"));

        ProviderSecretEntity stored = providerSecretRepository
                .findByProviderAndSecretName("gemini", "api_key")
                .orElseThrow();
        Assertions.assertFalse(stored.getEncryptedValue().contains(secretKey));

        MvcResult listRes = mvc.perform(get("/api/v1/admin/ai-keys")
                        .header("Authorization", "Bearer " + adminToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.canPersistToDb").value(true))
                .andReturn();
        Assertions.assertFalse(listRes.getResponse().getContentAsString().contains(secretKey));

        mvc.perform(delete("/api/v1/admin/ai-keys/gemini")
                        .header("Authorization", "Bearer " + adminToken))
                .andExpect(status().isOk());
        Assertions.assertTrue(providerSecretRepository.findByProviderAndSecretName("gemini", "api_key").isEmpty());
    }

    @Test
    @DisplayName("AI chat backend yeu cau JWT va cung cap danh sach provider da dang nhap")
    void aiChatAndProvidersEndpointsRequireAuth() throws Exception {
        mvc.perform(get("/api/v1/ai/providers"))
                .andExpect(status().isUnauthorized());

        mvc.perform(post("/api/v1/ai/chat")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"messages\":[{\"role\":\"user\",\"content\":\"Xin chao\"}],\"model\":\"groq\"}"))
                .andExpect(status().isUnauthorized());

        String instEmail = "chat_" + UUID.randomUUID() + "@autocut.ai";
        createUser(instEmail, "INSTRUCTOR", "UserPass123");
        String token = loginAs(instEmail, "UserPass123");

        mvc.perform(get("/api/v1/ai/providers")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.providers").isArray());
    }
}

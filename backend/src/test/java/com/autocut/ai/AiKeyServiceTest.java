package com.autocut.ai;

import com.autocut.auth.AuthException;
import com.autocut.entity.ProviderSecretEntity;
import com.autocut.repository.ProviderSecretRepository;
import com.autocut.secret.SecretStore;
import com.autocut.service.ConfigService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mockito;
import org.springframework.mock.env.MockEnvironment;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

class AiKeyServiceTest {

    @TempDir
    Path tmpDir;

    private Map<String, ProviderSecretEntity> inMemoryStore;
    private ProviderSecretRepository secretRepository;
    private ConfigService configService;

    @BeforeEach
    void setUp() {
        inMemoryStore = new HashMap<>();
        secretRepository = Mockito.mock(ProviderSecretRepository.class);

        Mockito.when(secretRepository.findByProviderAndSecretName(Mockito.anyString(), Mockito.anyString()))
                .thenAnswer(inv -> Optional.ofNullable(inMemoryStore.get(inv.getArgument(0) + ":" + inv.getArgument(1))));
        Mockito.when(secretRepository.findAllBySecretName(Mockito.anyString()))
                .thenAnswer(inv -> {
                    String sName = inv.getArgument(0);
                    return inMemoryStore.entrySet().stream()
                            .filter(e -> e.getKey().endsWith(":" + sName))
                            .map(Map.Entry::getValue)
                            .toList();
                });
        Mockito.when(secretRepository.save(Mockito.any(ProviderSecretEntity.class)))
                .thenAnswer(inv -> {
                    ProviderSecretEntity entity = inv.getArgument(0);
                    inMemoryStore.put(entity.getProvider() + ":" + entity.getSecretName(), entity);
                    return entity;
                });
        Mockito.doAnswer(inv -> {
            ProviderSecretEntity entity = inv.getArgument(0);
            inMemoryStore.remove(entity.getProvider() + ":" + entity.getSecretName());
            return null;
        }).when(secretRepository).delete(Mockito.any(ProviderSecretEntity.class));

        configService = Mockito.mock(ConfigService.class);
        Mockito.when(configService.getEnv(Mockito.anyString(), Mockito.any())).thenReturn(null);
        Mockito.when(configService.getEnv(Mockito.eq("STORAGE_CACHE_DIR"), Mockito.any()))
                .thenReturn(tmpDir.toString());
        String b64Key = Base64.getEncoder().encodeToString("0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.UTF_8));
        Mockito.when(configService.getEnv(Mockito.eq("AUTOCUT_MASTER_KEY"), Mockito.any()))
                .thenReturn(b64Key);
    }

    private AiKeyService createService(boolean devProfile) {
        MockEnvironment env = new MockEnvironment();
        env.setActiveProfiles(devProfile ? "test" : "prod");
        SecretStore store = new SecretStore(secretRepository, configService, env, new ObjectMapper());
        return new AiKeyService(store, configService);
    }

    @Test
    void resolve_prefersDatabaseOverEnv_andDeletesBackToEnv() {
        Mockito.when(configService.getEnv(Mockito.eq("GEMINI_API_KEY"), Mockito.any()))
                .thenReturn("AIzaEnvFallbackKey1234");
        AiKeyService service = createService(true);

        Assertions.assertEquals("AIzaEnvFallbackKey1234", service.resolveKey("gemini").orElseThrow());

        AiKeyService.AiProviderStatus saved = service.saveKey("gemini", "AIzaDbKey999988887777", "gemini-2.5-flash", 1L);
        Assertions.assertEquals("DATABASE", saved.source());
        Assertions.assertEquals("AIza\u20267777", saved.keyHint());
        Assertions.assertEquals("AIzaDbKey999988887777", service.resolveKey("gemini").orElseThrow());

        service.deleteKey("gemini");
        Assertions.assertEquals("AIzaEnvFallbackKey1234", service.resolveKey("gemini").orElseThrow());
    }

    @Test
    void unsupportedProvider_throwsBadRequest() {
        AiKeyService service = createService(true);
        AuthException ex = Assertions.assertThrows(AuthException.class,
                () -> service.saveKey("cohere", "secret-123456", null, 1L));
        Assertions.assertEquals("PROVIDER_NOT_SUPPORTED", ex.getCode());
    }

    @Test
    void missingMasterKeyInProd_throwsMasterKeyMissing() {
        Mockito.when(configService.getEnv(Mockito.eq("AUTOCUT_MASTER_KEY"), Mockito.any())).thenReturn(null);
        AiKeyService service = createService(false);

        AuthException ex = Assertions.assertThrows(AuthException.class,
                () -> service.saveKey("openai", "sk-proj-abcdef123456", null, 1L));
        Assertions.assertEquals("MASTER_KEY_MISSING", ex.getCode());
    }

    @Test
    void maskedList_neverExposesRawKeys_andCoversAll4Providers() {
        Mockito.when(configService.getEnv(Mockito.eq("OPENAI_API_KEY"), Mockito.any()))
                .thenReturn("sk-proj-openaisecret9876");
        AiKeyService service = createService(true);
        service.saveKey("groq", "gsk_super_secret_groq_key", null, 1L);

        List<AiKeyService.AiProviderStatus> statuses = service.listProviderStatuses();
        Assertions.assertEquals(4, statuses.size());

        AiKeyService.AiProviderStatus groq = statuses.stream().filter(s -> "groq".equals(s.provider())).findFirst().orElseThrow();
        Assertions.assertEquals("DATABASE", groq.source());
        Assertions.assertEquals("gsk_\u2026_key", groq.keyHint());
        Assertions.assertFalse(groq.keyHint().contains("super_secret"));

        AiKeyService.AiProviderStatus openai = statuses.stream().filter(s -> "openai".equals(s.provider())).findFirst().orElseThrow();
        Assertions.assertEquals("ENV", openai.source());
        Assertions.assertEquals("sk-p\u20269876", openai.keyHint());

        AiKeyService.AiProviderStatus claude = statuses.stream().filter(s -> "anthropic".equals(s.provider())).findFirst().orElseThrow();
        Assertions.assertEquals("NONE", claude.source());
        Assertions.assertEquals("", claude.keyHint());
    }

    @Test
    void geminiTestAndChat_sendKeyViaHeaderNeverQueryParam() {
        record CapturedRequest(String method, String url, Map<String, String> headers) {}
        List<CapturedRequest> captured = new java.util.ArrayList<>();
        AiHttpClient spyHttp = (method, url, headers, body) -> {
            String respBody = "GET".equals(method)
                    ? "{\"models\":[]}"
                    : "{\"candidates\":[{\"content\":{\"parts\":[{\"text\":\"Xin chào\"}]}}]}";
            captured.add(new CapturedRequest(
                    method,
                    url,
                    headers != null ? new java.util.LinkedHashMap<>(headers) : Map.of()
            ));
            return new AiHttpClient.ResponseData(200, respBody);
        };

        MockEnvironment env = new MockEnvironment();
        env.setActiveProfiles("test");
        SecretStore store = new SecretStore(secretRepository, configService, env, new ObjectMapper());
        AiKeyService service = new AiKeyService(store, configService, spyHttp);

        String secret = "AIzaHeaderSecret999888";
        AiKeyService.KeyTestResult testRes = service.testKey("gemini", secret);
        Assertions.assertTrue(testRes.ok());

        service.saveKey("gemini", secret, "gemini-2.5-flash", 1L);
        AiChatService chatService = new AiChatService(service, spyHttp);
        AiChatService.ChatResult chatRes = chatService.chat(
                "gemini",
                List.of(Map.of("role", "user", "content", "Tóm tắt")),
                Map.of("videoTitle", "demo.mp4")
        );
        Assertions.assertEquals("Xin chào", chatRes.reply());
        Assertions.assertEquals(2, captured.size());

        for (CapturedRequest req : captured) {
            Assertions.assertFalse(req.url().contains("key="), "Gemini API key không được nằm trong URL query param: " + req.url());
            Assertions.assertFalse(req.url().contains(secret), "Gemini secret không được lộ trong URL: " + req.url());
            Assertions.assertEquals(secret, req.headers().get("x-goog-api-key"));
        }
    }
}

package com.autocut.ai;

import com.autocut.auth.AuthException;
import com.autocut.entity.ProviderSecretEntity;
import com.autocut.secret.SecretCipher;
import com.autocut.secret.SecretStore;
import com.autocut.service.ConfigService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Quản lý khóa API của 4 nhà cung cấp AI: ưu tiên khóa mã hóa trong DB, fallback biến môi trường .env.
 */
@Service
public class AiKeyService {

    public static final String SECRET_NAME_API_KEY = "api_key";
    private static final Set<String> PLACEHOLDER_VALUES = Set.of(
            "your_llm_api_key_here",
            "your_whisper_api_key_here"
    );

    public record ProviderSpec(
            String provider,
            String displayName,
            String defaultModel,
            List<String> envKeys,
            String testEndpoint
    ) {
    }

    public record AiProviderStatus(
            String provider,
            String displayName,
            String source,
            String keyHint,
            String defaultModel,
            Boolean lastTestOk,
            Instant lastTestedAt,
            boolean configured
    ) {
    }

    public record KeyTestResult(
            boolean ok,
            String provider,
            String message,
            Instant testedAt
    ) {
    }

    private static final List<ProviderSpec> PROVIDERS = List.of(
            new ProviderSpec(
                    "groq",
                    "Groq (Llama & Whisper STT)",
                    "openai/gpt-oss-120b",
                    List.of("GROQ_API_KEY", "WHISPER_API_KEY"),
                    "https://api.groq.com/openai/v1/models"
            ),
            new ProviderSpec(
                    "gemini",
                    "Google Gemini",
                    "gemini-2.5-flash",
                    List.of("GEMINI_API_KEY", "LLM_API_KEY"),
                    "https://generativelanguage.googleapis.com/v1beta/models"
            ),
            new ProviderSpec(
                    "openai",
                    "OpenAI ChatGPT",
                    "gpt-4o-mini",
                    List.of("OPENAI_API_KEY"),
                    "https://api.openai.com/v1/models"
            ),
            new ProviderSpec(
                    "anthropic",
                    "Anthropic Claude",
                    "claude-3-5-sonnet-20241022",
                    List.of("ANTHROPIC_API_KEY", "CLAUDE_API_KEY"),
                    "https://api.anthropic.com/v1/models"
            )
    );

    private static final Map<String, ProviderSpec> PROVIDER_MAP = buildProviderMap();

    private static Map<String, ProviderSpec> buildProviderMap() {
        Map<String, ProviderSpec> map = new LinkedHashMap<>();
        for (ProviderSpec spec : PROVIDERS) {
            map.put(spec.provider(), spec);
        }
        return Map.copyOf(map);
    }

    private final SecretStore secretStore;
    private final ConfigService configService;
    private final AiHttpClient httpClient;

    @Autowired
    public AiKeyService(SecretStore secretStore, ConfigService configService) {
        this(secretStore, configService, AiHttpClient.defaultClient());
    }

    AiKeyService(SecretStore secretStore, ConfigService configService, AiHttpClient httpClient) {
        this.secretStore = secretStore;
        this.configService = configService;
        this.httpClient = httpClient;
    }

    public static String normalizeProvider(String rawProvider) {
        String normalized = rawProvider == null ? "" : rawProvider.trim().toLowerCase(Locale.ROOT);
        if ("chatgpt".equals(normalized)) {
            return "openai";
        }
        if ("claude".equals(normalized)) {
            return "anthropic";
        }
        if (!PROVIDER_MAP.containsKey(normalized)) {
            throw new AuthException(
                    HttpStatus.BAD_REQUEST,
                    "PROVIDER_NOT_SUPPORTED",
                    "Nhà cung cấp AI không được hỗ trợ: " + rawProvider
            );
        }
        return normalized;
    }

    public ProviderSpec getSpec(String provider) {
        return PROVIDER_MAP.get(normalizeProvider(provider));
    }

    public boolean canPersistToDatabase() {
        return secretStore.canPersist();
    }

    public Optional<String> resolveKey(String rawProvider) {
        String provider = normalizeProvider(rawProvider);
        Optional<String> fromDb = secretStore.get(provider, SECRET_NAME_API_KEY);
        if (fromDb.isPresent() && !fromDb.get().isBlank()) {
            return fromDb;
        }
        return resolveEnvKey(PROVIDER_MAP.get(provider));
    }

    public String resolveModel(String rawProvider) {
        String provider = normalizeProvider(rawProvider);
        ProviderSpec spec = PROVIDER_MAP.get(provider);
        Optional<ProviderSecretEntity> entityOpt = secretStore.findEntity(provider, SECRET_NAME_API_KEY);
        if (entityOpt.isPresent()) {
            Object model = secretStore.parseMetadata(entityOpt.get()).get("defaultModel");
            if (model != null && !String.valueOf(model).isBlank()) {
                return String.valueOf(model).trim();
            }
        }
        return spec.defaultModel();
    }

    public List<AiProviderStatus> listProviderStatuses() {
        Map<String, ProviderSecretEntity> dbByProvider = new LinkedHashMap<>();
        for (ProviderSecretEntity entity : secretStore.listBySecretName(SECRET_NAME_API_KEY)) {
            dbByProvider.put(entity.getProvider(), entity);
        }

        List<AiProviderStatus> result = new ArrayList<>();
        for (ProviderSpec spec : PROVIDERS) {
            ProviderSecretEntity entity = dbByProvider.get(spec.provider());
            if (entity != null) {
                Map<String, Object> meta = secretStore.parseMetadata(entity);
                Object customModel = meta.get("defaultModel");
                String model = customModel != null && !String.valueOf(customModel).isBlank()
                        ? String.valueOf(customModel).trim()
                        : spec.defaultModel();
                result.add(new AiProviderStatus(
                        spec.provider(),
                        spec.displayName(),
                        "DATABASE",
                        entity.getKeyHint(),
                        model,
                        entity.getLastTestOk(),
                        entity.getLastTestedAt(),
                        true
                ));
                continue;
            }

            Optional<String> envKey = resolveEnvKey(spec);
            if (envKey.isPresent()) {
                result.add(new AiProviderStatus(
                        spec.provider(),
                        spec.displayName(),
                        "ENV",
                        SecretCipher.maskKey(envKey.get()),
                        spec.defaultModel(),
                        null,
                        null,
                        true
                ));
            } else {
                result.add(new AiProviderStatus(
                        spec.provider(),
                        spec.displayName(),
                        "NONE",
                        "",
                        spec.defaultModel(),
                        null,
                        null,
                        false
                ));
            }
        }
        return result;
    }

    public AiProviderStatus saveKey(String rawProvider, String rawApiKey, String defaultModel, Long actorId) {
        String provider = normalizeProvider(rawProvider);
        ProviderSpec spec = PROVIDER_MAP.get(provider);

        String trimmedModel = defaultModel != null && !defaultModel.isBlank()
                ? defaultModel.trim()
                : spec.defaultModel();
        Map<String, Object> metadata = Map.of("defaultModel", trimmedModel);

        ProviderSecretEntity saved = secretStore.put(provider, SECRET_NAME_API_KEY, rawApiKey, metadata, actorId);
        return new AiProviderStatus(
                spec.provider(),
                spec.displayName(),
                "DATABASE",
                saved.getKeyHint(),
                trimmedModel,
                saved.getLastTestOk(),
                saved.getLastTestedAt(),
                true
        );
    }

    public boolean deleteKey(String rawProvider) {
        String provider = normalizeProvider(rawProvider);
        return secretStore.delete(provider, SECRET_NAME_API_KEY);
    }

    public KeyTestResult testKey(String rawProvider, String candidateKey) {
        String provider = normalizeProvider(rawProvider);
        ProviderSpec spec = PROVIDER_MAP.get(provider);

        boolean testingCandidate = candidateKey != null && !candidateKey.isBlank();
        String keyToTest = testingCandidate
                ? candidateKey.trim()
                : resolveKey(provider).orElse("");

        if (keyToTest.isEmpty()) {
            throw new AuthException(
                    HttpStatus.BAD_REQUEST,
                    "PROVIDER_NOT_CONFIGURED",
                    "Chưa cấu hình API key cho " + spec.displayName() + "."
            );
        }

        Instant now = Instant.now();
        boolean ok = false;
        String message;

        try {
            Map<String, String> headers = new LinkedHashMap<>();
            String targetUrl = spec.testEndpoint();
            switch (provider) {
                case "gemini" -> targetUrl = spec.testEndpoint() + "?key=" + keyToTest;
                case "anthropic" -> {
                    headers.put("x-api-key", keyToTest);
                    headers.put("anthropic-version", "2023-06-01");
                }
                default -> headers.put("Authorization", "Bearer " + keyToTest);
            }

            AiHttpClient.ResponseData response = httpClient.execute("GET", targetUrl, headers, null);
            int status = response.statusCode();
            if (status >= 200 && status < 300) {
                ok = true;
                message = "Kết nối thành công tới " + spec.displayName() + ".";
            } else if (status == 401 || status == 403) {
                message = "API key bị từ chối (" + status + "). Vui lòng kiểm tra lại khóa.";
            } else if (status == 429) {
                ok = true;
                message = "API key hợp lệ nhưng hiện đang giới hạn tần suất / hết hạn mức (HTTP 429).";
            } else {
                String safeBody = SecretCipher.scrubSecret(response.body(), keyToTest);
                String excerpt = safeBody != null && safeBody.length() > 120 ? safeBody.substring(0, 120) : safeBody;
                message = spec.displayName() + " trả về HTTP " + status + (excerpt != null && !excerpt.isBlank() ? ": " + excerpt : "");
            }
        } catch (Exception ex) {
            String safeErr = SecretCipher.scrubSecret(ex.getMessage(), keyToTest);
            message = "Không thể kết nối tới " + spec.displayName() + ": " + (safeErr != null ? safeErr : "Lỗi mạng");
        }

        if (!testingCandidate) {
            secretStore.recordTestOutcome(provider, SECRET_NAME_API_KEY, ok);
        }
        return new KeyTestResult(ok, provider, message, now);
    }

    /** Chuyền khóa AI đã cấu hình vào môi trường tiến trình con Python (F07 FR-6). */
    public void applyToPythonEnvironment(Map<String, String> env) {
        if (env == null) {
            return;
        }
        env.put("AUTOCUT_USE_PROCESS_AI_KEYS", "true");
        resolveKey("gemini").ifPresent(key -> env.put("GEMINI_API_KEY", key));
        resolveKey("groq").ifPresent(key -> {
            env.put("WHISPER_API_KEY", key);
            env.put("GROQ_API_KEY", key);
        });
    }

    private Optional<String> resolveEnvKey(ProviderSpec spec) {
        if (configService == null || spec == null) {
            return Optional.empty();
        }
        for (String envName : spec.envKeys()) {
            String val = configService.getEnv(envName, null);
            if (val != null) {
                String trimmed = val.trim();
                if (!trimmed.isEmpty() && !PLACEHOLDER_VALUES.contains(trimmed)) {
                    return Optional.of(trimmed);
                }
            }
        }
        return Optional.empty();
    }
}

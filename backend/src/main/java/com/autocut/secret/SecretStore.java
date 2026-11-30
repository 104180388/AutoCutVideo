package com.autocut.secret;

import com.autocut.auth.AuthException;
import com.autocut.config.WebConfig;
import com.autocut.entity.ProviderSecretEntity;
import com.autocut.repository.ProviderSecretRepository;
import com.autocut.service.ConfigService;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Instant;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Kho lưu trữ bí mật dùng chung: mã hóa AES-256-GCM và cache tối đa 5 phút trong RAM.
 */
@Service
public class SecretStore {

    private static final Logger log = LoggerFactory.getLogger(SecretStore.class);
    private static final String MASTER_KEY_ENV = "AUTOCUT_MASTER_KEY";
    private static final long CACHE_TTL_MS = 5L * 60L * 1000L;

    private record CachedSecret(String plaintext, long expiresAtMs) {
        boolean isExpired() {
            return System.currentTimeMillis() >= expiresAtMs;
        }
    }

    private final ProviderSecretRepository repository;
    private final ConfigService configService;
    private final Environment environment;
    private final ObjectMapper objectMapper;
    private final ConcurrentHashMap<String, CachedSecret> cache = new ConcurrentHashMap<>();
    private final Object masterKeyLock = new Object();

    @Autowired
    public SecretStore(
            ProviderSecretRepository repository,
            ConfigService configService,
            Environment environment) {
        this(repository, configService, environment, new ObjectMapper());
    }

    public SecretStore(
            ProviderSecretRepository repository,
            ConfigService configService,
            Environment environment,
            ObjectMapper objectMapper) {
        this.repository = repository;
        this.configService = configService;
        this.environment = environment;
        this.objectMapper = objectMapper != null ? objectMapper : new ObjectMapper();
    }

    public boolean canPersist() {
        try {
            resolveCipher(false);
            return true;
        } catch (AuthException e) {
            return WebConfig.isDevLike(environment != null ? environment.getActiveProfiles() : null);
        }
    }

    public Optional<String> get(String provider, String secretName) {
        String key = cacheKey(provider, secretName);
        CachedSecret cached = cache.get(key);
        if (cached != null && !cached.isExpired()) {
            return Optional.of(cached.plaintext());
        }
        if (cached != null) {
            cache.remove(key);
        }

        Optional<ProviderSecretEntity> entityOpt = repository.findByProviderAndSecretName(provider, secretName);
        if (entityOpt.isEmpty()) {
            return Optional.empty();
        }

        try {
            SecretCipher cipher = resolveCipher(false);
            String decrypted = cipher.decrypt(entityOpt.get().getEncryptedValue());
            cache.put(key, new CachedSecret(decrypted, System.currentTimeMillis() + CACHE_TTL_MS));
            return Optional.of(decrypted);
        } catch (AuthException ex) {
            log.warn("Không thể giải mã secret cho provider '{}' ({}): {}", provider, ex.getCode(), ex.getMessage());
            return Optional.empty();
        }
    }

    public List<ProviderSecretEntity> listBySecretName(String secretName) {
        return repository.findAllBySecretName(secretName);
    }

    public Optional<ProviderSecretEntity> findEntity(String provider, String secretName) {
        return repository.findByProviderAndSecretName(provider, secretName);
    }

    @Transactional
    public ProviderSecretEntity put(
            String provider,
            String secretName,
            String plainValue,
            Map<String, Object> metadata,
            Long actorId) {

        String trimmed = plainValue == null ? "" : plainValue.trim();
        if (trimmed.isEmpty()) {
            throw new AuthException(HttpStatus.BAD_REQUEST, "INVALID_SECRET", "Khóa API không được để trống.");
        }

        SecretCipher cipher = resolveCipher(true);
        String encrypted = cipher.encrypt(trimmed);
        String hint = SecretCipher.maskKey(trimmed);
        String metadataJson = serializeMetadata(metadata);

        Instant now = Instant.now();
        ProviderSecretEntity entity = repository.findByProviderAndSecretName(provider, secretName)
                .orElseGet(() -> {
                    ProviderSecretEntity created = new ProviderSecretEntity();
                    created.setProvider(provider);
                    created.setSecretName(secretName);
                    created.setCreatedBy(actorId);
                    created.setCreatedAt(now);
                    return created;
                });

        entity.setEncryptedValue(encrypted);
        entity.setKeyHint(hint);
        entity.setMetadataJson(metadataJson);
        entity.setUpdatedBy(actorId);
        entity.setUpdatedAt(now);

        ProviderSecretEntity saved = repository.save(entity);
        cache.put(cacheKey(provider, secretName), new CachedSecret(trimmed, System.currentTimeMillis() + CACHE_TTL_MS));
        return saved;
    }

    @Transactional
    public void recordTestOutcome(String provider, String secretName, boolean ok) {
        repository.findByProviderAndSecretName(provider, secretName).ifPresent(entity -> {
            entity.setLastTestOk(ok);
            entity.setLastTestedAt(Instant.now());
            repository.save(entity);
        });
    }

    @Transactional
    public boolean delete(String provider, String secretName) {
        cache.remove(cacheKey(provider, secretName));
        Optional<ProviderSecretEntity> existing = repository.findByProviderAndSecretName(provider, secretName);
        if (existing.isEmpty()) {
            return false;
        }
        repository.delete(existing.get());
        return true;
    }

    public Map<String, Object> parseMetadata(ProviderSecretEntity entity) {
        if (entity == null || entity.getMetadataJson() == null || entity.getMetadataJson().isBlank()) {
            return Collections.emptyMap();
        }
        try {
            return objectMapper.readValue(entity.getMetadataJson(), new TypeReference<Map<String, Object>>() {});
        } catch (Exception e) {
            return Collections.emptyMap();
        }
    }

    private String serializeMetadata(Map<String, Object> metadata) {
        if (metadata == null || metadata.isEmpty()) {
            return null;
        }
        try {
            return objectMapper.writeValueAsString(metadata);
        } catch (Exception e) {
            return null;
        }
    }

    private SecretCipher resolveCipher(boolean allowCreateLocalDevKey) {
        String configured = configService != null ? configService.getEnv(MASTER_KEY_ENV, null) : null;
        if (configured != null && !configured.isBlank()) {
            return new SecretCipher(SecretCipher.decodeBase64MasterKey(configured));
        }

        boolean devLike = environment != null && WebConfig.isDevLike(environment.getActiveProfiles());
        if (!devLike) {
            throw new AuthException(
                    HttpStatus.INTERNAL_SERVER_ERROR,
                    "MASTER_KEY_MISSING",
                    "Thiếu biến môi trường AUTOCUT_MASTER_KEY (32 byte Base64) để lưu khóa AI vào cơ sở dữ liệu."
            );
        }

        return new SecretCipher(resolveOrCreateLocalDevMasterKey(allowCreateLocalDevKey));
    }

    private byte[] resolveOrCreateLocalDevMasterKey(boolean createIfMissing) {
        synchronized (masterKeyLock) {
            Path keyFile = resolveLocalDevMasterKeyPath();
            try {
                if (Files.isRegularFile(keyFile)) {
                    String content = Files.readString(keyFile, StandardCharsets.UTF_8).trim();
                    return SecretCipher.decodeBase64MasterKey(content);
                }
                if (!createIfMissing) {
                    throw new AuthException(
                            HttpStatus.INTERNAL_SERVER_ERROR,
                            "MASTER_KEY_MISSING",
                            "Chưa khởi tạo khóa mã hóa cục bộ."
                    );
                }
                if (keyFile.getParent() != null) {
                    Files.createDirectories(keyFile.getParent());
                }
                String generated = SecretCipher.generateBase64MasterKey();
                Files.writeString(keyFile, generated, StandardCharsets.UTF_8);
                log.info("Đã tạo AUTOCUT_MASTER_KEY cục bộ cho môi trường dev/test tại: {}", keyFile.toAbsolutePath());
                return SecretCipher.decodeBase64MasterKey(generated);
            } catch (IOException e) {
                throw new AuthException(
                        HttpStatus.INTERNAL_SERVER_ERROR,
                        "MASTER_KEY_MISSING",
                        "Không thể đọc/tạo tệp khóa mã hóa cục bộ."
                );
            }
        }
    }

    private Path resolveLocalDevMasterKeyPath() {
        String cacheDir = configService != null ? configService.getEnv("STORAGE_CACHE_DIR", null) : null;
        if (cacheDir != null && !cacheDir.isBlank()) {
            return Paths.get(cacheDir).toAbsolutePath().normalize().resolve(".autocut-master.key");
        }
        return Paths.get("cache", ".autocut-master.key").toAbsolutePath().normalize();
    }

    private static String cacheKey(String provider, String secretName) {
        return (provider == null ? "" : provider) + ":" + (secretName == null ? "" : secretName);
    }
}

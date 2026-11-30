package com.autocut.secret;

import com.autocut.auth.AuthException;
import org.springframework.http.HttpStatus;

import javax.crypto.Cipher;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Base64;

/**
 * Mã hóa/giải mã bí mật bằng AES-256-GCM với IV 12 byte ngẫu nhiên (F07).
 */
public final class SecretCipher {

    private static final String ALGORITHM = "AES/GCM/NoPadding";
    private static final int KEY_BYTES = 32;
    private static final int IV_BYTES = 12;
    private static final int TAG_BITS = 128;
    private static final SecureRandom RANDOM = new SecureRandom();

    private final SecretKey secretKey;

    public SecretCipher(byte[] keyBytes) {
        if (keyBytes == null || keyBytes.length != KEY_BYTES) {
            throw new AuthException(
                    HttpStatus.INTERNAL_SERVER_ERROR,
                    "MASTER_KEY_INVALID",
                    "AUTOCUT_MASTER_KEY phải đúng 32 byte (mã hóa Base64)."
            );
        }
        this.secretKey = new SecretKeySpec(keyBytes.clone(), "AES");
    }

    public static byte[] decodeBase64MasterKey(String encoded) {
        if (encoded == null || encoded.isBlank()) {
            throw new AuthException(
                    HttpStatus.INTERNAL_SERVER_ERROR,
                    "MASTER_KEY_MISSING",
                    "Thiếu cấu hình AUTOCUT_MASTER_KEY để mã hóa khóa AI."
            );
        }
        try {
            byte[] decoded = Base64.getDecoder().decode(encoded.trim());
            if (decoded.length != KEY_BYTES) {
                throw new AuthException(
                        HttpStatus.INTERNAL_SERVER_ERROR,
                        "MASTER_KEY_INVALID",
                        "AUTOCUT_MASTER_KEY không đúng độ dài 32 byte (Base64)."
                );
            }
            return decoded;
        } catch (IllegalArgumentException e) {
            throw new AuthException(
                    HttpStatus.INTERNAL_SERVER_ERROR,
                    "MASTER_KEY_INVALID",
                    "AUTOCUT_MASTER_KEY không phải chuỗi Base64 hợp lệ."
            );
        }
    }

    public static String generateBase64MasterKey() {
        byte[] bytes = new byte[KEY_BYTES];
        RANDOM.nextBytes(bytes);
        return Base64.getEncoder().encodeToString(bytes);
    }

    public String encrypt(String plaintext) {
        if (plaintext == null || plaintext.isBlank()) {
            throw new AuthException(HttpStatus.BAD_REQUEST, "INVALID_SECRET", "Giá trị khóa bí mật không được để trống.");
        }
        try {
            byte[] iv = new byte[IV_BYTES];
            RANDOM.nextBytes(iv);

            Cipher cipher = Cipher.getInstance(ALGORITHM);
            cipher.init(Cipher.ENCRYPT_MODE, secretKey, new GCMParameterSpec(TAG_BITS, iv));
            byte[] ciphertext = cipher.doFinal(plaintext.getBytes(StandardCharsets.UTF_8));

            byte[] combined = new byte[IV_BYTES + ciphertext.length];
            System.arraycopy(iv, 0, combined, 0, IV_BYTES);
            System.arraycopy(ciphertext, 0, combined, IV_BYTES, ciphertext.length);
            return Base64.getEncoder().encodeToString(combined);
        } catch (GeneralSecurityException e) {
            throw new AuthException(HttpStatus.INTERNAL_SERVER_ERROR, "ENCRYPTION_FAILED", "Không thể mã hóa khóa bí mật.");
        }
    }

    public String decrypt(String encoded) {
        if (encoded == null || encoded.isBlank()) {
            throw new AuthException(HttpStatus.INTERNAL_SERVER_ERROR, "DECRYPTION_FAILED", "Dữ liệu mã hóa rỗng.");
        }
        try {
            byte[] combined = Base64.getDecoder().decode(encoded.trim());
            if (combined.length <= IV_BYTES) {
                throw new AuthException(HttpStatus.INTERNAL_SERVER_ERROR, "DECRYPTION_FAILED", "Dữ liệu mã hóa không hợp lệ.");
            }
            byte[] iv = new byte[IV_BYTES];
            byte[] ciphertext = new byte[combined.length - IV_BYTES];
            System.arraycopy(combined, 0, iv, 0, IV_BYTES);
            System.arraycopy(combined, IV_BYTES, ciphertext, 0, ciphertext.length);

            Cipher cipher = Cipher.getInstance(ALGORITHM);
            cipher.init(Cipher.DECRYPT_MODE, secretKey, new GCMParameterSpec(TAG_BITS, iv));
            byte[] plain = cipher.doFinal(ciphertext);
            return new String(plain, StandardCharsets.UTF_8);
        } catch (AuthException ex) {
            throw ex;
        } catch (IllegalArgumentException | GeneralSecurityException e) {
            throw new AuthException(HttpStatus.INTERNAL_SERVER_ERROR, "DECRYPTION_FAILED", "Không thể giải mã khóa bí mật.");
        }
    }

    /** Che khóa để hiển thị an toàn: 4 ký tự đầu + … + 4 ký tự cuối. */
    public static String maskKey(String raw) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        String trimmed = raw.trim();
        if (trimmed.length() <= 8) {
            return "\u2022".repeat(trimmed.length());
        }
        return trimmed.substring(0, 4) + "\u2026" + trimmed.substring(trimmed.length() - 4);
    }

    /** Loại bỏ khóa gốc khỏi thông báo lỗi bên ngoài trước khi trả về client hoặc log. */
    public static String scrubSecret(String text, String secret) {
        if (text == null || text.isEmpty() || secret == null || secret.isBlank()) {
            return text;
        }
        String trimmed = secret.trim();
        String masked = maskKey(trimmed);
        return text.replace(trimmed, masked.isEmpty() ? "***" : masked);
    }
}

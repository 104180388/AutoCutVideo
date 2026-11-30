package com.autocut.secret;

import com.autocut.auth.AuthException;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.Base64;

class SecretCipherTest {

    private static byte[] keyBytes(byte fill) {
        byte[] bytes = new byte[32];
        for (int i = 0; i < bytes.length; i++) {
            bytes[i] = (byte) (fill + i);
        }
        return bytes;
    }

    @Test
    void roundTrip_preservesPlaintext() {
        SecretCipher cipher = new SecretCipher(keyBytes((byte) 1));
        String plain = "AIzaSyDemoKeyValue1234567890abcd";
        String encrypted = cipher.encrypt(plain);

        Assertions.assertNotEquals(plain, encrypted);
        Assertions.assertFalse(encrypted.contains("AIzaSy"));
        Assertions.assertEquals(plain, cipher.decrypt(encrypted));
    }

    @Test
    void differentIvEachEncrypt_producesDistinctCiphertext() {
        SecretCipher cipher = new SecretCipher(keyBytes((byte) 7));
        String first = cipher.encrypt("gsk_same_secret_value");
        String second = cipher.encrypt("gsk_same_secret_value");

        Assertions.assertNotEquals(first, second);
        Assertions.assertEquals("gsk_same_secret_value", cipher.decrypt(first));
        Assertions.assertEquals("gsk_same_secret_value", cipher.decrypt(second));
    }

    @Test
    void tamperedCiphertext_throwsAuthException() {
        SecretCipher cipher = new SecretCipher(keyBytes((byte) 11));
        byte[] raw = Base64.getDecoder().decode(cipher.encrypt("sk-proj-original"));
        raw[raw.length - 1] ^= 0x55;
        String tampered = Base64.getEncoder().encodeToString(raw);

        Assertions.assertThrows(AuthException.class, () -> cipher.decrypt(tampered));
    }

    @Test
    void wrongMasterKey_throwsAuthException() {
        SecretCipher first = new SecretCipher(keyBytes((byte) 3));
        SecretCipher wrong = new SecretCipher(keyBytes((byte) 99));
        String encrypted = first.encrypt("sk-ant-secret");

        Assertions.assertThrows(AuthException.class, () -> wrong.decrypt(encrypted));
    }

    @Test
    void maskKey_showsFirst4AndLast4_andHandlesShortValues() {
        Assertions.assertEquals("AIza\u2026k9Qx", SecretCipher.maskKey("AIzaSyDemo1234k9Qx"));
        Assertions.assertEquals("sk-p\u20263fA1", SecretCipher.maskKey("sk-proj-xyz3fA1"));
        Assertions.assertEquals("\u2022\u2022\u2022\u2022\u2022\u2022\u2022\u2022", SecretCipher.maskKey("12345678"));
        Assertions.assertEquals("", SecretCipher.maskKey("   "));
    }

    @Test
    void scrubSecret_stripsKeyFromProviderErrorMessages() {
        String key = "AIzaSyTopSecret123456";
        String msg = "HTTP 400 Invalid key=" + key + " on endpoint";
        String scrubbed = SecretCipher.scrubSecret(msg, key);

        Assertions.assertFalse(scrubbed.contains(key));
        Assertions.assertTrue(scrubbed.contains("AIza\u20263456"));
    }

    @Test
    void parseBase64Key_acceptsValid32ByteKey() {
        String b64 = Base64.getEncoder().encodeToString("0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.UTF_8));
        byte[] parsed = SecretCipher.decodeBase64MasterKey(b64);
        Assertions.assertEquals(32, parsed.length);
    }
}

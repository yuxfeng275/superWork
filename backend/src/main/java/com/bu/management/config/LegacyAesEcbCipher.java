package com.bu.management.config;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import javax.crypto.Cipher;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.util.StringUtils;

/**
 * 遗留 AES-128-ECB 加解密辅助（仅供历史配置表兼容使用，勿用于新功能）。
 */
final class LegacyAesEcbCipher {

    private static final String ALGORITHM = "AES";
    private static final int KEY_BYTES = 16;

    private final byte[] keyBytes;
    private final String encryptErrorMessage;
    private final String decryptErrorMessage;

    LegacyAesEcbCipher(
            String configuredKey,
            String fallbackKey,
            String encryptErrorMessage,
            String decryptErrorMessage) {
        byte[] raw = StringUtils.hasText(configuredKey)
                ? configuredKey.getBytes(StandardCharsets.UTF_8)
                : fallbackKey.getBytes(StandardCharsets.UTF_8);
        this.keyBytes = new byte[KEY_BYTES];
        System.arraycopy(raw, 0, this.keyBytes, 0, Math.min(raw.length, KEY_BYTES));
        this.encryptErrorMessage = encryptErrorMessage;
        this.decryptErrorMessage = decryptErrorMessage;
    }

    String encrypt(String plainText) {
        if (plainText == null) {
            return null;
        }
        try {
            SecretKeySpec key = new SecretKeySpec(keyBytes, ALGORITHM);
            Cipher cipher = Cipher.getInstance(ALGORITHM);
            cipher.init(Cipher.ENCRYPT_MODE, key);
            return Base64.getEncoder().encodeToString(
                    cipher.doFinal(plainText.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new RuntimeException(encryptErrorMessage, e);
        }
    }

    String decrypt(String encryptedText) {
        if (encryptedText == null) {
            return null;
        }
        try {
            SecretKeySpec key = new SecretKeySpec(keyBytes, ALGORITHM);
            Cipher cipher = Cipher.getInstance(ALGORITHM);
            cipher.init(Cipher.DECRYPT_MODE, key);
            return new String(
                    cipher.doFinal(Base64.getDecoder().decode(encryptedText)),
                    StandardCharsets.UTF_8);
        } catch (Exception e) {
            throw new RuntimeException(decryptErrorMessage, e);
        }
    }
}

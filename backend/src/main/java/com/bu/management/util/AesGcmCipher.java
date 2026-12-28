package com.bu.management.util;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Objects;
import java.util.function.Supplier;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.util.StringUtils;

/**
 * 通用 AES-256-GCM 加解密工具（v1: + Standard Base64(12B IV || 128-bit tag ciphertext)）。
 */
public final class AesGcmCipher {

    private static final String VERSION_PREFIX = "v1:";
    private static final String TRANSFORMATION = "AES/GCM/NoPadding";
    private static final String KEY_ALGORITHM = "AES";
    private static final int IV_BYTES = 12;
    private static final int TAG_BITS = 128;
    private static final int KEY_BYTES = 32;

    private final Supplier<String> base64KeySupplier;
    private final Messages messages;
    private final SecureRandom secureRandom = new SecureRandom();

    public record Messages(
            String emptyPlaintext,
            String encryptFailed,
            String invalidFormat,
            String decryptFailed,
            String keyNotConfigured,
            String invalidKeyLength,
            String invalidKeyBase64) {}

    public AesGcmCipher(Supplier<String> base64KeySupplier, Messages messages) {
        this.base64KeySupplier = Objects.requireNonNull(base64KeySupplier, "base64KeySupplier");
        this.messages = Objects.requireNonNull(messages, "messages");
    }

    public boolean isConfigured() {
        return StringUtils.hasText(base64KeySupplier.get());
    }

    public String encrypt(String plaintext) {
        if (!StringUtils.hasText(plaintext)) {
            throw new IllegalArgumentException(messages.emptyPlaintext());
        }
        try {
            byte[] iv = new byte[IV_BYTES];
            secureRandom.nextBytes(iv);
            Cipher cipher = Cipher.getInstance(TRANSFORMATION);
            cipher.init(Cipher.ENCRYPT_MODE, encryptionKey(), new GCMParameterSpec(TAG_BITS, iv));
            byte[] ciphertext = cipher.doFinal(plaintext.getBytes(StandardCharsets.UTF_8));
            byte[] payload = ByteBuffer.allocate(iv.length + ciphertext.length)
                    .put(iv)
                    .put(ciphertext)
                    .array();
            return VERSION_PREFIX + Base64.getEncoder().encodeToString(payload);
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException(messages.encryptFailed(), ex);
        }
    }

    public String decrypt(String encryptedValue) {
        if (!StringUtils.hasText(encryptedValue) || !encryptedValue.startsWith(VERSION_PREFIX)) {
            throw new IllegalStateException(messages.invalidFormat());
        }
        try {
            byte[] payload = Base64.getDecoder().decode(
                    encryptedValue.substring(VERSION_PREFIX.length()));
            if (payload.length <= IV_BYTES) {
                throw new IllegalStateException(messages.invalidFormat());
            }
            byte[] iv = new byte[IV_BYTES];
            byte[] ciphertext = new byte[payload.length - IV_BYTES];
            System.arraycopy(payload, 0, iv, 0, IV_BYTES);
            System.arraycopy(payload, IV_BYTES, ciphertext, 0, ciphertext.length);
            Cipher cipher = Cipher.getInstance(TRANSFORMATION);
            cipher.init(Cipher.DECRYPT_MODE, encryptionKey(), new GCMParameterSpec(TAG_BITS, iv));
            return new String(cipher.doFinal(ciphertext), StandardCharsets.UTF_8);
        } catch (GeneralSecurityException | IllegalArgumentException ex) {
            throw new IllegalStateException(messages.decryptFailed(), ex);
        }
    }

    private SecretKeySpec encryptionKey() {
        String configuredKey = base64KeySupplier.get();
        if (!StringUtils.hasText(configuredKey)) {
            throw new IllegalStateException(messages.keyNotConfigured());
        }
        try {
            byte[] key = Base64.getDecoder().decode(configuredKey.trim());
            if (key.length != KEY_BYTES) {
                throw new IllegalStateException(messages.invalidKeyLength());
            }
            return new SecretKeySpec(key, KEY_ALGORITHM);
        } catch (IllegalArgumentException ex) {
            throw new IllegalStateException(messages.invalidKeyBase64(), ex);
        }
    }
}

package com.bu.management.util;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Base64;
import java.util.concurrent.atomic.AtomicReference;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.Test;

class AesGcmCipherTest {

    private static final AesGcmCipher.Messages MESSAGES = new AesGcmCipher.Messages(
            "明文不能为空",
            "加密失败",
            "密文格式无效",
            "解密失败",
            "未配置密钥",
            "密钥长度必须为 32 字节",
            "密钥不是有效 Base64");

    private static String keyBase64(byte fill) {
        byte[] key = new byte[32];
        Arrays.fill(key, fill);
        return Base64.getEncoder().encodeToString(key);
    }

    @Test
    void encryptsWithRandomIvAndRoundTrips() {
        String key = keyBase64((byte) 3);
        AesGcmCipher cipher = new AesGcmCipher(() -> "  " + key + " \n", MESSAGES);

        assertThat(cipher.isConfigured()).isTrue();
        String first = cipher.encrypt("secret-value-中文");
        String second = cipher.encrypt("secret-value-中文");

        assertThat(first).startsWith("v1:").isNotEqualTo(second);
        assertThat(cipher.decrypt(first)).isEqualTo("secret-value-中文");
        assertThat(cipher.decrypt(second)).isEqualTo("secret-value-中文");
    }

    @Test
    void decryptsLegacyV1CiphertextAndProducesCompatibleFormat() throws Exception {
        byte[] key = new byte[32];
        Arrays.fill(key, (byte) 9);
        byte[] iv = new byte[12];
        Arrays.fill(iv, (byte) 5);

        Cipher raw = Cipher.getInstance("AES/GCM/NoPadding");
        raw.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, iv));
        byte[] ciphertext = raw.doFinal("legacy-secret".getBytes(StandardCharsets.UTF_8));
        byte[] payload = ByteBuffer.allocate(iv.length + ciphertext.length).put(iv).put(ciphertext).array();
        String legacyEncoded = "v1:" + Base64.getEncoder().encodeToString(payload);

        AesGcmCipher cipher = new AesGcmCipher(() -> Base64.getEncoder().encodeToString(key), MESSAGES);
        assertThat(cipher.decrypt(legacyEncoded)).isEqualTo("legacy-secret");

        String produced = cipher.encrypt("new-secret");
        assertThat(produced).startsWith("v1:");
        byte[] producedPayload = Base64.getDecoder().decode(produced.substring(3));
        byte[] producedIv = Arrays.copyOfRange(producedPayload, 0, 12);
        byte[] producedBody = Arrays.copyOfRange(producedPayload, 12, producedPayload.length);
        Cipher verify = Cipher.getInstance("AES/GCM/NoPadding");
        verify.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, producedIv));
        assertThat(new String(verify.doFinal(producedBody), StandardCharsets.UTF_8)).isEqualTo("new-secret");
    }

    @Test
    void resolvesKeyLazilyFromSupplier() {
        AtomicReference<String> keyRef = new AtomicReference<>();
        AesGcmCipher cipher = new AesGcmCipher(keyRef::get, MESSAGES);

        assertThat(cipher.isConfigured()).isFalse();
        assertThatThrownBy(() -> cipher.encrypt("token"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("未配置密钥");

        keyRef.set(keyBase64((byte) 11));
        assertThat(cipher.isConfigured()).isTrue();
        String encrypted = cipher.encrypt("token");
        assertThat(cipher.decrypt(encrypted)).isEqualTo("token");
    }

    @Test
    void rejectsEmptyPlaintext() {
        AesGcmCipher cipher = new AesGcmCipher(() -> keyBase64((byte) 1), MESSAGES);

        assertThatThrownBy(() -> cipher.encrypt(null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("明文不能为空");
        assertThatThrownBy(() -> cipher.encrypt("   "))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("明文不能为空");
    }

    @Test
    void rejectsInvalidKeyLengthOrBase64() {
        AesGcmCipher shortKey = new AesGcmCipher(
                () -> Base64.getEncoder().encodeToString(new byte[16]), MESSAGES);
        assertThatThrownBy(() -> shortKey.encrypt("token"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("密钥长度必须为 32 字节");

        AesGcmCipher badBase64 = new AesGcmCipher(() -> "not@valid!base64", MESSAGES);
        assertThatThrownBy(() -> badBase64.encrypt("token"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("密钥不是有效 Base64");
    }

    @Test
    void rejectsInvalidCiphertextFormatOrTamperedPayload() {
        AesGcmCipher cipher = new AesGcmCipher(() -> keyBase64((byte) 2), MESSAGES);

        assertThatThrownBy(() -> cipher.decrypt(null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("密文格式无效");
        assertThatThrownBy(() -> cipher.decrypt("v2:abc"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("密文格式无效");
        assertThatThrownBy(() -> cipher.decrypt("v1:" + Base64.getEncoder().encodeToString(new byte[12])))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("密文格式无效");
        assertThatThrownBy(() -> cipher.decrypt("v1:not@base64!"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("解密失败");

        String valid = cipher.encrypt("hello");
        byte[] bytes = Base64.getDecoder().decode(valid.substring(3));
        bytes[bytes.length - 1] ^= 0x01;
        String tampered = "v1:" + Base64.getEncoder().encodeToString(bytes);
        assertThatThrownBy(() -> cipher.decrypt(tampered))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("解密失败");
    }
}

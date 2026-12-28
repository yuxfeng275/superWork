package com.bu.management.config;

import org.springframework.stereotype.Component;

/**
 * 工时系统配置加解密（AES，模式同 SeeyonOaTokenCipher）。
 */
@Component
public class WorktimeTokenCipher {

    private final LegacyAesEcbCipher delegate;

    public WorktimeTokenCipher(WorktimeProperties properties) {
        this.delegate = new LegacyAesEcbCipher(
                properties.getConfigEncryptionKey(),
                "worktime-cipher!",
                "工时系统配置加密失败",
                "工时系统配置解密失败");
    }

    public String encrypt(String plainText) {
        return delegate.encrypt(plainText);
    }

    public String decrypt(String encryptedText) {
        return delegate.decrypt(encryptedText);
    }
}

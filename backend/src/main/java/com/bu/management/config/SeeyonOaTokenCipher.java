package com.bu.management.config;

import org.springframework.stereotype.Component;

@Component
public class SeeyonOaTokenCipher {

    private final LegacyAesEcbCipher delegate;

    public SeeyonOaTokenCipher(SeeyonOaProperties properties) {
        this.delegate = new LegacyAesEcbCipher(
                properties.getConfigEncryptionKey(),
                "seeyon-oa-cipher",
                "OA 令牌加密失败",
                "OA 令牌解密失败");
    }

    public String encrypt(String plainText) {
        return delegate.encrypt(plainText);
    }

    public String decrypt(String encryptedText) {
        return delegate.decrypt(encryptedText);
    }
}

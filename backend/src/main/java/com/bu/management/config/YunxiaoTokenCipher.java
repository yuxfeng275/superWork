package com.bu.management.config;

import com.bu.management.util.AesGcmCipher;
import org.springframework.stereotype.Component;

@Component
public class YunxiaoTokenCipher {

    private static final AesGcmCipher.Messages MESSAGES = new AesGcmCipher.Messages(
            "云效令牌不能为空",
            "云效令牌加密失败",
            "云效令牌密文格式无效",
            "云效令牌解密失败，请重新录入令牌",
            "服务器未配置云效令牌加密密钥，暂不能保存令牌",
            "云效令牌加密密钥必须为 32 字节 Base64",
            "云效令牌加密密钥不是有效的 Base64");

    private final AesGcmCipher delegate;

    public YunxiaoTokenCipher(YunxiaoProperties properties) {
        this.delegate = new AesGcmCipher(properties::getConfigEncryptionKey, MESSAGES);
    }

    public boolean isConfigured() {
        return delegate.isConfigured();
    }

    public String encrypt(String plaintext) {
        return delegate.encrypt(plaintext);
    }

    public String decrypt(String encryptedValue) {
        return delegate.decrypt(encryptedValue);
    }
}

package com.bu.management.config;

import com.bu.management.util.AesGcmCipher;
import org.springframework.stereotype.Component;

@Component
public class EmailCredentialCipher {

    private static final AesGcmCipher.Messages MESSAGES = new AesGcmCipher.Messages(
            "邮箱安全密码不能为空",
            "邮箱凭据加密失败",
            "邮箱凭据密文格式无效",
            "邮箱凭据解密失败，请重新绑定",
            "服务器未配置邮箱凭据加密密钥",
            "邮箱凭据加密密钥必须为 32 字节 Base64",
            "邮箱凭据加密密钥不是有效 Base64");

    private final AesGcmCipher delegate;

    public EmailCredentialCipher(EmailProperties properties) {
        this.delegate = new AesGcmCipher(properties::getCredentialEncryptionKey, MESSAGES);
    }

    public String encrypt(String value) {
        return delegate.encrypt(value);
    }

    public String decrypt(String value) {
        return delegate.decrypt(value);
    }
}

package com.bu.management.security;

import jakarta.servlet.http.HttpServletRequest;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import org.springframework.util.StringUtils;

/**
 * 内部接口（/internal/**）共享令牌校验器（fail-closed）。
 *
 * <p>服务端未配置令牌时一律拒绝，避免误部署或配置缺失导致内部接口裸奔；
 * 校验使用常量时间比对防止时序攻击。
 */
public final class SidecarTokenGuard {

    public static final String HEADER_NAME = "X-Sidecar-Token";

    private SidecarTokenGuard() {
    }

    public static boolean verify(HttpServletRequest request, String expectedToken) {
        if (!StringUtils.hasText(expectedToken) || request == null) {
            return false;
        }
        String actual = request.getHeader(HEADER_NAME);
        if (!StringUtils.hasText(actual)) {
            return false;
        }
        return MessageDigest.isEqual(
                expectedToken.getBytes(StandardCharsets.UTF_8),
                actual.getBytes(StandardCharsets.UTF_8));
    }
}

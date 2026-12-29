package com.bu.management.controller;

import com.bu.management.annotation.RequirePermission;
import com.bu.management.integration.WeComCliClient;
import com.bu.management.service.WeComCliService;
import com.bu.management.vo.Result;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 企业微信机器人通道（wecom-cli）管理端：授权、品类体检、真实业务取数。
 * 配置仍收口在「连接器管理 → 企业微信」卡片（Bot ID/Bot Secret），本控制器只负责授权动作与数据读取。
 *
 * @author BU Team
 * @since 2026-09-17
 */
@Tag(name = "企业微信机器人通道", description = "wecom-cli 授权与业务能力（待办/通讯录/会议/文档/消息/邮件）")
@RestController
@RequestMapping("/api/wecom-cli")
@RequiredArgsConstructor
@RequirePermission({"system:config:edit"})
public class WeComCliController {

    private final WeComCliService service;

    // ==================== 授权 ====================

    @GetMapping("/status")
    @Operation(summary = "机器人通道状态")
    public Result<Map<String, Object>> status() {
        return Result.success(service.status());
    }

    @PostMapping("/authorize")
    @Operation(summary = "用连接器保存的 Bot 凭证授权")
    public Result<Map<String, Object>> authorize() {
        return Result.success(service.authorizeWithStoredCredentials());
    }

    @PostMapping("/auth/qrcode")
    @Operation(summary = "发起扫码授权，返回二维码")
    public Result<Map<String, Object>> qrcode() {
        return Result.success(service.startQrAuthorization());
    }

    @GetMapping("/auth/poll")
    @Operation(summary = "查询扫码授权进度")
    public Result<Map<String, Object>> poll(@RequestParam String sessionId) {
        return Result.success(service.pollQrAuthorization(sessionId));
    }

    @GetMapping("/capabilities")
    @Operation(summary = "品类授权体检")
    public Result<List<WeComCliClient.Capability>> capabilities(
            @RequestParam(defaultValue = "false") boolean refresh) {
        return Result.success(service.capabilities(refresh));
    }
}

package com.bu.management.controller;

import com.bu.management.entity.User;
import com.bu.management.mapper.UserMapper;
import com.bu.management.service.ConfirmationService;
import com.bu.management.vo.Result;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 「待我确认」入口：一个队列、两种动作（通过 / 打回），支持批量。
 *
 * <p>身份只取登录态且校验账号当前启用；每一条的权限在服务层按项目写权限再判一次，
 * 前端传来的 id 不被信任。
 *
 * @author BU Team
 * @since 2026-11-22
 */
@RestController
@RequestMapping("/api/ai-confirmations")
public class ConfirmationController {

    private final ConfirmationService confirmationService;

    private final UserMapper userMapper;

    @Autowired
    public ConfirmationController(ConfirmationService confirmationService, UserMapper userMapper) {
        this.confirmationService = confirmationService;
        this.userMapper = userMapper;
    }

    /** 向后兼容旧 1 参构造（单测使用）。 */
    public ConfirmationController(ConfirmationService confirmationService) {
        this(confirmationService, null);
    }

    /** 队列响应：闸门 + 制品 + 低风险条数（决定「一键通过」是否可用）。 */
    public record QueueResponse(ConfirmationService.Queue queue, int lowRiskCount) {
    }

    @GetMapping
    public Result<QueueResponse> queue(@RequestAttribute("userId") Long userId) {
        if (!isActiveActor(userId)) {
            return Result.error(401, "登录已失效，请重新登录");
        }
        ConfirmationService.Queue queue = confirmationService.queue(userId);
        return Result.success(new QueueResponse(queue, confirmationService.lowRiskCount(queue)));
    }

    @PostMapping("/batch")
    public Result<ConfirmationService.BatchResult> batch(
            @RequestAttribute("userId") Long userId,
            @RequestBody ConfirmationService.BatchRequest request) {
        if (!isActiveActor(userId)) {
            return Result.error(401, "登录已失效，请重新登录");
        }
        try {
            return Result.success(confirmationService.batch(userId, request));
        } catch (IllegalArgumentException e) {
            return Result.error(400, e.getMessage());
        }
    }

    private boolean isActiveActor(Long userId) {
        if (userId == null) {
            return false;
        }
        if (userMapper == null) {
            return true;
        }
        User actor = userMapper.selectById(userId);
        return actor != null && Integer.valueOf(1).equals(actor.getStatus());
    }
}

package com.bu.management.controller;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.bu.management.annotation.RequirePermission;
import com.bu.management.config.ProjectContextProperties;
import com.bu.management.entity.AiRun;
import com.bu.management.entity.AiInvocation;
import com.bu.management.entity.AiRunNode;
import com.bu.management.entity.User;
import com.bu.management.mapper.AiInvocationMapper;
import com.bu.management.mapper.UserMapper;
import com.bu.management.orchestration.NightBatchService;
import com.bu.management.orchestration.NightRunTargetValidator;
import com.bu.management.orchestration.SyncCheckService;
import com.bu.management.service.AiRunAccessService;
import com.bu.management.service.ProjectFactAccessGuard;
import com.bu.management.vo.Result;
import jakarta.servlet.http.HttpServletRequest;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.LocalDate;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.ResponseEntity;
import org.springframework.util.StringUtils;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 运行面后端：触发夜间批、看 run 列表与节点。
 *
 * <p>两个入口刻意分开：
 * <ul>
 *   <li>{@code POST /api/ai-runs}：登录态发起；actor 只认认证属性 userId，
 *       body.userId 是计划执行成员（本人）；</li>
 *   <li>{@code POST /internal/project-context/night-batch}：X-Sidecar-Token，
 *       给 agent-autoloop 的定时规则用——触发器只发「开始」，不描述流程。</li>
 * </ul>
 *
 * @author BU Team
 * @since 2026-11-21
 */
@RestController
@RequiredArgsConstructor
public class AiRunController {

    private final NightBatchService nightBatchService;

    private final SyncCheckService syncCheckService;

    private final AiRunAccessService runAccessService;

    private final AiInvocationMapper invocationMapper;

    private final ProjectContextProperties properties;

    private final ProjectFactAccessGuard projectAccessGuard;

    private final UserMapper userMapper;

    private final NightRunTargetValidator targetValidator;

    /** 手动触发请求体。 */
    public record TriggerRequest(Long userId, Long projectId,
                                 @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate bizDate) {
    }

    /** 运行列表（最近 50 条，可按项目/状态收窄；范围已在 SQL 内先限定）。 */
    @GetMapping("/api/ai-runs")
    public Result<List<AiRun>> list(@RequestAttribute("userId") Long userId,
                                    @RequestParam(required = false) Long projectId,
                                    @RequestParam(required = false) String status,
                                    @RequestParam(required = false) String kind,
                                    @RequestParam(required = false)
                                    @DateTimeFormat(iso = DateTimeFormat.ISO.DATE)
                                    LocalDate bizDate) {
        return Result.success(runAccessService.listVisible(
                userId, projectId, status, kind, bizDate));
    }

    /** run 详情：先判范围，再取节点与结果未知的调用数。 */
    @GetMapping("/api/ai-runs/{id}")
    public Result<RunDetail> detail(@RequestAttribute("userId") Long userId, @PathVariable Long id) {
        AiRun run = runAccessService.findVisible(userId, id);
        if (run == null) {
            // 无权访问与不存在使用同一响应，避免通过差异探测他人的 run 是否存在
            return Result.error(404, "run 不存在");
        }
        // 结果未知的调用数：这是「可能已经写了」的唯一显式提示，必须出现在运行面上
        Long unknown = invocationMapper.selectCount(Wrappers.<AiInvocation>lambdaQuery()
                .eq(AiInvocation::getRunId, id)
                .in(AiInvocation::getStatus, "STARTED", "UNKNOWN"));
        return Result.success(new RunDetail(run, nightBatchService.nodes(id),
                unknown == null ? 0 : unknown));
    }

    /**
     * 手动触发：actor 只从认证属性读取，body.userId 是计划执行成员（本人）。
     *
     * <p>这里的角色校验只用于“谁能发起”：项目负责人或既有全局管理角色。
     * 发起人账号也必须当前存在且启用（JWT 有效不等于账号仍可用）。
     * 执行身份仍必须是目标项目内的启用成员，不能是管理员账号。
     * 管理员判断以 {@code sys_user_role + sys_role} 的现行有效角色为准，不用
     * {@code User.role} 快照替代；显式旧管理员标记也一并拒绝。
     * 当前 schema 没有可靠的服务账号字段；可确认的最小范围是
     * “启用 + 至少一个有效角色且无全局管理角色 + 项目关系”，不新造账号类型。
     */
    @PostMapping("/api/ai-runs")
    @RequirePermission({"project:view"})
    public Result<AiRun> trigger(@RequestAttribute("userId") Long actorUserId,
                                 @RequestBody TriggerRequest body) {
        if (actorUserId == null) {
            return Result.error(401, "登录已失效，请重新登录");
        }
        if (body == null) {
            return Result.error(400, "请求体不能为空");
        }
        if (body.userId() == null) {
            return Result.error(400, "userId 不能为空");
        }
        if (body.projectId() == null) {
            return Result.error(400, "projectId 不能为空");
        }
        User actor = userMapper.selectById(actorUserId);
        if (actor == null || !Integer.valueOf(1).equals(actor.getStatus())) {
            // JWT 仍可能有效：账号被停用/删除后必须按认证失效处理。
            return Result.error(401, "登录已失效，请重新登录");
        }
        if (!projectAccessGuard.isProjectManager(actorUserId, body.projectId())) {
            return Result.error(403, "无权发起该项目夜间批");
        }

        Result<AiRun> targetError = validateNightRunTarget(body.userId(), body.projectId(),
                actorUserId.equals(body.userId()) ? actor : null);
        if (targetError != null) {
            return targetError;
        }

        try {
            return Result.success(nightBatchService.run(body.userId(), body.projectId(),
                    body.bizDate(), "API"));
        } catch (IllegalArgumentException e) {
            return Result.error(400, e.getMessage());
        } catch (IllegalStateException e) {
            return Result.error(409, e.getMessage());
        }
    }

    /**
     * 触发器入口：只接收「今晚跑一次 + 目标项目 + 身份」，流程由合拍决定。
     *
     * <p>这就是「autoloop 不再决定流程」的落点：规则里写的是这个 POST，而不是一串步骤。
     */
    @PostMapping("/internal/project-context/night-batch")
    public ResponseEntity<?> triggerByToken(@RequestBody TriggerRequest body,
                                            HttpServletRequest request) {
        if (!tokenOk(request)) {
            return ResponseEntity.status(401).body(Result.error(401, "invalid token"));
        }
        if (body == null) {
            return ResponseEntity.badRequest().body(Result.error(400, "请求体不能为空"));
        }
        if (body.userId() == null) {
            return ResponseEntity.badRequest().body(Result.error(400, "userId 不能为空"));
        }
        if (body.projectId() == null) {
            return ResponseEntity.badRequest().body(Result.error(400, "projectId 不能为空"));
        }

        Set<String> allowedTargets;
        try {
            allowedTargets = nightRunTargets();
        } catch (IllegalArgumentException e) {
            return ResponseEntity.status(503)
                    .body(Result.error(503, "night-batch 目标配置非法，已拒绝"));
        }
        if (allowedTargets.isEmpty()) {
            return ResponseEntity.status(403)
                    .body(Result.error(403, "night-batch 未授权任何项目执行人组合"));
        }
        String requestedTarget = body.projectId() + ":" + body.userId();
        if (!allowedTargets.contains(requestedTarget)) {
            return ResponseEntity.status(403)
                    .body(Result.error(403, "night-batch 未授权该项目执行人组合"));
        }

        Result<AiRun> targetError = validateNightRunTarget(body.userId(), body.projectId(), null);
        if (targetError != null) {
            return ResponseEntity.status(targetError.getCode()).body(targetError);
        }
        try {
            AiRun run = nightBatchService.run(body.userId(), body.projectId(), body.bizDate(),
                    "AUTOLOOP");
            return ResponseEntity.ok(Result.success(run));
        } catch (NightBatchService.NoWorkException e) {
            // 正常周末/休假/离开夜间窗口：明确回执「没工作」，不是失败，不建 run、不派模型。
            return ResponseEntity.ok(Result.success(new TriggerSkipped(true, e.getMessage())));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Result.error(400, e.getMessage()));
        } catch (IllegalStateException e) {
            return ResponseEntity.status(409).body(Result.error(409, e.getMessage()));
        }
    }

    /**
     * 18:30 下班同步巡检唯一入口：令牌 + 显式目标组合 + 当前成员通过后，
     * 才由合拍做确定性事实汇入/检查；不派模型。
     */
    @PostMapping("/internal/project-context/sync-check")
    public ResponseEntity<?> syncCheckByToken(@RequestBody TriggerRequest body,
                                              HttpServletRequest request) {
        if (!tokenOk(request)) {
            return ResponseEntity.status(401).body(Result.error(401, "invalid token"));
        }
        if (body == null) {
            return ResponseEntity.badRequest().body(Result.error(400, "请求体不能为空"));
        }
        if (body.userId() == null) {
            return ResponseEntity.badRequest().body(Result.error(400, "userId 不能为空"));
        }
        if (body.projectId() == null) {
            return ResponseEntity.badRequest().body(Result.error(400, "projectId 不能为空"));
        }

        Set<String> allowedTargets;
        try {
            allowedTargets = nightRunTargets();
        } catch (IllegalArgumentException e) {
            return ResponseEntity.status(503)
                    .body(Result.error(503, "sync-check 目标配置非法，已拒绝"));
        }
        if (allowedTargets.isEmpty()) {
            return ResponseEntity.status(403)
                    .body(Result.error(403, "sync-check 未授权任何项目执行人组合"));
        }
        if (!allowedTargets.contains(body.projectId() + ":" + body.userId())) {
            return ResponseEntity.status(403)
                    .body(Result.error(403, "sync-check 未授权该项目执行人组合"));
        }
        Result<AiRun> targetError = validateNightRunTarget(body.userId(), body.projectId(), null);
        if (targetError != null) {
            return ResponseEntity.status(targetError.getCode()).body(targetError);
        }
        try {
            return ResponseEntity.ok(Result.success(
                    syncCheckService.run(body.userId(), body.projectId(), body.bizDate())));
        } catch (SyncCheckService.NoWorkException e) {
            return ResponseEntity.ok(Result.success(new TriggerSkipped(true, e.getMessage())));
        } catch (SyncCheckService.AccessDeniedException e) {
            return ResponseEntity.status(403).body(Result.error(403, e.getMessage()));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Result.error(400, e.getMessage()));
        } catch (IllegalStateException e) {
            return ResponseEntity.status(409).body(Result.error(409, e.getMessage()));
        }
    }

    /** run 详情响应。 */
    public record RunDetail(AiRun run, List<AiRunNode> nodes, long unknownInvocations) {
    }

    /** 定时触发的正常跳过回执：skipped=true，脚本据此按成功结束。 */
    public record TriggerSkipped(boolean skipped, String message) {
    }

    /** 手动入口与定时入口共用共享执行人规则；返回 null 表示通过。 */
    private Result<AiRun> validateNightRunTarget(Long userId, Long projectId,
                                                 User preloadedUser) {
        NightRunTargetValidator.TargetCheck check =
                targetValidator.validate(userId, projectId, preloadedUser);
        return check.allowed() ? null : Result.error(check.errorCode(), check.message());
    }

    /** 严格解析 projectId:userId 列表；任意非法项都会让整组配置失效。 */
    private Set<String> nightRunTargets() {
        String raw = properties.getNightRunTargets();
        if (!StringUtils.hasText(raw)) {
            return Set.of();
        }
        Set<String> targets = new HashSet<>();
        for (String part : raw.split(",", -1)) {
            String entry = part.strip();
            if (!StringUtils.hasText(entry)) {
                throw new IllegalArgumentException("empty target");
            }
            String[] pair = entry.split(":", -1);
            if (pair.length != 2) {
                throw new IllegalArgumentException("target must be projectId:userId");
            }
            String projectText = pair[0].strip();
            String userText = pair[1].strip();
            if (!projectText.matches("\\d+") || !userText.matches("\\d+")) {
                throw new IllegalArgumentException("target must be numeric");
            }
            long projectId = Long.parseLong(projectText);
            long userId = Long.parseLong(userText);
            if (projectId <= 0 || userId <= 0) {
                throw new IllegalArgumentException("target must be positive");
            }
            targets.add(projectId + ":" + userId);
        }
        return targets;
    }

    private boolean tokenOk(HttpServletRequest request) {
        String expected = properties.getToken();
        if (!StringUtils.hasText(expected)) {
            return false;
        }
        String actual = request.getHeader("X-Sidecar-Token");
        if (!StringUtils.hasText(actual)) {
            return false;
        }
        return MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8),
                actual.getBytes(StandardCharsets.UTF_8));
    }
}

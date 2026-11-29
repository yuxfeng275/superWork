package com.bu.management.controller;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.bu.management.annotation.RequirePermission;
import com.bu.management.config.ProjectContextProperties;
import com.bu.management.constant.PositionRoles;
import com.bu.management.entity.AiRun;
import com.bu.management.entity.AiInvocation;
import com.bu.management.entity.AiRunNode;
import com.bu.management.entity.Project;
import com.bu.management.entity.SysRole;
import com.bu.management.entity.User;
import com.bu.management.mapper.AiInvocationMapper;
import com.bu.management.mapper.ProjectMapper;
import com.bu.management.mapper.UserMapper;
import com.bu.management.orchestration.NightBatchService;
import com.bu.management.service.AiRunAccessService;
import com.bu.management.service.DataPermissionService;
import com.bu.management.service.ProjectFactAccessGuard;
import com.bu.management.service.SysRoleService;
import com.bu.management.vo.Result;
import jakarta.servlet.http.HttpServletRequest;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.LocalDate;
import java.util.List;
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

    private final AiRunAccessService runAccessService;

    private final AiInvocationMapper invocationMapper;

    private final ProjectContextProperties properties;

    private final ProjectFactAccessGuard projectAccessGuard;

    private final ProjectMapper projectMapper;

    private final UserMapper userMapper;

    private final DataPermissionService dataPermissionService;

    private final SysRoleService sysRoleService;

    /** 手动触发请求体。 */
    public record TriggerRequest(Long userId, Long projectId,
                                 @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate bizDate) {
    }

    /** 运行列表（最近 50 条，可按项目/状态收窄；范围已在 SQL 内先限定）。 */
    @GetMapping("/api/ai-runs")
    public Result<List<AiRun>> list(@RequestAttribute("userId") Long userId,
                                    @RequestParam(required = false) Long projectId,
                                    @RequestParam(required = false) String status) {
        return Result.success(runAccessService.listVisible(userId, projectId, status));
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

        Project project = projectMapper.selectById(body.projectId());
        if (project == null) {
            return Result.error(400, "项目不存在");
        }
        User owner = actorUserId.equals(body.userId())
                ? actor
                : userMapper.selectById(body.userId());
        if (owner == null) {
            return Result.error(400, "执行成员不存在");
        }
        if (!Integer.valueOf(1).equals(owner.getStatus())) {
            return Result.error(400, "执行成员已禁用");
        }
        if (StringUtils.hasText(owner.getRole()) && PositionRoles.isAdminRole(owner.getRole())) {
            return Result.error(400, "执行成员不能是管理员账号");
        }
        List<SysRole> effectiveRoles = sysRoleService.getRolesByUserId(owner.getId());
        if (effectiveRoles == null || effectiveRoles.isEmpty()) {
            return Result.error(400, "执行成员没有有效角色");
        }
        if (effectiveRoles.stream()
                .map(SysRole::getCode)
                .anyMatch(PositionRoles::isAdminRole)) {
            return Result.error(400, "执行成员不能是管理员账号");
        }
        boolean manager = body.userId().equals(project.getManagerId());
        if (!manager && !dataPermissionService.isProjectMember(body.userId(), body.projectId())) {
            return Result.error(400, "执行成员不是该项目成员或负责人");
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
        if (body == null || body.userId() == null) {
            return ResponseEntity.badRequest().body(Result.error(400, "userId 不能为空"));
        }
        try {
            AiRun run = nightBatchService.run(body.userId(), body.projectId(), body.bizDate(),
                    "AUTOLOOP");
            return ResponseEntity.ok(Result.success(run));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Result.error(400, e.getMessage()));
        } catch (IllegalStateException e) {
            return ResponseEntity.status(409).body(Result.error(409, e.getMessage()));
        }
    }

    /** run 详情响应。 */
    public record RunDetail(AiRun run, List<AiRunNode> nodes, long unknownInvocations) {
    }

    private boolean tokenOk(HttpServletRequest request) {
        String expected = properties.getToken();
        if (!StringUtils.hasText(expected)) {
            return true;
        }
        String actual = request.getHeader("X-Sidecar-Token");
        if (!StringUtils.hasText(actual)) {
            return false;
        }
        return MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8),
                actual.getBytes(StandardCharsets.UTF_8));
    }
}

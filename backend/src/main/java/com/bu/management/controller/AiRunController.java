package com.bu.management.controller;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.bu.management.annotation.RequirePermission;
import com.bu.management.config.ProjectContextProperties;
import com.bu.management.entity.AiArtifact;
import com.bu.management.entity.AiGate;
import com.bu.management.entity.AiRun;
import com.bu.management.entity.AiInvocation;
import com.bu.management.entity.AiRunNode;
import com.bu.management.entity.User;
import com.bu.management.mapper.AiGateMapper;
import com.bu.management.mapper.AiInvocationMapper;
import com.bu.management.mapper.UserMapper;
import com.bu.management.orchestration.AiGateService;
import com.bu.management.orchestration.CodeTaskRunService;
import com.bu.management.orchestration.NightBatchService;
import com.bu.management.orchestration.NightRunTargetPolicy;
import com.bu.management.orchestration.NightRunTargetValidator;
import com.bu.management.orchestration.SyncCheckService;
import com.bu.management.service.AiArtifactService;
import com.bu.management.service.AiRunAccessService;
import com.bu.management.service.ProjectFactAccessGuard;
import com.bu.management.vo.Result;
import jakarta.servlet.http.HttpServletRequest;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Set;
import org.springframework.beans.factory.annotation.Autowired;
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
public class AiRunController {

    private final NightBatchService nightBatchService;

    private final SyncCheckService syncCheckService;

    private final AiRunAccessService runAccessService;

    private final AiInvocationMapper invocationMapper;

    private final ProjectContextProperties properties;

    private final ProjectFactAccessGuard projectAccessGuard;

    private final UserMapper userMapper;

    private final NightRunTargetValidator targetValidator;

    private final NightRunTargetPolicy nightRunTargetPolicy;

    private final CodeTaskRunService codeTaskRunService;

    private final AiGateMapper gateMapper;

    private final AiGateService gateService;

    private final AiArtifactService artifactService;

    @Autowired
    public AiRunController(NightBatchService nightBatchService,
                           SyncCheckService syncCheckService,
                           AiRunAccessService runAccessService,
                           AiInvocationMapper invocationMapper,
                           ProjectContextProperties properties,
                           ProjectFactAccessGuard projectAccessGuard,
                           UserMapper userMapper,
                           NightRunTargetValidator targetValidator,
                           NightRunTargetPolicy nightRunTargetPolicy,
                           CodeTaskRunService codeTaskRunService,
                           AiGateMapper gateMapper,
                           AiGateService gateService,
                           AiArtifactService artifactService) {
        this.nightBatchService = nightBatchService;
        this.syncCheckService = syncCheckService;
        this.runAccessService = runAccessService;
        this.invocationMapper = invocationMapper;
        this.properties = properties;
        this.projectAccessGuard = projectAccessGuard;
        this.userMapper = userMapper;
        this.targetValidator = targetValidator;
        this.nightRunTargetPolicy = nightRunTargetPolicy;
        this.codeTaskRunService = codeTaskRunService;
        this.gateMapper = gateMapper;
        this.gateService = gateService;
        this.artifactService = artifactService;
    }

    /** 向后兼容旧 9 参构造（单测使用）。 */
    public AiRunController(NightBatchService nightBatchService,
                           SyncCheckService syncCheckService,
                           AiRunAccessService runAccessService,
                           AiInvocationMapper invocationMapper,
                           ProjectContextProperties properties,
                           ProjectFactAccessGuard projectAccessGuard,
                           UserMapper userMapper,
                           NightRunTargetValidator targetValidator,
                           NightRunTargetPolicy nightRunTargetPolicy) {
        this(nightBatchService, syncCheckService, runAccessService, invocationMapper, properties,
                projectAccessGuard, userMapper, targetValidator, nightRunTargetPolicy,
                null, null, null, null);
    }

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
        if (!isActiveActor(userId)) {
            return Result.error(401, "登录已失效，请重新登录");
        }
        return Result.success(runAccessService.listVisible(
                userId, projectId, status, kind, bizDate));
    }

    private RunDetail buildRunDetail(Long id, AiRun run) {
        // 结果未知的调用数：这是「可能已经写了」的唯一显式提示，必须出现在运行面上
        Long unknown = invocationMapper.selectCount(Wrappers.<AiInvocation>lambdaQuery()
                .eq(AiInvocation::getRunId, id)
                .in(AiInvocation::getStatus, "STARTED", "UNKNOWN"));
        List<AiGate> gates = gateMapper == null
                ? List.of()
                : gateMapper.selectList(Wrappers.<AiGate>lambdaQuery()
                        .eq(AiGate::getRunId, id)
                        .orderByAsc(AiGate::getId));
        List<AiArtifact> artifacts = artifactService == null
                ? List.of()
                : artifactService.listByRun(id);
        List<AiRunNode> rawNodes = nightBatchService.nodes(id);
        List<AiRunNode> safeNodes = rawNodes == null
                ? List.of()
                : rawNodes.stream().map(AiRunController::sanitizeNode).toList();
        return new RunDetail(run, safeNodes, unknown == null ? 0 : unknown, gates, artifacts);
    }

    /** 运行指标聚合（零新表）：复用 list 的可见范围，days 夹紧至 1..90。 */
    @GetMapping("/api/ai-runs/metrics")
    public Result<AiRunAccessService.RunMetrics> metrics(
            @RequestAttribute("userId") Long userId,
            @RequestParam(defaultValue = "7") int days,
            @RequestParam(required = false) Long projectId) {
        if (!isActiveActor(userId)) {
            return Result.error(401, "登录已失效，请重新登录");
        }
        return Result.success(runAccessService.aggregateMetrics(userId, projectId, days));
    }

    /** run 详情：先校验账号有效，再判范围，再取节点、未知调用数、关联闸门与关联制品。 */
    @GetMapping("/api/ai-runs/{id}")
    public Result<RunDetail> detail(@RequestAttribute("userId") Long userId, @PathVariable Long id) {
        if (!isActiveActor(userId)) {
            return Result.error(401, "登录已失效，请重新登录");
        }
        AiRun run = runAccessService.findVisible(userId, id);
        if (run == null) {
            // 无权访问与不存在使用同一响应，避免通过差异探测他人的 run 是否存在
            return Result.error(404, "run 不存在");
        }
        return Result.success(buildRunDetail(id, run));
    }

    /** run 诊断包导出（JSON）：复用 detail 完全相同的鉴权，敏感字段脱敏截断，制品仅返回元数据。 */
    @GetMapping("/api/ai-runs/{id}/diagnostics")
    public Result<RunDiagnostics> diagnostics(@RequestAttribute("userId") Long userId,
                                              @PathVariable Long id) {
        if (!isActiveActor(userId)) {
            return Result.error(401, "登录已失效，请重新登录");
        }
        AiRun run = runAccessService.findVisible(userId, id);
        if (run == null) {
            // 无权访问与不存在使用同一响应，避免通过差异探测他人的 run 是否存在
            return Result.error(404, "run 不存在");
        }
        return Result.success(buildRunDiagnostics(id, run));
    }

    private RunDiagnostics buildRunDiagnostics(Long id, AiRun run) {
        DiagnosticRun diagnosticRun = new DiagnosticRun(
                run.getId(),
                run.getRunNo(),
                run.getKind(),
                run.getSopCode(),
                run.getSopVersion(),
                run.getProjectId(),
                run.getOwnerUserId(),
                run.getBizDate(),
                run.getTriggerSource(),
                run.getStatus(),
                run.getAttempt(),
                CodeTaskRunService.sanitizeText(run.getSummary(), 1000),
                run.getStartedAt(),
                run.getFinishedAt(),
                durationMs(run.getStartedAt(), run.getFinishedAt()));

        List<AiRunNode> rawNodes = nightBatchService.nodes(id);
        List<DiagnosticNode> nodes = rawNodes == null
                ? List.of()
                : rawNodes.stream()
                        .filter(java.util.Objects::nonNull)
                        .map(n -> new DiagnosticNode(
                                n.getNodeKey(),
                                n.getStatus(),
                                n.getAttempt(),
                                n.getMaxAttempt(),
                                n.getReworkCount(),
                                n.getErrorCode(),
                                CodeTaskRunService.sanitizeErrorMessage(n.getErrorMessage()),
                                CodeTaskRunService.sanitizeText(n.getOutputJson(), 2000),
                                n.getStartedAt(),
                                n.getFinishedAt(),
                                durationMs(n.getStartedAt(), n.getFinishedAt())))
                        .toList();

        List<AiInvocation> rawInvocations = invocationMapper.selectList(
                Wrappers.<AiInvocation>lambdaQuery()
                        .eq(AiInvocation::getRunId, id)
                        .orderByAsc(AiInvocation::getId));
        List<DiagnosticInvocation> invocations = rawInvocations == null
                ? List.of()
                : rawInvocations.stream()
                        .filter(java.util.Objects::nonNull)
                        .map(inv -> new DiagnosticInvocation(
                                inv.getId(),
                                inv.getNodeId(),
                                inv.getAttempt(),
                                inv.getToolName(),
                                inv.getStatus(),
                                inv.getErrorCode(),
                                CodeTaskRunService.sanitizeText(inv.getArgsJson(), 1000),
                                CodeTaskRunService.sanitizeText(inv.getResultJson(), 1500),
                                inv.getStartedAt(),
                                inv.getFinishedAt(),
                                durationMs(inv.getStartedAt(), inv.getFinishedAt())))
                        .toList();

        List<AiGate> rawGates = gateMapper == null
                ? List.of()
                : gateMapper.selectList(Wrappers.<AiGate>lambdaQuery()
                        .eq(AiGate::getRunId, id)
                        .orderByAsc(AiGate::getId));
        List<DiagnosticGate> gates = rawGates == null
                ? List.of()
                : rawGates.stream()
                        .filter(java.util.Objects::nonNull)
                        .map(g -> new DiagnosticGate(
                                g.getId(),
                                g.getNodeId(),
                                g.getStatus(),
                                g.getDecidedBy(),
                                g.getDecidedAt(),
                                CodeTaskRunService.sanitizeText(g.getDecision(), 1000)))
                        .toList();

        List<AiArtifact> rawArtifacts = artifactService == null
                ? List.of()
                : artifactService.listByRun(id);
        List<DiagnosticArtifact> artifacts = rawArtifacts == null
                ? List.of()
                : rawArtifacts.stream()
                        .filter(java.util.Objects::nonNull)
                        .map(a -> new DiagnosticArtifact(
                                a.getId(),
                                a.getKind(),
                                a.getTitle(),
                                a.getStatus(),
                                a.getBranch(),
                                a.getCommitSha(),
                                a.getMrUrl(),
                                CodeTaskRunService.sanitizeText(a.getTestSummary(), 1000)))
                        .toList();

        return new RunDiagnostics(Instant.now().toString(), diagnosticRun, nodes, invocations,
                gates, artifacts);
    }

    /** 取消运行：仅发起人或具备项目写权限/管理员可操作，且仅允许取消 PENDING/RUNNING/WAITING_HUMAN。 */
    @PostMapping("/api/ai-runs/{id}/cancel")
    public Result<RunDetail> cancel(@RequestAttribute("userId") Long userId, @PathVariable Long id) {
        if (!isActiveActor(userId)) {
            return Result.error(401, "登录已失效，请重新登录");
        }
        AiRun run = runAccessService.findVisible(userId, id);
        if (run == null) {
            return Result.error(404, "run 不存在");
        }
        if (!canControlRun(userId, run)) {
            return Result.error(403, "无权取消该运行任务");
        }
        if (codeTaskRunService == null) {
            return Result.error(503, "运行控制服务尚未初始化");
        }
        try {
            AiRun updated = codeTaskRunService.cancelRun(id, userId);
            return Result.success(buildRunDetail(id, updated));
        } catch (SecurityException e) {
            return Result.error(403, e.getMessage());
        } catch (IllegalArgumentException e) {
            return Result.error(400, e.getMessage());
        } catch (IllegalStateException e) {
            return Result.error(409, e.getMessage());
        }
    }

    /** 只读核对 CODE_TASK 远端执行状态（兼容 pi-runner 与历史 LoopForge，严禁自动重派/重跑）。 */
    @PostMapping("/api/ai-runs/{id}/reconcile")
    public Result<RunDetail> reconcile(@RequestAttribute("userId") Long userId, @PathVariable Long id) {
        if (!isActiveActor(userId)) {
            return Result.error(401, "登录已失效，请重新登录");
        }
        AiRun run = runAccessService.findVisible(userId, id);
        if (run == null) {
            return Result.error(404, "run 不存在");
        }
        if (!canControlRun(userId, run)) {
            return Result.error(403, "无权核对该运行任务");
        }
        if (!CodeTaskRunService.KIND_CODE_TASK.equals(run.getKind())) {
            return Result.error(400, "仅 CODE_TASK 支持远端状态核对");
        }
        if (codeTaskRunService == null) {
            return Result.error(503, "云端编码服务尚未初始化");
        }
        try {
            AiRun updated = codeTaskRunService.reconcileRun(id);
            return Result.success(buildRunDetail(id, updated));
        } catch (SecurityException e) {
            return Result.error(403, e.getMessage());
        } catch (IllegalArgumentException e) {
            return Result.error(400, e.getMessage());
        } catch (IllegalStateException e) {
            return Result.error(409, e.getMessage());
        }
    }

    /** 发起云端编码任务（默认两段式：方案过 Gate 再编码）。 */
    @PostMapping("/api/ai-runs/code-tasks")
    @RequirePermission({"project:view"})
    public Result<AiRun> createCodeTask(
            @RequestAttribute("userId") Long actorUserId,
            @RequestBody CodeTaskRunService.CreateCodeTaskRequest body) {
        if (!isActiveActor(actorUserId)) {
            return Result.error(401, "登录已失效，请重新登录");
        }
        if (body == null || body.projectId() == null || body.repoId() == null) {
            return Result.error(400, "projectId 和 repoId 不能为空");
        }
        if (!projectAccessGuard.canWrite(actorUserId, body.projectId())) {
            return Result.error(403, "无权在该项目发起云端编码任务");
        }
        if (codeTaskRunService == null) {
            return Result.error(503, "云端编码服务尚未初始化");
        }
        try {
            return Result.success(codeTaskRunService.startCodeTask(actorUserId, body));
        } catch (SecurityException e) {
            return Result.error(403, e.getMessage());
        } catch (IllegalArgumentException e) {
            return Result.error(400, e.getMessage());
        } catch (IllegalStateException e) {
            return Result.error(409, e.getMessage());
        }
    }

    /** 单条运行闸门审批/打回入口（强校验启用账号、项目写权限与客户端乐观锁快照）。 */
    @PostMapping("/api/ai-runs/{id}/gates/{gateId}/decide")
    public Result<AiGate> decideGate(@RequestAttribute("userId") Long userId,
                                     @PathVariable Long id,
                                     @PathVariable Long gateId,
                                     @RequestBody GateDecideRequest body) {
        if (!isActiveActor(userId)) {
            return Result.error(401, "登录已失效，请重新登录");
        }
        if (body == null) {
            return Result.error(400, "请求体不能为空");
        }
        if (body.expectedAttempt() == null || body.expectedRework() == null) {
            return Result.error(400, "缺少审批版本快照（expectedAttempt/expectedRework），请刷新后重试");
        }
        AiRun run = runAccessService.findVisible(userId, id);
        if (run == null) {
            return Result.error(404, "run 不存在");
        }
        if (run.getProjectId() != null && !projectAccessGuard.canWrite(userId, run.getProjectId())) {
            return Result.error(403, "无权审批该项目的运行闸门");
        }
        if (gateService == null || gateMapper == null) {
            return Result.error(503, "闸门服务尚未初始化");
        }
        AiGate existing = gateMapper.selectById(gateId);
        if (existing == null || !id.equals(existing.getRunId())) {
            return Result.error(404, "闸门不存在或不属于该 run");
        }
        int expectedAttempt = body.expectedAttempt();
        int expectedRework = body.expectedRework();
        try {
            AiGate decided;
            if (body.approve()) {
                decided = gateService.approve(gateId, userId, body.reason(),
                        expectedAttempt, expectedRework);
                if (CodeTaskRunService.KIND_CODE_TASK.equals(run.getKind())
                        && codeTaskRunService != null) {
                    codeTaskRunService.resumeAfterGateApprovedAsync(id);
                }
            } else {
                decided = gateService.reject(gateId, userId, body.reason(), null,
                        expectedAttempt, expectedRework);
                if (CodeTaskRunService.KIND_CODE_TASK.equals(run.getKind())
                        && codeTaskRunService != null) {
                    codeTaskRunService.handleGateRejected(id, body.reason());
                }
            }
            return Result.success(decided);
        } catch (IllegalArgumentException e) {
            return Result.error(400, e.getMessage());
        } catch (IllegalStateException e) {
            return Result.error(409, e.getMessage());
        }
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
            allowedTargets = nightRunTargetPolicy.configuredTargets();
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
            allowedTargets = nightRunTargetPolicy.configuredTargets();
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

    /** 单条闸门审批请求体。 */
    public record GateDecideRequest(boolean approve, String reason, String rejectTo,
                                    Integer expectedAttempt, Integer expectedRework) {
    }

    /** run 详情响应。 */
    public record RunDetail(AiRun run, List<AiRunNode> nodes, long unknownInvocations,
                            List<AiGate> gates, List<AiArtifact> artifacts) {

        /** 向后兼容旧 3 参构造。 */
        public RunDetail(AiRun run, List<AiRunNode> nodes, long unknownInvocations) {
            this(run, nodes, unknownInvocations, List.of(), List.of());
        }
    }

    /** run 诊断包响应（供前端下载为 ai-run-<runNo>-diagnostics.json）。 */
    public record RunDiagnostics(
            String generatedAt,
            DiagnosticRun run,
            List<DiagnosticNode> nodes,
            List<DiagnosticInvocation> invocations,
            List<DiagnosticGate> gates,
            List<DiagnosticArtifact> artifacts) {
    }

    /** 诊断包中的运行基础信息。 */
    public record DiagnosticRun(
            Long id,
            String runNo,
            String kind,
            String sopCode,
            Integer sopVersion,
            Long projectId,
            Long ownerUserId,
            LocalDate bizDate,
            String triggerSource,
            String status,
            Integer attempt,
            String summary,
            LocalDateTime startedAt,
            LocalDateTime finishedAt,
            Long durationMs) {
    }

    /** 诊断包中的节点信息（脱敏截断）。 */
    public record DiagnosticNode(
            String nodeKey,
            String status,
            Integer attempt,
            Integer maxAttempt,
            Integer reworkCount,
            String errorCode,
            String errorMessage,
            String outputSummary,
            LocalDateTime startedAt,
            LocalDateTime finishedAt,
            Long durationMs) {
    }

    /** 诊断包中的工具调用信息（脱敏截断）。 */
    public record DiagnosticInvocation(
            Long id,
            Long nodeId,
            Integer attempt,
            String toolName,
            String status,
            String errorCode,
            String argsSummary,
            String resultSummary,
            LocalDateTime startedAt,
            LocalDateTime finishedAt,
            Long durationMs) {
    }

    /** 诊断包中的闸门审批记录。 */
    public record DiagnosticGate(
            Long id,
            Long nodeId,
            String status,
            Long decidedBy,
            LocalDateTime decidedAt,
            String comment) {
    }

    /** 诊断包中的制品元数据（刻意不含 content 正文，防止敏感信息外泄）。 */
    public record DiagnosticArtifact(
            Long id,
            String kind,
            String title,
            String status,
            String branch,
            String commitSha,
            String mrUrl,
            String testSummary) {
    }

    private static Long durationMs(LocalDateTime startedAt, LocalDateTime finishedAt) {
        if (startedAt == null || finishedAt == null) {
            return null;
        }
        long ms = Duration.between(startedAt, finishedAt).toMillis();
        return ms >= 0L ? ms : null;
    }

    /** 定时触发的正常跳过回执：skipped=true，脚本据此按成功结束。 */
    public record TriggerSkipped(boolean skipped, String message) {
    }

    private boolean isActiveActor(Long userId) {
        if (userId == null) {
            return false;
        }
        User actor = userMapper.selectById(userId);
        return actor != null && Integer.valueOf(1).equals(actor.getStatus());
    }

    private boolean canControlRun(Long userId, AiRun run) {
        if (userId == null || run == null) {
            return false;
        }
        if (userId.equals(run.getOwnerUserId())) {
            return true;
        }
        if (run.getProjectId() == null) {
            return false;
        }
        return projectAccessGuard.canWrite(userId, run.getProjectId())
                || projectAccessGuard.isProjectManager(userId, run.getProjectId());
    }

    private static AiRunNode sanitizeNode(AiRunNode src) {
        if (src == null) {
            return null;
        }
        String sanitized = CodeTaskRunService.sanitizeErrorMessage(src.getErrorMessage());
        if (java.util.Objects.equals(sanitized, src.getErrorMessage())) {
            return src;
        }
        AiRunNode copy = new AiRunNode();
        copy.setId(src.getId());
        copy.setRunId(src.getRunId());
        copy.setNodeKey(src.getNodeKey());
        copy.setSeq(src.getSeq());
        copy.setExecutorKind(src.getExecutorKind());
        copy.setStatus(src.getStatus());
        copy.setAttempt(src.getAttempt());
        copy.setMaxAttempt(src.getMaxAttempt());
        copy.setReworkCount(src.getReworkCount());
        copy.setEpoch(src.getEpoch());
        copy.setDeps(src.getDeps());
        copy.setGateRequired(src.getGateRequired());
        copy.setExecutorSessionId(src.getExecutorSessionId());
        copy.setInputJson(src.getInputJson());
        copy.setOutputJson(src.getOutputJson());
        copy.setErrorCode(src.getErrorCode());
        copy.setErrorMessage(sanitized);
        copy.setStartedAt(src.getStartedAt());
        copy.setFinishedAt(src.getFinishedAt());
        return copy;
    }

    /** 手动入口与定时入口共用共享执行人规则；返回 null 表示通过。 */
    private Result<AiRun> validateNightRunTarget(Long userId, Long projectId,
                                                 User preloadedUser) {
        NightRunTargetValidator.TargetCheck check =
                targetValidator.validate(userId, projectId, preloadedUser);
        return check.allowed() ? null : Result.error(check.errorCode(), check.message());
    }

    private boolean tokenOk(HttpServletRequest request) {
        String expected = properties.getToken();
        if (!nightRunTargetPolicy.tokenConfigured() || !StringUtils.hasText(expected)) {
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

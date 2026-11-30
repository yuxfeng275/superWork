package com.bu.management.orchestration;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.bu.management.entity.AiRun;
import com.bu.management.entity.AiRunNode;
import com.bu.management.entity.AiArtifact;
import com.bu.management.entity.AiBrief;
import com.bu.management.entity.Project;
import com.bu.management.entity.ProjectFact;
import com.bu.management.entity.AiInvocation;
import com.bu.management.mapper.AiArtifactMapper;
import com.bu.management.mapper.AiInvocationMapper;
import com.bu.management.mapper.AiBriefMapper;
import com.bu.management.mapper.AiRunNodeMapper;
import com.bu.management.mapper.ProjectMapper;
import com.bu.management.service.AutomationRunService;
import com.bu.management.service.ProjectBriefService;
import com.bu.management.service.ProjectFactService;
import com.bu.management.service.WorklogComplianceService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.List;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

/**
 * 夜间批的最小 SOP：事实 → 制品 → 晨报。
 *
 * <p>这是「编排内核」第一次真正跑起来：run 由合拍建、节点按依赖推进、每个节点交一个执行器去干、
 * 失败不让整批归零。SOP 目前写在代码里（{@link #NODES}），等 {@code ai_sop_version} 的图编辑上线后
 * 再由配置驱动——先保证链路跑通，再谈可编辑。
 *
 * <p>三条硬规则落在实现里：
 * <ol>
 *   <li>没有事实就不派活（facts 节点为空 → 整个 run 记为 PARTIAL，不产出空制品）；</li>
 *   <li>依赖前驱的节点在前驱失败时保持 PENDING，不伪造成成功或 BRIEF_LOCKED；</li>
 *   <li>产出口径由节点声明（PLAN / NIGHT_BRIEF），不再由服务层的公共提示词硬编码。</li>
 * </ol>
 *
 * @author BU Team
 * @since 2026-11-21
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class NightBatchService {

    /** 夜间批固定用的 SOP 编码与版本。 */
    public static final String SOP_CODE = "night-brief";

    public static final int SOP_VERSION = 1;

    /**
     * 正常无工作：不在夜间窗口或当天不是工作日。
     *
     * <p>这是计划性跳过，不是失败：内部触发入口返回 200 + skipped 回执，
     * 让每日 22:00 的 cron 在普通周末安静结束，同时不建 run、不派模型。
     */
    public static class NoWorkException extends IllegalStateException {
        public NoWorkException(String message) {
            super(message);
        }
    }

    /** 节点定义：key + 执行器 + 产出模式 + 提示词。 */
    record NodeSpec(String key, int seq, String executorKind, AutomationRunService.Mode mode,
                    String title, String prompt) {
    }

    static final List<NodeSpec> NODES = List.of(
            new NodeSpec("facts", 1, "none", AutomationRunService.Mode.CHECK, "读取项目事实",
                    "读取目标项目最近 3 天的事实，列出可用于今晚产出的候选（每条给 factId）。"),
            new NodeSpec("draft", 2, "sidecar", AutomationRunService.Mode.PLAN, "产出待评审方案",
                    "基于本轮取到的事实，产出一份最值得推进的待评审方案（PLAN）。"
                            + "证据只允许来自 project_facts 返回的 factId；没有证据就不要产出。"),
            new NodeSpec("brief", 3, "sidecar", AutomationRunService.Mode.NIGHT_BRIEF, "写次日晨报",
                    "把今晚的结果写成给当前用户的晨报（最多 3 条，每条带 title/why/links）。"));

    private final AiRunService runService;

    private final AiRunNodeMapper nodeMapper;

    private final ProjectFactService factService;

    private final AutomationRunService automationRunService;

    private final AiArtifactMapper artifactMapper;

    private final AiBriefMapper briefMapper;

    private final AiInvocationMapper invocationMapper;

    private final ProjectMapper projectMapper;

    private final AiGateService gateService;

    /** 上海业务时钟：业务日、证据窗口和晨报日期都不跟宿主 JVM 默认时区走。 */
    private final Clock clock;

    /** 既有工作日历入口（表内有行按行覆写，无行周一至周五）。 */
    private final WorklogComplianceService worklogComplianceService;

    /** 一次 run 的核准晨报日期：首轮写入 ai_run_node.input_json，后续统一读取。 */
    private final NightBriefDateStore nightBriefDateStore;

    /** 解析 MySQL JSON 列回读文本，不能依赖冒号后的空格排版。 */
    private final ObjectMapper objectMapper;

    /** 直接审批回调与自动恢复共用同一个授权判定；已保存的 APPROVED 也不能绕过当前授权。 */
    private final NightRunAuthorizationService authorizationService;

    /** 定时夜批锚点：既定流程常量，避免后端与外部 cron 各配一份漂移。 */
    static final LocalTime BATCH_ANCHOR = LocalTime.of(22, 0);

    /** 夜间窗口结束：与既有 07:00 晨报补发交接点对齐，07:00 起不再追认前一晚。 */
    static final LocalTime NIGHT_WINDOW_END = LocalTime.of(7, 0);

    /**
     * 节点级闸门开关：默认关。打开后 draft 产完制品会停在 WAITING_HUMAN，
     * 等人批准再由 {@link #resumeAfterGate(Long)} 续跑晨报节点。
     *
     * <p>为什么默认关：它会让 run 停在等人状态，直接拉低「夜间自动跑完」的成功率口径。
     * 稳定窗口期间先关，等指标与审批时效有数了再按项目逐步打开。
     */
    @Value("${ai.night.gate-enabled:false}")
    private boolean gateEnabled;

    /**
     * 触发一次夜间批（幂等）：同 kind+sop+项目+身份+业务日只跑一次。
     *
     * @param ownerUserId 以谁的身份跑（必须是真实成员）
     * @param bizDate     业务日；为空时按上海夜间窗口推导本次计划的夜晚
     */
    public AiRun run(Long ownerUserId, Long projectId, LocalDate bizDate, String triggerSource) {
        if (ownerUserId == null) {
            throw new IllegalArgumentException("ownerUserId 不能为空（夜间任务必须按成员身份运行）");
        }
        LocalDate day = resolveBusinessDate(bizDate, triggerSource);
        AiRun run = runService.createOrGet(new AiRunService.CreateRun(
                "NIGHT_BATCH", SOP_CODE, SOP_VERSION, projectId, ownerUserId, day, triggerSource));
        if (RunStatus.SUCCEEDED.name().equals(run.getStatus())
                || RunStatus.PARTIAL.name().equals(run.getStatus())
                || RunStatus.FAILED.name().equals(run.getStatus())
                || RunStatus.CANCELLED.name().equals(run.getStatus())
                || RunStatus.RUNNING.name().equals(run.getStatus())
                || RunStatus.WAITING_HUMAN.name().equals(run.getStatus())) {
            // 已跑过或正在跑：直接返回，不再派活（幂等的下半句）
            log.info("夜间批已存在，跳过：runId={} status={}", run.getId(), run.getStatus());
            return run;
        }
        return execute(run, ownerUserId, projectId, 0, AiRunService.ClaimMode.NORMAL);
    }

    /**
     * 没有显式业务日时：定时 AUTOLOOP 只认「本次计划的夜晚」，手工 API 仍取上海今天。
     *
     * <p>定时规则是 22:00 之后算当天，次日 07:00 前算前一晚。关键是<b>不做无限向前回退</b>：
     * 周一凌晨遇到上周五的陈旧规则时，候选业务日是周日；周日不是工作日就明确跳过，
     * 不能把这次触发改写成上周五的补跑。确需补旧日必须显式传 bizDate。
     */
    LocalDate resolveBusinessDate(LocalDate bizDate, String triggerSource) {
        if (bizDate != null) {
            return bizDate;
        }
        LocalDateTime now = LocalDateTime.now(clock);
        LocalDate today = now.toLocalDate();
        // 只有定时 AUTOLOOP 使用夜间窗口；手工 API 无日期时仍是上海今天。
        if (!"AUTOLOOP".equalsIgnoreCase(triggerSource)) {
            return today;
        }
        LocalTime time = now.toLocalTime();
        LocalDate candidate;
        if (!time.isBefore(BATCH_ANCHOR)) {
            // 正常 22:00 及其后的当晚。
            candidate = now.toLocalDate();
        } else if (time.isBefore(NIGHT_WINDOW_END)) {
            // 合理跨午夜：次日 00:00-07:00 承接前一自然日。
            candidate = now.toLocalDate().minusDays(1);
        } else {
            throw new NoWorkException("当前不在夜间批窗口（" + BATCH_ANCHOR
                    + " 至次日 " + NIGHT_WINDOW_END + "），未发起夜间批");
        }
        if (!worklogComplianceService.isWorkday(candidate)) {
            throw new NoWorkException("业务日 " + candidate + " 不是工作日，未发起夜间批");
        }
        return candidate;
    }

    /**
     * 闸门通过后继续跑剩下的节点。
     *
     * @return 续跑后的 run；不是等待人工（或审批半途 RUNNING）的 run 直接原样返回
     */
    public AiRun resumeAfterGate(Long runId) {
        AiRun run = runService.require(runId);
        if (!RunStatus.WAITING_HUMAN.name().equals(run.getStatus())
                && !RunStatus.RUNNING.name().equals(run.getStatus())) {
            return run;
        }
        String denial = authorizationService.denial(run);
        if (denial != null) {
            throw new IllegalStateException(denial);
        }
        int fromSeq = approvedContinuationPrefix(runId);
        return execute(run, run.getOwnerUserId(), run.getProjectId(), fromSeq, AiRunService.ClaimMode.APPROVED);
    }

    /**
     * 审批续跑只跳过连续、成功且未厘清调用为零的前缀。
     * 一旦前面出现 PENDING/READY，后续只能是 PENDING/READY；出现已成功节点说明历史状态跳过了依赖，
     * 出现 FAILED/UNKNOWN/WAITING_GATE/RUNNING 则不能自动接续。异常在领取前抛出，避免任何后继模型。
     */
    private int approvedContinuationPrefix(Long runId) {
        int lastSucceeded = 0;
        boolean gap = false;
        for (NodeSpec spec : NODES) {
            AiRunNode node = node(runId, spec.key());
            String status = node.getStatus();
            boolean succeeded = NodeStatus.SUCCEEDED.name().equals(status);
            if (!gap && succeeded) {
                if (hasUnresolvedInvocation(runId, node.getId())) {
                    throw new IllegalStateException(
                            "审批续跑拒绝：成功节点存在未厘清调用：" + spec.key());
                }
                lastSucceeded = spec.seq();
                continue;
            }
            if (!gap) {
                if (!NodeStatus.PENDING.name().equals(status)
                        && !NodeStatus.READY.name().equals(status)) {
                    throw new IllegalStateException(
                            "审批续跑拒绝：前序节点未完成或状态异常：" + spec.key() + "=" + status);
                }
                gap = true;
                continue;
            }
            if (!NodeStatus.PENDING.name().equals(status)
                    && !NodeStatus.READY.name().equals(status)) {
                throw new IllegalStateException(
                        "审批续跑拒绝：前序节点未完成但后续节点状态异常：" + spec.key() + "=" + status);
            }
        }
        return lastSucceeded;
    }

    /**
     * 审批已落但进程在接续前崩溃：只推进有已批准 gate 证据的 WAITING_HUMAN 半途，
     * 再走与人工回调完全相同的 APPROVED 领取；真正模型/业务写入仍受租约和节点条件保护。
     */
    public AiRun resumeApprovedGate(Long runId) {
        AiRun run = runService.require(runId);
        if (!"NIGHT_BATCH".equals(run.getKind())
                || !RunStatus.WAITING_HUMAN.name().equals(run.getStatus())) {
            return run;
        }
        if (!gateService.finalizeApprovedNightGate(runId)) {
            return run;
        }
        return resumeAfterGate(runId);
    }

    /**
     * 过期 RUNNING 恢复入口：只沿用已有 run/节点/业务日，不创建旧业务日 run。
     */
    public AiRun recoverExpired(Long runId) {
        AiRun run = runService.require(runId);
        if (!"NIGHT_BATCH".equals(run.getKind())) {
            return run;
        }
        return execute(run, run.getOwnerUserId(), run.getProjectId(), 0,
                AiRunService.ClaimMode.RECOVERY);
    }

    private AiRun execute(AiRun run, Long ownerUserId, Long projectId, int startSeq,
                          AiRunService.ClaimMode claimMode) {
        LocalDate bizDate = run.getBizDate();
        if (bizDate == null) {
            throw new IllegalStateException("run 缺少业务日，拒绝执行夜间批：" + run.getId());
        }
        // 既有三天窗口：业务日及前两日。上界是业务日结束，补跑/跨午夜不吸收之后的新事实。
        LocalDateTime factSince = bizDate.minusDays(2).atStartOfDay();
        LocalDateTime factUntil = bizDate.plusDays(1).atStartOfDay();

        String originalStatus = run.getStatus();
        AiRunService.ClaimResult claim = runService.claimForExecution(
                run.getId(), "night-batch", Duration.ofMinutes(30), claimMode);
        if (!claim.acquired()) {
            // 并发/已完成后正常复用实际记录，不重复执行。
            return claim.run();
        }
        AiRun claimed = claim.run();
        int epoch = claimed.getEpoch() == null ? 0 : claimed.getEpoch();
        LocalDate briefDate;
        List<ProjectFact> visibleFacts;
        boolean factsEmpty;
        try {
            ensureNodes(run.getId(), epoch);
            // 在本次租约内一次性核准晨报日期；恢复/回调只读这个持久化值。
            briefDate = nightBriefDateStore.ensure(run.getId(), bizDate, epoch);
            // 与 project_facts 夜间回调共用同一条件：只让项目可分享的文件事实进入夜间候选。
            visibleFacts = factService.queryForNightUsable(
                    ownerUserId, projectId, factSince, factUntil, 50);
            factsEmpty = visibleFacts.isEmpty();
        } catch (RuntimeException e) {
            // 已领取的 run 不能停在 RUNNING：按本代 epoch 释放回原状态，下次同键可重新领取。
            throw failInitialization(run.getId(), epoch, originalStatus, e);
        }

        boolean anyFailure = false;
        // 本次实际执行看到的直接前驱结果；只在本轮刚完成/失败后更新，保持与真实派发顺序一致。
        boolean previousSucceeded = startSeq > 0;

        for (NodeSpec spec : NODES) {
            if (spec.seq() <= startSeq) {
                // 审批续跑跳过成功节点，但成功节点之后仍若有未厘清调用，不能被后续节点替代核对。
                AiRunNode completed = node(run.getId(), spec.key());
                if (hasUnresolvedInvocation(run.getId(), completed.getId())) {
                    anyFailure = true;
                    break;
                }
                previousSucceeded = true;
                continue;
            }
            AiRunNode node = node(run.getId(), spec.key());
            try {
                if (claimMode == AiRunService.ClaimMode.RECOVERY) {
                    RecoveryDecision recovery = recoveryDecision(run, node, spec, epoch);
                    if (recovery == RecoveryDecision.DONE) {
                        previousSucceeded = true;
                        continue;
                    }
                    if (recovery == RecoveryDecision.WAITING) {
                        runService.finishRun(run.getId(), epoch, RunStatus.WAITING_HUMAN,
                                "恢复发现待审批节点，保持等待人工");
                        return runService.require(run.getId());
                    }
                    if (recovery == RecoveryDecision.BLOCKED) {
                        anyFailure = true;
                        break;
                    }
                    node = node(run.getId(), spec.key());
                }
                // 审批续跑会拿到新的 run epoch；仅实际要处理的 PENDING/READY 节点
                // 在本次有效 claim 下 CAS 采纳新 epoch，已完成的节点保持原样。
                node = adoptPendingNodeEpoch(node, epoch);
                if (!Objects.equals(node.getEpoch(), epoch)) {
                    log.warn("节点 epoch 不属于本次 claim，旧执行器放弃处理：run={} node={} claimEpoch={} nodeEpoch={}",
                            run.getId(), node.getNodeKey(), epoch, node.getEpoch());
                    return runService.require(run.getId());
                }
                // 三入口统一的启动前对账：当前节点已有 STARTED/UNKNOWN 时，不能把它当成未执行。
                if (hasUnresolvedInvocation(run.getId(), node.getId())) {
                    runService.markRecoveredUnknown(run.getId(), node.getId(), epoch,
                            "启动前发现未厘清的工具调用，需核对后再决定重试");
                    anyFailure = true;
                    break;
                }
                if (spec.seq() > 1 && factsEmpty) {
                    runService.markNodeReady(node.getId(), node.getEpoch());
                    runService.finishNode(node.getId(), node.getEpoch(), NodeStatus.FAILED,
                            null, "NO_FACTS", "项目近 3 天没有事实，按「无证据不派活」跳过");
                    anyFailure = true;
                    previousSucceeded = false;
                    continue;
                }
                // 只有前置已成功、确实允许进入 brief 时才检查“已送达”保护；
                // 前置失败时 brief 从未获准启动，保持 PENDING，不能改记 BRIEF_LOCKED。
                if (spec.seq() > 1 && !previousSucceeded) {
                    log.warn("前驱节点未成功，保留待启动节点：run={} node={}", run.getId(), spec.key());
                    anyFailure = true;
                    break;
                }
                if ("brief".equals(spec.key()) && briefDelivered(ownerUserId, projectId,
                        briefDate)) {
                    runService.markNodeReady(node.getId(), node.getEpoch());
                    runService.finishNode(node.getId(), node.getEpoch(), NodeStatus.FAILED,
                            null, "BRIEF_LOCKED", "次日晨报已分发，夜间批不再覆盖");
                    anyFailure = true;
                    previousSucceeded = false;
                    continue;
                }
                runService.markNodeReady(node.getId(), node.getEpoch());
                AiRunNode running = runService.startNode(node.getId(), node.getEpoch(),
                        node.getExecutorSessionId());
                String summary;
                if ("none".equals(spec.executorKind())) {
                    // 纯查询节点：不需要模型，直接给结论（也避免为「读事实」付一次模型钱）
                    summary = "事实条数=" + visibleFacts.size();
                } else {
                    AutomationRunService.RunResult result = automationRunService.run(
                            ownerUserId, projectId, spec.title(), spec.prompt(), spec.mode(), null,
                            run.getId(), running.getId(),
                            running.getAttempt() == null ? 1 : running.getAttempt(),
                            bizDate, briefDate);
                    summary = truncate(result.text());
                    if (!result.ok()) {
                        throw new IllegalStateException(result.error());
                    }
                }
                if ("draft".equals(spec.key()) && !artifactSince(projectId, running.getStartedAt())) {
                    throw new IllegalStateException("节点没有产出任何制品（模型可能因缺少证据而放弃）");
                }
                ApprovedBriefWrite approvedBriefWrite = null;
                if ("brief".equals(spec.key())) {
                    // 只认本次 run/节点/尝试里服务端记录成功了的 save_daily_brief；
                    // 同日已有手写晨报不能证明模型真的写过。
                    approvedBriefWrite = successfulBriefWrite(
                            run.getId(), running.getId(),
                            running.getAttempt() == null ? 1 : running.getAttempt());
                    if (approvedBriefWrite == null) {
                        throw new IllegalStateException("节点没有写出晨报（缺少成功写入记录）");
                    }
                    AiBrief approvedBrief = briefMapper.selectById(approvedBriefWrite.briefId());
                    if (approvedBrief == null
                            || !Objects.equals(approvedBrief.getUserId(), ownerUserId)
                            || !Objects.equals(approvedBrief.getProjectId(), projectId)
                            || !Objects.equals(approvedBrief.getBriefDate(), briefDate)
                            || !approvedBriefWrite.contentSha256().equals(
                                    ProjectBriefService.contentSha256(approvedBrief.getContent()))) {
                        throw new IllegalStateException("节点写出的晨报与本次核准日期/正文不一致");
                    }
                }
                // 有「结果未知」的调用时不能记成功、也不能先建新闸：可能已经写入业务数据，必须人工核对。
                long unknown = unknownInvocations(run.getId(), running.getId());
                if (unknown > 0) {
                    AiRunNode unknownPatch = new AiRunNode();
                    unknownPatch.setId(running.getId());
                    unknownPatch.setStatus(NodeStatus.UNKNOWN.name());
                    unknownPatch.setOutputJson("{\"summary\":\"" + escape(summary) + "\"}");
                    unknownPatch.setErrorCode("UNKNOWN_OUTCOME");
                    unknownPatch.setErrorMessage(unknown + " 次工具调用结果未知，需核对后再决定是否重跑");
                    unknownPatch.setFinishedAt(LocalDateTime.now());
                    var unknownUpdate = Wrappers.<AiRunNode>lambdaUpdate()
                            .eq(AiRunNode::getId, running.getId())
                            .eq(AiRunNode::getEpoch, running.getEpoch());
                    appendActiveRunCondition(unknownUpdate, run.getId(), epoch);
                    nodeMapper.update(unknownPatch, unknownUpdate);
                    anyFailure = true;
                    // 未决副作用必须先核对，不能继续派发依赖它的后继节点。
                    break;
                }
                Long managerId = projectManager(projectId);
                if (gateEnabled && "draft".equals(spec.key()) && managerId != null) {
                    // 节点暂停、待审批 gate、run 暂停三写同事务；零行/旧代/失效租约不得插 gate。
                    gateService.requestNightGateAndPause(run.getId(), running.getId(), epoch,
                            running.getAttempt() == null ? 1 : running.getAttempt(),
                            managerId, "夜间产出已就绪，请确认后继续写晨报",
                            LocalDateTime.now().plusDays(1),
                            "{\"summary\":\"" + escape(summary) + "\"}");
                    return runService.require(run.getId());
                }
                String outputJson = "{\"summary\":\"" + escape(summary) + "\""
                        + (approvedBriefWrite == null ? ""
                        : ",\"briefId\":" + approvedBriefWrite.briefId()
                        + ",\"briefSha256\":\"" + approvedBriefWrite.contentSha256() + "\"")
                        + "}";
                runService.finishNode(running.getId(), running.getEpoch(), NodeStatus.SUCCEEDED,
                        outputJson, null, null);
                previousSucceeded = true;
            } catch (Exception e) {
                anyFailure = true;
                previousSucceeded = false;
                log.warn("夜间批节点失败 run={} node={}：{}", run.getId(), spec.key(), e.getMessage());
                failQuietly(node.getId(), epoch, e.getMessage());
            }
        }

        RunStatus status = anyFailure ? RunStatus.PARTIAL : RunStatus.SUCCEEDED;
        String summary = anyFailure
                ? claimMode == AiRunService.ClaimMode.RECOVERY
                    ? "恢复停止：存在失败/未知或未厘清节点"
                    : "部分节点失败，产物已进评审队列"
                : claimMode == AiRunService.ClaimMode.RECOVERY ? "恢复完成" : "夜间批完成";
        return runService.finishRun(run.getId(), epoch, status, summary);
    }

    private enum RecoveryDecision { RUN, DONE, WAITING, BLOCKED }

    /**
     * 恢复时按持久化节点状态/依赖裁决：成功节点保留；运行中断的模型节点先 UNKNOWN；
     * 纯查询节点可安全重做；等待审批保持等待；失败/未知阻断后续自动派发。
     */
    private RecoveryDecision recoveryDecision(AiRun run, AiRunNode node, NodeSpec spec, int epoch) {
        String status = node.getStatus();
        if (NodeStatus.SUCCEEDED.name().equals(status)) {
            // 成功节点之后仍若有 STARTED/UNKNOWN 记录，说明还有一个动作没有核对完；
            // 不能把后续节点当作“已经证明无副作用”的替代。
            return hasUnresolvedInvocation(run.getId(), node.getId())
                    ? RecoveryDecision.BLOCKED : RecoveryDecision.DONE;
        }
        if (NodeStatus.WAITING_GATE.name().equals(status)) {
            int attempt = node.getAttempt() == null ? 0 : node.getAttempt();
            int rework = node.getReworkCount() == null ? 0 : node.getReworkCount();
            if (gateService.hasPendingGate(run.getId(), node.getId())) {
                // 仍待人是正常状态；即使有未决调用也不能把它改写成失败/未知。
                runService.adoptWaitingGateEpoch(run.getId(), node.getId(), epoch);
                return RecoveryDecision.WAITING;
            }
            if (hasUnresolvedInvocation(run.getId(), node.getId())) {
                // 已有批准留痕但同节点仍有未厘清副作用：保留 gate/节点，阻断后继自动派发。
                return RecoveryDecision.BLOCKED;
            }
            if (gateService.hasApprovedGateForNode(run.getId(), node.getId(), attempt, rework)) {
                // 历史中断可能留下 APPROVED gate + WAITING_GATE 节点；只补节点状态，不重制决策。
                runService.adoptWaitingGateEpoch(run.getId(), node.getId(), epoch);
                runService.finishNode(node.getId(), epoch, NodeStatus.SUCCEEDED,
                        node.getOutputJson(), null, null);
                return RecoveryDecision.DONE;
            }
            return RecoveryDecision.BLOCKED;
        }
        if (NodeStatus.FAILED.name().equals(status)
                || NodeStatus.UNKNOWN.name().equals(status)
                || NodeStatus.CANCELLED.name().equals(status)) {
            return RecoveryDecision.BLOCKED;
        }
        if (NodeStatus.RUNNING.name().equals(status)) {
            if ("none".equals(spec.executorKind())) {
                runService.recoverReentrantNode(run.getId(), node.getId(), epoch);
                return RecoveryDecision.RUN;
            }
            runService.markRecoveredUnknown(run.getId(), node.getId(), epoch,
                    "恢复发现模型节点中断，可能已产生外部/付费调用，需核对后再决定重试");
            return RecoveryDecision.BLOCKED;
        }
        if (hasUnresolvedInvocation(run.getId(), node.getId())) {
            runService.markRecoveredUnknown(run.getId(), node.getId(), epoch,
                    "恢复发现未厘清的工具调用，需核对后再决定重试");
            return RecoveryDecision.BLOCKED;
        }
        if (!dependenciesSucceeded(run.getId(), spec)) {
            return RecoveryDecision.BLOCKED;
        }
        return RecoveryDecision.RUN;
    }

    private boolean dependenciesSucceeded(Long runId, NodeSpec spec) {
        if (spec.seq() <= 1) {
            return true;
        }
        AiRunNode previous = node(runId, NODES.get(spec.seq() - 2).key());
        return NodeStatus.SUCCEEDED.name().equals(previous.getStatus());
    }

    private boolean hasUnresolvedInvocation(Long runId, Long nodeId) {
        Long count = invocationMapper.selectCount(Wrappers.<AiInvocation>lambdaQuery()
                .eq(AiInvocation::getRunId, runId)
                .eq(AiInvocation::getNodeId, nodeId)
                .in(AiInvocation::getStatus, "STARTED", "UNKNOWN"));
        return count != null && count > 0;
    }

    /** 只给审批续跑实际要处理的 PENDING/READY 节点采纳本次 claim 的新 epoch。 */
    private AiRunNode adoptPendingNodeEpoch(AiRunNode node, int epoch) {
        if (Objects.equals(node.getEpoch(), epoch)
                || (node.getEpoch() != null && node.getEpoch() > epoch)) {
            return node;
        }
        if (!NodeStatus.PENDING.name().equals(node.getStatus())
                && !NodeStatus.READY.name().equals(node.getStatus())) {
            return node;
        }
        var update = Wrappers.<AiRunNode>lambdaUpdate()
                .eq(AiRunNode::getId, node.getId())
                .in(AiRunNode::getStatus, NodeStatus.PENDING.name(), NodeStatus.READY.name());
        appendActiveRunCondition(update, node.getRunId(), epoch);
        if (node.getEpoch() == null) {
            update.isNull(AiRunNode::getEpoch);
        } else {
            update.eq(AiRunNode::getEpoch, node.getEpoch());
        }
        AiRunNode patch = new AiRunNode();
        patch.setId(node.getId());
        patch.setEpoch(epoch);
        int rows = nodeMapper.update(patch, update);
        if (rows == 0) {
            throw new IllegalStateException("节点 epoch 采纳失败（状态已变化）：" + node.getId());
        }
        node.setEpoch(epoch);
        return node;
    }

    /** 建节点（幂等）：靠 uk_node 唯一键兜底，重复插入直接跳过。 */
    private void ensureNodes(Long runId, int epoch) {
        for (NodeSpec spec : NODES) {
            AiRunNode node = new AiRunNode();
            node.setRunId(runId);
            node.setNodeKey(spec.key());
            node.setSeq(spec.seq());
            node.setExecutorKind(spec.executorKind());
            node.setStatus(NodeStatus.PENDING.name());
            node.setAttempt(0);
            node.setMaxAttempt(2);
            node.setReworkCount(0);
            node.setEpoch(epoch);
            node.setDeps(spec.seq() == 1 ? "[]" : "[\"" + NODES.get(spec.seq() - 2).key() + "\"]");
            node.setGateRequired(0);
            try {
                nodeMapper.insert(node);
            } catch (org.springframework.dao.DuplicateKeyException e) {
                log.debug("节点已存在，跳过：run={} node={}", runId, spec.key());
            }
        }
    }

    private AiRunNode node(Long runId, String key) {
        AiRunNode node = nodeMapper.selectOne(Wrappers.<AiRunNode>lambdaQuery()
                .eq(AiRunNode::getRunId, runId)
                .eq(AiRunNode::getNodeKey, key)
                .last("limit 1"));
        if (node == null) {
            throw new IllegalStateException("节点缺失：" + key);
        }
        return node;
    }

    /** 节点直写也必须同时证明 run 仍是本代 RUNNING 且租约有效。 */
    private void appendActiveRunCondition(
            com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper<AiRunNode> update,
            Long runId, int epoch) {
        if (runId == null) {
            update.apply("1 = 0");
            return;
        }
        update.apply("EXISTS (SELECT 1 FROM ai_run r WHERE r.id = {0} AND r.epoch = {1} "
                        + "AND r.status = 'RUNNING' AND r.lease_expires_at IS NOT NULL "
                        + "AND r.lease_expires_at > {2})",
                runId, epoch, LocalDateTime.now());
    }

    /** 失败也要落状态：节点可能已经 RUNNING，直接改 FAILED；未开跑的置 FAILED 同样合法。 */
    private void failQuietly(Long nodeId, Integer expectedEpoch, String message) {
        try {
            AiRunNode node = nodeMapper.selectById(nodeId);
            if (node == null || NodeStatus.FAILED.name().equals(node.getStatus())) {
                return;
            }
            AiRunNode patch = new AiRunNode();
            patch.setId(nodeId);
            patch.setStatus(NodeStatus.FAILED.name());
            patch.setErrorCode("NODE_FAILED");
            patch.setErrorMessage(truncate(message));
            patch.setFinishedAt(LocalDateTime.now());
            var update = Wrappers.<AiRunNode>lambdaUpdate()
                    .eq(AiRunNode::getId, nodeId);
            if (node.getRunId() != null && expectedEpoch != null) {
                appendActiveRunCondition(update, node.getRunId(), expectedEpoch);
            }
            if (expectedEpoch == null) {
                update.isNull(AiRunNode::getEpoch);
            } else {
                update.eq(AiRunNode::getEpoch, expectedEpoch);
            }
            nodeMapper.update(patch, update);
        } catch (Exception e) {
            log.error("节点状态落库失败 node={}：{}", nodeId, e.getMessage());
        }
    }

    /**
     * 领到 run 后的初始化失败：只释放本代租约，恢复到进入 execute 前的状态。
     *
     * <p>首次启动恢复 PENDING，审批续跑恢复 WAITING_HUMAN；不把任意 FAILED 改成可重跑。
     * UPDATE 失败（旧 epoch/已被接管/非 RUNNING）时不覆盖现任租约，只返回稳定错误。
     */
    private IllegalStateException failInitialization(Long runId, int epoch, String originalStatus,
                                                       RuntimeException cause) {
        String message = "夜间批初始化失败，可稍后重试";
        RunStatus restore;
        if (RunStatus.WAITING_HUMAN.name().equals(originalStatus)) {
            restore = RunStatus.WAITING_HUMAN;
        } else if (RunStatus.PENDING.name().equals(originalStatus)) {
            restore = RunStatus.PENDING;
        } else {
            restore = null;
        }
        if (RunStatus.RUNNING.name().equals(originalStatus)) {
            try {
                boolean released = runService.releaseRecoveryLease(runId, epoch, "night-batch", message);
                if (!released) {
                    log.error("夜间批恢复初始化失败但本代租约已变化 run={} epoch={}", runId, epoch);
                }
            } catch (RuntimeException releaseError) {
                log.error("夜间批恢复初始化失败且释放租约异常 run={} epoch={}: {}",
                        runId, epoch, releaseError.getMessage());
                cause.addSuppressed(releaseError);
            }
        } else if (restore == null) {
            log.error("夜间批初始化失败但原状态不可释放 run={} epoch={} status={}",
                    runId, epoch, originalStatus);
        } else {
            try {
                boolean released = runService.releaseInitializationFailure(
                        runId, epoch, "night-batch", restore, message);
                if (!released) {
                    log.error("夜间批初始化失败但本代租约已变化，未覆盖现任状态 run={} epoch={}",
                            runId, epoch);
                }
            } catch (RuntimeException releaseError) {
                log.error("夜间批初始化失败且释放租约异常 run={} epoch={}: {}",
                        runId, epoch, releaseError.getMessage());
                cause.addSuppressed(releaseError);
            }
        }
        log.warn("夜间批初始化失败 run={} epoch={}: {}", runId, epoch, cause.getMessage());
        return new IllegalStateException(message, cause);
    }

    /** 本次真实调用记录绑定的晨报行 id + 正文版本指纹。 */
    record ApprovedBriefWrite(Long briefId, String contentSha256) {
    }

    /** 本次 instrumented 运行里成功写入晨报的真实 id/正文指纹；缺一不可。 */
    private ApprovedBriefWrite successfulBriefWrite(Long runId, Long nodeId, int attempt) {
        List<AiInvocation> rows = invocationMapper.selectList(Wrappers.<AiInvocation>lambdaQuery()
                .eq(AiInvocation::getRunId, runId)
                .eq(AiInvocation::getNodeId, nodeId)
                .eq(AiInvocation::getAttempt, attempt)
                .eq(AiInvocation::getToolName, "save_daily_brief")
                .in(AiInvocation::getStatus, "SUCCEEDED", "REPLAYED")
                .orderByDesc(AiInvocation::getId));
        if (rows == null) {
            return null;
        }
        for (AiInvocation row : rows) {
            AiInvocation trusted = trustedBriefSource(row, 0);
            if (trusted == null || !StringUtils.hasText(trusted.getResultJson())) {
                continue;
            }
            ApprovedBriefWrite parsed = parseApprovedBriefWrite(trusted.getResultJson());
            if (parsed != null) {
                return parsed;
            }
        }
        return null;
    }

    /**
     * REPLAYED 只能作为本次已有成功调用的别名消费；必须解析到同 run/node/tool 的
     * 最终 SUCCEEDED 源记录。孤立、乱链或跨节点别名一律不当作晨报回执。
     */
    private AiInvocation trustedBriefSource(AiInvocation row, int depth) {
        if (row == null || depth > 4) {
            return null;
        }
        if ("SUCCEEDED".equals(row.getStatus())) {
            return "save_daily_brief".equals(row.getToolName()) ? row : null;
        }
        if (!"REPLAYED".equals(row.getStatus()) || row.getReplayedFrom() == null) {
            return null;
        }
        AiInvocation source = invocationMapper.selectById(row.getReplayedFrom());
        if (source == null
                || !java.util.Objects.equals(row.getRunId(), source.getRunId())
                || !java.util.Objects.equals(row.getNodeId(), source.getNodeId())
                || !"save_daily_brief".equals(source.getToolName())) {
            return null;
        }
        return trustedBriefSource(source, depth + 1);
    }

    private ApprovedBriefWrite parseApprovedBriefWrite(String raw) {
        JsonNode result;
        try {
            result = objectMapper.readTree(raw);
        } catch (Exception e) {
            return null;
        }
        if (result == null || !result.isObject()
                || !result.path("isError").isBoolean()
                || result.path("isError").asBoolean(true)) {
            return null;
        }
        JsonNode contentNode = result.get("content");
        JsonNode hashNode = result.get("contentSha256");
        if (contentNode == null || !contentNode.isTextual()
                || hashNode == null || !hashNode.isTextual()) {
            return null;
        }
        String content = contentNode.asText("");
        String hash = hashNode.asText("");
        if (!hash.matches("[0-9a-fA-F]{64}")) {
            return null;
        }
        // briefId 只从受信成功 content 的固定文案提取，不在整个 JSON 里模糊找 id。
        Matcher idMatcher = Pattern.compile(
                "^晨报已保存（id=(\\d+)，日期 \\d{4}-\\d{2}-\\d{2}）$").matcher(content);
        if (!idMatcher.find()) {
            return null;
        }
        return new ApprovedBriefWrite(Long.parseLong(idMatcher.group(1)),
                hash.toLowerCase(java.util.Locale.ROOT));
    }

    /** 该节点本次尝试里「有前置记录但没有结果」的调用数。 */
    private long unknownInvocations(Long runId, Long nodeId) {
        Long count = invocationMapper.selectCount(Wrappers.<AiInvocation>lambdaQuery()
                .eq(AiInvocation::getRunId, runId)
                .eq(AiInvocation::getNodeId, nodeId)
                .in(AiInvocation::getStatus, "STARTED", "UNKNOWN"));
        return count == null ? 0 : count;
    }

    /** 项目负责人：节点级闸门指派给他；没有负责人就不开闸（宁可跑完进评审队列）。 */
    private Long projectManager(Long projectId) {
        if (projectId == null) {
            return null;
        }
        Project project = projectMapper.selectById(projectId);
        return project == null ? null : project.getManagerId();
    }

    /** 节点开始之后是否产出过制品：没有制品就是没交付，不能算成功。 */
    private boolean artifactSince(Long projectId, LocalDateTime since) {
        if (projectId == null || since == null) {
            return false;
        }
        Long count = artifactMapper.selectCount(Wrappers.<AiArtifact>lambdaQuery()
                .eq(AiArtifact::getProjectId, projectId)
                .ge(AiArtifact::getCreatedAt, since));
        return count != null && count > 0;
    }

    private boolean briefDelivered(Long userId, Long projectId, LocalDate date) {
        AiBrief brief = findBrief(userId, projectId, date);
        return brief != null && brief.getDeliveredAt() != null;
    }

    private AiBrief findBrief(Long userId, Long projectId, LocalDate date) {
        if (projectId == null || date == null) {
            return null;
        }
        return briefMapper.selectOne(Wrappers.<AiBrief>lambdaQuery()
                .eq(AiBrief::getUserId, userId)
                .eq(AiBrief::getProjectId, projectId)
                .eq(AiBrief::getBriefDate, date)
                .last("limit 1"));
    }

    /** 给运行面用：某个 run 的节点列表。 */
    public List<AiRunNode> nodes(Long runId) {
        return nodeMapper.selectList(Wrappers.<AiRunNode>lambdaQuery()
                .eq(AiRunNode::getRunId, runId)
                .orderByAsc(AiRunNode::getSeq));
    }

    /** 事实候选（供运行面/调试看「今晚到底有什么料」）。 */
    public List<ProjectFact> candidates(Long projectId, int days, int limit) {
        return factService.query(projectId, null, LocalDateTime.now().minusDays(days), limit);
    }

    private static String truncate(String text) {
        if (!StringUtils.hasText(text)) {
            return "";
        }
        String flat = text.replaceAll("\\s+", " ").trim();
        return flat.length() > 500 ? flat.substring(0, 500) + "…" : flat;
    }

    private static String escape(String text) {
        return text == null ? "" : text.replace("\\", "\\\\").replace("\"", "'");
    }
}

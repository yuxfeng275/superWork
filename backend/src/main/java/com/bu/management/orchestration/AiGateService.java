package com.bu.management.orchestration;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.bu.management.entity.AiArtifact;
import com.bu.management.entity.AiGate;
import com.bu.management.entity.AiInvocation;
import com.bu.management.entity.AiRun;
import com.bu.management.entity.AiRunNode;
import com.bu.management.mapper.AiGateMapper;
import com.bu.management.mapper.AiInvocationMapper;
import com.bu.management.mapper.AiRunMapper;
import com.bu.management.mapper.AiRunNodeMapper;
import com.bu.management.service.AiArtifactService;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Objects;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.util.StringUtils;

/**
 * 人工闸门：approve / reject / retry / expire。
 *
 * <p>两个不可让步的规则：
 * <ol>
 *   <li><b>重复审批只生效一次</b>：所有决策都是「仅当 gate 仍 PENDING 且快照值与期望值一致」的条件更新，
 *       第二次提交影响 0 行并报错；不依赖前端按钮禁用。</li>
 *   <li><b>打回不销毁上游证据</b>：只把目标节点拉回 READY 并计 rework，上游节点的产物按 attempt 冻结保留。</li>
 * </ol>
 *
 * <p>决策本身落成 {@code ai_artifact(kind=DECISION)}，这样「谁在什么时候批了什么」进得了评审队列，
 * 而不是只留在一条会被人遗忘的状态字段里。
 *
 * @author BU Team
 * @since 2026-11-21
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AiGateService {

    public static final String STATUS_PENDING = "PENDING";
    public static final String STATUS_APPROVED = "APPROVED";
    public static final String STATUS_REJECTED = "REJECTED";
    public static final String STATUS_APPROVED_RETRY = "APPROVED_RETRY";
    public static final String STATUS_EXPIRED = "EXPIRED";

    private final AiGateMapper gateMapper;

    private final AiRunNodeMapper nodeMapper;

    private final AiRunMapper runMapper;

    private final AiArtifactService artifactService;

    private final AiInvocationMapper invocationMapper;

    private final PlatformTransactionManager transactionManager;

    /** 建闸门：节点进入 WAITING_GATE 后调用，快照用于后续乐观校验。 */
    public AiGate request(Long runId, Long nodeId, Long assigneeUserId, String question,
                          LocalDateTime dueAt) {
        AiRunNode node = requireNode(nodeId);
        AiGate gate = new AiGate();
        gate.setRunId(runId);
        gate.setNodeId(nodeId);
        gate.setStatus(STATUS_PENDING);
        gate.setAssigneeUserId(assigneeUserId);
        gate.setRequestedFromStatus(node.getStatus());
        gate.setRequestedAttempt(node.getAttempt() == null ? 0 : node.getAttempt());
        gate.setRequestedRework(node.getReworkCount() == null ? 0 : node.getReworkCount());
        gate.setQuestion(question);
        gate.setDueAt(dueAt);
        gate.setCreatedAt(LocalDateTime.now());
        gateMapper.insert(gate);
        return gate;
    }

    /**
     * 夜间批暂停边界：节点 RUNNING→WAITING_GATE、插入待审批 gate、run→WAITING_HUMAN
     * 必须在同一个短事务里完成。锁顺序固定为 run → node，和领取更新共用同一 run 行锁。
     *
     * <p>不在这里调用模型/Jev；任何一步失败整体回滚，旧代/失效租约连 gate 都插不进去。
     */
    @Transactional(isolation = Isolation.READ_COMMITTED, rollbackFor = Exception.class)
    public AiGate requestNightGateAndPause(Long runId, Long nodeId, int epoch, int expectedAttempt,
                                           Long assigneeUserId, String question,
                                           LocalDateTime dueAt, String outputJson) {
        AiRun run = runMapper.selectByIdForUpdate(runId);
        if (run == null || !"NIGHT_BATCH".equals(run.getKind())
                || !RunStatus.RUNNING.name().equals(run.getStatus())
                || !Objects.equals(run.getEpoch(), epoch)
                || !"night-batch".equals(run.getLeaseOwner())) {
            throw new IllegalStateException("夜间节点暂停失败：run 已换代或租约失效");
        }
        AiRunNode node = nodeMapper.selectByIdForUpdate(nodeId);
        // run 与 node 的必要锁都已取得后才取时间，并再次裁决租约，覆盖两次等锁跨到期。
        LocalDateTime now = LocalDateTime.now();
        if (run.getLeaseExpiresAt() == null || !run.getLeaseExpiresAt().isAfter(now)) {
            throw new IllegalStateException("夜间节点暂停失败：run 租约已到期");
        }
        if (node == null || !runId.equals(node.getRunId())
                || !Objects.equals(node.getEpoch(), epoch)
                || !NodeStatus.RUNNING.name().equals(node.getStatus())
                || node.getAttempt() == null || node.getAttempt() != expectedAttempt) {
            throw new IllegalStateException("夜间节点暂停失败：节点不在本次 attempt 的 RUNNING");
        }
        int rework = node.getReworkCount() == null ? 0 : node.getReworkCount();
        AiRunNode patch = new AiRunNode();
        patch.setId(nodeId);
        patch.setStatus(NodeStatus.WAITING_GATE.name());
        patch.setOutputJson(outputJson);
        int nodeRows = nodeMapper.update(patch, Wrappers.<AiRunNode>lambdaUpdate()
                .eq(AiRunNode::getId, nodeId)
                .eq(AiRunNode::getRunId, runId)
                .eq(AiRunNode::getEpoch, epoch)
                .eq(AiRunNode::getStatus, NodeStatus.RUNNING.name())
                .eq(AiRunNode::getAttempt, expectedAttempt)
                .apply("EXISTS (SELECT 1 FROM ai_run r WHERE r.id = {0} AND r.epoch = {1} "
                                + "AND r.status = 'RUNNING' AND r.lease_expires_at IS NOT NULL "
                                + "AND r.lease_expires_at > {2})",
                        runId, epoch, now));
        if (nodeRows != 1) {
            throw new IllegalStateException("夜间节点暂停失败：节点条件更新影响 0 行");
        }

        AiGate gate = new AiGate();
        gate.setRunId(runId);
        gate.setNodeId(nodeId);
        gate.setStatus(STATUS_PENDING);
        gate.setAssigneeUserId(assigneeUserId);
        gate.setRequestedFromStatus(NodeStatus.WAITING_GATE.name());
        gate.setRequestedAttempt(expectedAttempt);
        gate.setRequestedRework(rework);
        gate.setQuestion(question);
        gate.setDueAt(dueAt);
        gate.setCreatedAt(now);
        try {
            gateMapper.insert(gate);
        } catch (RuntimeException e) {
            // 把真实底层失败保留在 cause/可读消息里，外层 failQuietly 落节点失败时还能看懂。
            throw new IllegalStateException("夜间节点暂停失败：建闸写入失败（" + e.getMessage() + "）", e);
        }

        int runRows = runMapper.update(null, Wrappers.<AiRun>lambdaUpdate()
                .eq(AiRun::getId, runId)
                .eq(AiRun::getEpoch, epoch)
                .eq(AiRun::getStatus, RunStatus.RUNNING.name())
                .apply("lease_expires_at IS NOT NULL AND lease_expires_at > {0}", now)
                .set(AiRun::getStatus, RunStatus.WAITING_HUMAN.name())
                .set(AiRun::getLeaseOwner, null)
                .set(AiRun::getLeaseExpiresAt, null)
                .set(AiRun::getSummary, "等待审批 draft 产出")
                .set(AiRun::getUpdatedAt, now));
        if (runRows != 1) {
            throw new IllegalStateException("夜间节点暂停失败：run 条件更新影响 0 行");
        }
        return gate;
    }

    /** 恢复裁决：节点的当前 attempt/rework 确有已持久化的 APPROVED 决策。 */
    public boolean hasApprovedGateForNode(Long runId, Long nodeId, int attempt, int rework) {
        if (runId == null || nodeId == null) {
            return false;
        }
        List<AiGate> rows = gateMapper.selectList(Wrappers.<AiGate>lambdaQuery()
                .eq(AiGate::getRunId, runId)
                .eq(AiGate::getNodeId, nodeId)
                .eq(AiGate::getStatus, STATUS_APPROVED)
                .orderByDesc(AiGate::getDecidedAt)
                .orderByDesc(AiGate::getId));
        for (AiGate gate : rows) {
            if (gate.getDecidedAt() != null
                    && gate.getAssigneeUserId() != null
                    && NodeStatus.WAITING_GATE.name().equals(gate.getRequestedFromStatus())
                    && Objects.equals(gate.getRequestedAttempt(), attempt)
                    && Objects.equals(gate.getRequestedRework(), rework)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 只有已持久化的 APPROVED_RETRY 决策才授权同一节点产生新业务版本。
     * 版本绑定 gate id，不绑定当前 attempt；后续普通 attempt/恢复沿用同一版本。
     * 普通 APPROVED、REJECTED 和仅靠 rework 增长都不授权重写。
     */
    public record RetrySnapshot(String version, Integer requestedAttempt,
                                Integer requestedRework) {
    }

    public String approvedRetryVersion(Long runId, Long nodeId, int currentAttempt,
                                       int currentRework) {
        return approvedRetrySnapshot(runId, nodeId, currentAttempt, currentRework).version();
    }

    public RetrySnapshot approvedRetrySnapshot(Long runId, Long nodeId, int currentAttempt,
                                               int currentRework) {
        if (runId == null || nodeId == null || currentAttempt <= 0 || currentRework <= 0) {
            return new RetrySnapshot("none", null, null);
        }
        List<AiGate> rows = gateMapper.selectList(Wrappers.<AiGate>lambdaQuery()
                .eq(AiGate::getRunId, runId)
                .eq(AiGate::getNodeId, nodeId)
                .in(AiGate::getStatus, STATUS_APPROVED_RETRY, STATUS_APPROVED, STATUS_REJECTED)
                .orderByDesc(AiGate::getDecidedAt)
                .orderByDesc(AiGate::getId));
        for (AiGate gate : rows) {
            if (!STATUS_APPROVED_RETRY.equals(gate.getStatus())) {
                // 最新决策若是普通通过/打回，不能借更早的 retry 继续扩大版本。
                return new RetrySnapshot("none", null, null);
            }
            if (gate.getId() == null || gate.getDecidedAt() == null
                    || gate.getAssigneeUserId() == null
                    || gate.getRequestedAttempt() == null
                    || gate.getRequestedRework() == null
                    || !NodeStatus.WAITING_GATE.name().equals(gate.getRequestedFromStatus())) {
                continue;
            }
            // retry 在决策后把节点 rework+1；当前 rework 必须正好是该决策的下一版，
            // 不能拿后来打回/其他 gate 造成的 rework 增长来冒领。
            if (currentAttempt > gate.getRequestedAttempt()
                    && currentRework == gate.getRequestedRework() + 1) {
                return new RetrySnapshot("retry:" + gate.getId(),
                        gate.getRequestedAttempt(), gate.getRequestedRework());
            }
        }
        return new RetrySnapshot("none", null, null);
    }

    /** 恢复扫描判断半途窗口：节点已有待审批闸门时不得自动续跑或重复建闸。 */
    public boolean hasPendingGate(Long runId, Long nodeId) {
        if (runId == null || nodeId == null) {
            return false;
        }
        Long count = gateMapper.selectCount(Wrappers.<AiGate>lambdaQuery()
                .eq(AiGate::getRunId, runId)
                .eq(AiGate::getNodeId, nodeId)
                .eq(AiGate::getStatus, STATUS_PENDING));
        return count != null && count > 0;
    }

    /**
     * 通过：夜间批与云端编码（CODE_TASK）均把 gate 决策、节点批准状态、决策制品放进同一短事务；
     * 其他 SOP 保持原有逐条提交行为。
     */
    public AiGate approve(Long gateId, Long userId, String reason, int expectedAttempt,
                          int expectedRework) {
        AiGate gate = requireDecisionReady(gateId, userId, expectedAttempt, expectedRework);
        AiRun run = runMapper.selectById(gate.getRunId());
        boolean night = run != null && "NIGHT_BATCH".equals(run.getKind());
        boolean codeTask = run != null && CodeTaskRunService.KIND_CODE_TASK.equals(run.getKind());
        if (!night && !codeTask) {
            return approveNonNight(gate, userId, reason, expectedAttempt, expectedRework);
        }
        TransactionTemplate template = new TransactionTemplate(transactionManager);
        template.setIsolationLevel(org.springframework.transaction.TransactionDefinition
                .ISOLATION_READ_COMMITTED);
        if (codeTask) {
            return template.execute(status -> approveNonNight(gate, userId, reason,
                    expectedAttempt, expectedRework));
        }
        return template.execute(status -> approveNight(gate, userId, reason,
                expectedAttempt, expectedRework));
    }

    private AiGate approveNonNight(AiGate gate, Long userId, String reason, int expectedAttempt,
                                   int expectedRework) {
        if (casGate(gate.getId(), userId, expectedAttempt, expectedRework,
                patch -> patch.setStatus(STATUS_APPROVED), reason) == 0) {
            throw new IllegalStateException("这张审批已被处理或已过期，请刷新后重试");
        }

        AiRunNode patch = new AiRunNode();
        patch.setStatus(NodeStatus.SUCCEEDED.name());
        patch.setFinishedAt(LocalDateTime.now());
        int rows = nodeMapper.update(patch, Wrappers.<AiRunNode>lambdaUpdate()
                .eq(AiRunNode::getId, gate.getNodeId())
                .eq(AiRunNode::getRunId, gate.getRunId())
                .eq(AiRunNode::getStatus, NodeStatus.WAITING_GATE.name())
                .eq(AiRunNode::getAttempt, expectedAttempt)
                .eq(AiRunNode::getReworkCount, expectedRework));
        if (rows == 0) {
            throw new IllegalStateException("节点已不在等待状态，无法通过：" + gate.getNodeId());
        }

        Long artifactId = writeDecisionArtifact(gate, userId, true, reason, null, false);
        bindDecisionArtifact(gate.getId(), artifactId);
        AiGate done = gateMapper.selectById(gate.getId());
        if (done == null) {
            throw new IllegalStateException("审批通过后闸门记录消失：" + gate.getId());
        }
        done.setArtifactId(artifactId);
        return done;
    }

    private AiGate approveNight(AiGate gate, Long userId, String reason, int expectedAttempt,
                                int expectedRework) {
        AiRun run = runMapper.selectByIdForUpdate(gate.getRunId());
        LocalDateTime now = LocalDateTime.now();
        boolean waiting = run != null && run.getEpoch() != null
                && RunStatus.WAITING_HUMAN.name().equals(run.getStatus());
        boolean expiredRunning = run != null && run.getEpoch() != null
                && RunStatus.RUNNING.name().equals(run.getStatus())
                && (run.getLeaseExpiresAt() == null || !run.getLeaseExpiresAt().isAfter(now));
        if (!waiting && !expiredRunning) {
            throw new IllegalStateException("夜间批正在执行或恢复，当前租约仍有效，不能批准接续");
        }
        AiRunNode lockedNode = nodeMapper.selectByIdForUpdate(gate.getNodeId());
        if (lockedNode == null || !gate.getRunId().equals(lockedNode.getRunId())
                || lockedNode.getEpoch() == null
                || lockedNode.getEpoch() > run.getEpoch()
                || !NodeStatus.WAITING_GATE.name().equals(lockedNode.getStatus())
                || !Objects.equals(lockedNode.getAttempt(), gate.getRequestedAttempt())
                || !Objects.equals(lockedNode.getReworkCount(), gate.getRequestedRework())) {
            throw new IllegalStateException("夜间批节点已变化，审批快照不再匹配");
        }

        if (casGate(gate.getId(), userId, expectedAttempt, expectedRework,
                patch -> patch.setStatus(STATUS_APPROVED), reason) == 0) {
            throw new IllegalStateException("这张审批已被处理或已过期，请刷新后重试");
        }

        AiRunNode patch = new AiRunNode();
        patch.setStatus(NodeStatus.SUCCEEDED.name());
        patch.setFinishedAt(now);
        if (!Objects.equals(lockedNode.getEpoch(), run.getEpoch())) {
            patch.setEpoch(run.getEpoch());
        }
        int rows = nodeMapper.update(patch, Wrappers.<AiRunNode>lambdaUpdate()
                .eq(AiRunNode::getId, gate.getNodeId())
                .eq(AiRunNode::getRunId, gate.getRunId())
                .eq(AiRunNode::getStatus, NodeStatus.WAITING_GATE.name())
                .eq(AiRunNode::getEpoch, lockedNode.getEpoch())
                .eq(AiRunNode::getAttempt, expectedAttempt)
                .eq(AiRunNode::getReworkCount, expectedRework));
        if (rows == 0) {
            throw new IllegalStateException("节点已不在等待状态，无法通过：" + gate.getNodeId());
        }

        Long artifactId = writeDecisionArtifact(gate, userId, true, reason, null, true);
        bindDecisionArtifact(gate.getId(), artifactId);

        int continued = runMapper.update(null, Wrappers.<AiRun>lambdaUpdate()
                .eq(AiRun::getId, run.getId())
                .eq(AiRun::getEpoch, run.getEpoch())
                .eq(AiRun::getStatus, run.getStatus())
                .set(AiRun::getStatus, RunStatus.RUNNING.name())
                .set(AiRun::getLeaseOwner, null)
                .set(AiRun::getLeaseExpiresAt, null)
                .set(AiRun::getSummary, "审批已通过，等待接续")
                .set(AiRun::getUpdatedAt, now));
        if (continued != 1) {
            throw new IllegalStateException("审批通过后 run 继续状态更新失败：" + gate.getRunId());
        }

        AiGate done = gateMapper.selectById(gate.getId());
        if (done == null) {
            throw new IllegalStateException("审批通过后闸门记录消失：" + gate.getId());
        }
        done.setArtifactId(artifactId);
        return done;
    }

    private void bindDecisionArtifact(Long gateId, Long artifactId) {
        if (artifactId == null) {
            return;
        }
        AiGate artifactPatch = new AiGate();
        artifactPatch.setArtifactId(artifactId);
        int linked = gateMapper.update(artifactPatch, Wrappers.<AiGate>lambdaUpdate()
                .eq(AiGate::getId, gateId)
                .eq(AiGate::getStatus, STATUS_APPROVED));
        if (linked != 1) {
            throw new IllegalStateException("审批决策制品绑定失败：" + gateId);
        }
    }

    /** 打回：节点回到 READY 并计 rework；{@code rejectTo} 指定时把目标节点也拉回 READY。 */
    public AiGate reject(Long gateId, Long userId, String reason, String rejectTo,
                         int expectedAttempt, int expectedRework) {
        AiGate gate = requireDecisionReady(gateId, userId, expectedAttempt, expectedRework);
        if (!StringUtils.hasText(reason)) {
            throw new IllegalArgumentException("打回必须写原因");
        }

        if (casGate(gateId, userId, expectedAttempt, expectedRework,
                patch -> {
                    patch.setStatus(STATUS_REJECTED);
                    patch.setRejectTo(StringUtils.hasText(rejectTo) ? rejectTo.strip() : null);
                }, reason) == 0) {
            throw new IllegalStateException("这张审批已被处理或已过期，请刷新后重试");
        }

        AiRun run = runMapper.selectById(gate.getRunId());
        if (run != null && CodeTaskRunService.KIND_CODE_TASK.equals(run.getKind())) {
            // P0 收敛驳回语义：云端编码打回后终止节点为 CANCELLED，不留 READY 悬空节点
            AiRunNode cancelPatch = new AiRunNode();
            cancelPatch.setId(gate.getNodeId());
            cancelPatch.setStatus(NodeStatus.CANCELLED.name());
            cancelPatch.setFinishedAt(LocalDateTime.now());
            nodeMapper.updateById(cancelPatch);
        } else {
            AiRunNode current = requireNode(gate.getNodeId());
            rework(current, current.getAttempt() == null ? 0 : current.getAttempt());

            if (StringUtils.hasText(rejectTo)) {
                AiRunNode target = nodeMapper.selectOne(Wrappers.<AiRunNode>lambdaQuery()
                        .eq(AiRunNode::getRunId, gate.getRunId())
                        .eq(AiRunNode::getNodeKey, rejectTo.strip())
                        .last("limit 1"));
                if (target != null && !target.getId().equals(current.getId())) {
                    // 上游节点可能是 SUCCEEDED：拉回 READY 只重置状态与 rework，产物按 attempt 冻结不动
                    rework(target, 0);
                }
            }
        }

        Long artifactId = writeDecisionArtifact(gate, userId, false, reason, rejectTo);
        AiGate done = gateMapper.selectById(gateId);
        done.setArtifactId(artifactId);
        return done;
    }

    /** 重跑本节点：不推进流程，只把节点放回 READY，attempt 由执行器下次开跑时 +1。 */
    public AiGate retry(Long gateId, Long userId, int expectedAttempt, int expectedRework) {
        AiGate gate = requireDecisionReady(gateId, userId, expectedAttempt, expectedRework);
        if (casGate(gateId, userId, expectedAttempt, expectedRework,
                patch -> patch.setStatus(STATUS_APPROVED_RETRY), null) == 0) {
            throw new IllegalStateException("这张审批已被处理或已过期，请刷新后重试");
        }
        AiRunNode current = requireNode(gate.getNodeId());
        rework(current, current.getAttempt() == null ? 0 : current.getAttempt());
        return gateMapper.selectById(gateId);
    }

    /** 到期未处理：不自动放行，只标记并留给运行面。 */
    public void expire(Long gateId) {
        AiGate patch = new AiGate();
        patch.setStatus(STATUS_EXPIRED);
        int rows = gateMapper.update(patch, Wrappers.<AiGate>lambdaUpdate()
                .eq(AiGate::getId, gateId)
                .eq(AiGate::getStatus, STATUS_PENDING));
        if (rows == 0) {
            log.debug("审批已不是 PENDING，跳过过期标记：gateId={}", gateId);
        }
    }

    /**
     * 决策前置校验：必须在 PENDING、必须是本人、快照的 attempt/rework 要与调用方一致。
     *
     * <p>最后一条就是「过期提交被拒」：节点被重跑过之后，旧页面上的按钮不能再生效。
     */
    private AiGate requireDecisionReady(Long gateId, Long userId, int expectedAttempt,
                                        int expectedRework) {
        AiGate gate = gateMapper.selectById(gateId);
        if (gate == null) {
            throw new IllegalArgumentException("审批不存在：" + gateId);
        }
        if (!STATUS_PENDING.equals(gate.getStatus())) {
            throw new IllegalStateException("这张审批已处理（当前状态 " + gate.getStatus() + "）");
        }
        if (gate.getAssigneeUserId() == null || !gate.getAssigneeUserId().equals(userId)) {
            throw new IllegalStateException("这条审批不是指派给你的");
        }
        if (gate.getRequestedAttempt() != null && gate.getRequestedAttempt() != expectedAttempt) {
            throw new IllegalStateException("提交已过期：审批针对 attempt="
                    + gate.getRequestedAttempt() + "，当前是 " + expectedAttempt);
        }
        if (gate.getRequestedRework() != null && gate.getRequestedRework() != expectedRework) {
            throw new IllegalStateException("提交已过期：审批针对 rework="
                    + gate.getRequestedRework() + "，当前是 " + expectedRework);
        }
        return gate;
    }

    private int casGate(Long gateId, Long userId, int expectedAttempt, int expectedRework,
                        java.util.function.Consumer<AiGate> editor, String decision) {
        AiGate patch = new AiGate();
        editor.accept(patch);
        patch.setDecidedBy(userId);
        patch.setDecidedAt(LocalDateTime.now());
        if (StringUtils.hasText(decision)) {
            patch.setDecision(decision);
        }
        return gateMapper.update(patch, Wrappers.<AiGate>lambdaUpdate()
                .eq(AiGate::getId, gateId)
                .eq(AiGate::getStatus, STATUS_PENDING)
                .eq(AiGate::getRequestedAttempt, expectedAttempt)
                .eq(AiGate::getRequestedRework, expectedRework));
    }

    /** 把节点放回 READY 并计 rework；用于打回与重跑。 */
    private void rework(AiRunNode node, int expectedAttempt) {
        AiRunNode patch = new AiRunNode();
        patch.setStatus(NodeStatus.READY.name());
        patch.setReworkCount((node.getReworkCount() == null ? 0 : node.getReworkCount()) + 1);
        patch.setFinishedAt(null);
        int rows = nodeMapper.update(patch, Wrappers.<AiRunNode>lambdaUpdate()
                .eq(AiRunNode::getId, node.getId())
                .eq(AiRunNode::getAttempt, expectedAttempt));
        if (rows == 0) {
            throw new IllegalStateException("节点已被重跑过，本次打回/重跑作废：" + node.getId());
        }
    }

    /**
     * 兼容旧版本“gate 已 APPROVED、node 还停在 WAITING_GATE”或“node 已 SUCCEEDED、run 还没继续”
     * 的半途。只在 run 仍 WAITING_HUMAN、审批快照与当前节点尝试/复核次数一致时推进；
     * 不新建 gate、不重复决策制品，真正继续仍由 controller/恢复共用 APPROVED claim 完成。
     */
    @Transactional(isolation = Isolation.READ_COMMITTED, rollbackFor = Exception.class)
    public boolean finalizeApprovedNightGate(Long runId) {
        AiRun run = runMapper.selectByIdForUpdate(runId);
        if (run == null || run.getEpoch() == null
                || !"NIGHT_BATCH".equals(run.getKind())
                || !RunStatus.WAITING_HUMAN.name().equals(run.getStatus())) {
            return false;
        }
        List<AiGate> approved = gateMapper.selectList(Wrappers.<AiGate>lambdaQuery()
                .eq(AiGate::getRunId, runId)
                .eq(AiGate::getStatus, STATUS_APPROVED)
                .orderByDesc(AiGate::getDecidedAt)
                .orderByDesc(AiGate::getId));
        for (AiGate gate : approved) {
            if (gate.getDecidedAt() == null || gate.getNodeId() == null
                    || gate.getAssigneeUserId() == null
                    || !NodeStatus.WAITING_GATE.name().equals(gate.getRequestedFromStatus())) {
                continue;
            }
            AiRunNode node = nodeMapper.selectByIdForUpdate(gate.getNodeId());
            if (node == null || !runId.equals(node.getRunId())
                    || node.getEpoch() == null || node.getEpoch() > run.getEpoch()
                    || !Objects.equals(node.getAttempt(), gate.getRequestedAttempt())
                    || !Objects.equals(node.getReworkCount(), gate.getRequestedRework())) {
                continue;
            }
            Long unresolved = invocationMapper.selectCount(Wrappers.<AiInvocation>lambdaQuery()
                    .eq(AiInvocation::getRunId, runId)
                    .eq(AiInvocation::getNodeId, node.getId())
                    .in(AiInvocation::getStatus, "STARTED", "UNKNOWN"));
            if (unresolved != null && unresolved > 0) {
                // 批准留痕保留；真实未知副作用未核清前不能把节点写成 SUCCEEDED。
                continue;
            }
            if (NodeStatus.WAITING_GATE.name().equals(node.getStatus())) {
                AiRunNode nodePatch = new AiRunNode();
                nodePatch.setStatus(NodeStatus.SUCCEEDED.name());
                nodePatch.setEpoch(run.getEpoch());
                nodePatch.setFinishedAt(LocalDateTime.now());
                int nodeRows = nodeMapper.update(nodePatch, Wrappers.<AiRunNode>lambdaUpdate()
                        .eq(AiRunNode::getId, node.getId())
                        .eq(AiRunNode::getRunId, runId)
                        .eq(AiRunNode::getEpoch, node.getEpoch())
                        .eq(AiRunNode::getStatus, NodeStatus.WAITING_GATE.name())
                        .eq(AiRunNode::getAttempt, gate.getRequestedAttempt())
                        .eq(AiRunNode::getReworkCount, gate.getRequestedRework()));
                if (nodeRows != 1) {
                    continue;
                }
            } else if (!NodeStatus.SUCCEEDED.name().equals(node.getStatus())) {
                continue;
            }
            int runRows = runMapper.update(null, Wrappers.<AiRun>lambdaUpdate()
                    .eq(AiRun::getId, runId)
                    .eq(AiRun::getEpoch, run.getEpoch())
                    .eq(AiRun::getStatus, RunStatus.WAITING_HUMAN.name())
                    .set(AiRun::getStatus, RunStatus.RUNNING.name())
                    .set(AiRun::getLeaseOwner, null)
                    .set(AiRun::getLeaseExpiresAt, null)
                    .set(AiRun::getSummary, "已批准审批补推进，等待接续")
                    .set(AiRun::getUpdatedAt, LocalDateTime.now()));
            if (runRows != 1) {
                throw new IllegalStateException("已批准闸门补推进失败：run 已变化 " + runId);
            }
            return true;
        }
        return false;
    }

    private Long writeDecisionArtifact(AiGate gate, Long userId, boolean approved, String reason,
                                       String rejectTo) {
        return writeDecisionArtifact(gate, userId, approved, reason, rejectTo, false);
    }

    private Long writeDecisionArtifact(AiGate gate, Long userId, boolean approved, String reason,
                                       String rejectTo, boolean required) {
        try {
            AiRun run = runMapper.selectById(gate.getRunId());
            if (run == null || run.getProjectId() == null) {
                if (required) {
                    throw new IllegalStateException("夜间审批缺少项目，无法落决策制品");
                }
                // 不针对具体项目的 run 没有制品归属，决策只留在闸门表
                return null;
            }
            String content = "{\"gateId\":" + gate.getId()
                    + ",\"runId\":" + gate.getRunId()
                    + ",\"nodeId\":" + gate.getNodeId()
                    + ",\"requestedAttempt\":" + gate.getRequestedAttempt()
                    + ",\"requestedRework\":" + gate.getRequestedRework()
                    + ",\"decidedBy\":" + userId
                    + ",\"approved\":" + approved
                    + ",\"reason\":\"" + safe(reason) + "\""
                    + ",\"rejectTo\":\"" + safe(rejectTo) + "\"}";
            AiArtifact artifact = artifactService.create(userId, run.getProjectId(),
                    new AiArtifactService.ArtifactCreateRequest(
                            (approved ? "闸门通过：" : "闸门打回：") + "节点 " + gate.getNodeId(),
                            AiArtifactService.KIND_DECISION, content, null, null, null,
                            run.getProjectId(), null));
            if (artifact == null && required) {
                throw new IllegalStateException("夜间审批决策制品未落库");
            }
            return artifact == null ? null : artifact.getId();
        } catch (RuntimeException e) {
            if (required) {
                // 夜间批要求审批记录与决策制品同事务，失败必须回滚 gate/node 状态。
                throw e;
            }
            // 其他 SOP 保持旧行为：决策本身已经生效，制品落库失败只记日志。
            log.warn("决策制品落库失败 gateId={}：{}", gate.getId(), e.getMessage());
            return null;
        }
    }

    private AiRunNode requireNode(Long nodeId) {
        AiRunNode node = nodeMapper.selectById(nodeId);
        if (node == null) {
            throw new IllegalArgumentException("节点不存在：" + nodeId);
        }
        return node;
    }

    private static String safe(String text) {
        return text == null ? "" : text.replace("\\", "\\\\").replace("\"", "'");
    }
}

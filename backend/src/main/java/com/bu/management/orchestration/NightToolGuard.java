package com.bu.management.orchestration;

import com.bu.management.entity.AiRun;
import com.bu.management.entity.AiRunNode;
import com.bu.management.mapper.AiRunMapper;
import com.bu.management.mapper.AiRunNodeMapper;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.Objects;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

/**
 * 夜间批工具的服务端执行上下文校验。
 *
 * <p>只用于有 {@code OrchestrationRef} 的 run：校验已存 run/node、attempt、epoch、
 * 节点状态、当前账户/有效角色和项目归属。模型给的 projectId 不作为权限依据。
 */
@Service
@RequiredArgsConstructor
public class NightToolGuard {

    /** 对外统一短文案：不回显 run/节点/用户或原始参数。 */
    public static final String DENIED = "夜间批调用已拒绝或已过期，等待后续处理";

    public record Decision(boolean allowed, Long projectId, String nodeKey,
                           LocalDate bizDate, LocalDate briefDate, String reason,
                           int attempt, int reworkCount, String approvalVersion,
                           Integer approvalFromAttempt, Integer approvalFromRework) {
        public Decision(boolean allowed, Long projectId, String nodeKey,
                        LocalDate bizDate, LocalDate briefDate, String reason,
                        int attempt, int reworkCount, String approvalVersion) {
            this(allowed, projectId, nodeKey, bizDate, briefDate, reason,
                    attempt, reworkCount, approvalVersion, null, null);
        }

        public Decision(boolean allowed, Long projectId, String nodeKey,
                        LocalDate bizDate, LocalDate briefDate, String reason) {
            this(allowed, projectId, nodeKey, bizDate, briefDate, reason,
                    0, 0, "none", null, null);
        }

        static Decision allow(Long projectId, String nodeKey, LocalDate bizDate,
                              LocalDate briefDate, int attempt, int reworkCount,
                              String approvalVersion, Integer approvalFromAttempt,
                              Integer approvalFromRework) {
            return new Decision(true, projectId, nodeKey, bizDate, briefDate, "",
                    attempt, reworkCount, approvalVersion, approvalFromAttempt,
                    approvalFromRework);
        }

        static Decision deny(String reason) {
            return new Decision(false, null, null, null, null, reason, 0, 0,
                    "none", null, null);
        }
    }

    private final AiRunMapper runMapper;
    private final AiRunNodeMapper nodeMapper;
    private final NightRunTargetValidator targetValidator;

    /** 每次回调都读 run 首次核准并持久化的晨报日期，不重新查日历。 */
    private final NightBriefDateStore nightBriefDateStore;

    /** 审批版本只用于区分同一节点已被明确批准的返工，不打开其他恢复入口。 */
    private final AiGateService gateService;

    public Decision validate(Long aiRunId, Long nodeId, int attempt, Long userId) {
        if (aiRunId == null || nodeId == null || userId == null) {
            return Decision.deny("missing orchestration ids");
        }
        AiRun run = runMapper.selectById(aiRunId);
        if (run == null || !"NIGHT_BATCH".equals(run.getKind())) {
            return Decision.deny("run missing or not night batch");
        }
        if (!RunStatus.RUNNING.name().equals(run.getStatus())) {
            return Decision.deny("run not running");
        }
        if (run.getProjectId() == null || !userId.equals(run.getOwnerUserId())) {
            return Decision.deny("run project/owner mismatch");
        }
        if (run.getLeaseExpiresAt() == null
                || !run.getLeaseExpiresAt().isAfter(LocalDateTime.now())) {
            return Decision.deny("run lease missing or expired");
        }
        AiRunNode node = nodeMapper.selectById(nodeId);
        if (node == null || !aiRunId.equals(node.getRunId())) {
            return Decision.deny("node missing or not in run");
        }
        if (node.getAttempt() == null || node.getAttempt() != attempt) {
            return Decision.deny("node attempt mismatch");
        }
        if (!NodeStatus.RUNNING.name().equals(node.getStatus())) {
            return Decision.deny("node not running");
        }
        if (!Objects.equals(node.getEpoch(), run.getEpoch())) {
            return Decision.deny("node/run epoch mismatch");
        }
        if (!StringUtils.hasText(node.getNodeKey())) {
            return Decision.deny("node key missing");
        }

        NightRunTargetValidator.TargetCheck target =
                targetValidator.validate(userId, run.getProjectId(), null);
        if (!target.allowed()) {
            return Decision.deny("target rejected: " + target.message());
        }
        LocalDate bizDate = run.getBizDate();
        if (bizDate == null) {
            return Decision.deny("run biz date missing");
        }
        LocalDate briefDate = nightBriefDateStore.require(run.getId());
        int rework = node.getReworkCount() == null ? 0 : node.getReworkCount();
        AiGateService.RetrySnapshot retry = gateService.approvedRetrySnapshot(
                aiRunId, nodeId, attempt, rework);
        return Decision.allow(run.getProjectId(), node.getNodeKey(), bizDate, briefDate,
                attempt, rework, retry.version(), retry.requestedAttempt(),
                retry.requestedRework());
    }
}

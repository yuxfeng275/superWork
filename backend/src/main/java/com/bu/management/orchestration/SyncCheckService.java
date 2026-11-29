package com.bu.management.orchestration;

import com.bu.management.entity.AiRun;
import com.bu.management.entity.ProjectFact;
import com.bu.management.service.ProjectFactAccessGuard;
import com.bu.management.service.ProjectFactService;
import com.bu.management.service.WorklogComplianceService;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

/**
 * 18:30 下班同步：只做确定性的项目事实汇入与可共享资料检查，不派模型。
 *
 * <p>结果写进既有 {@code ai_run(kind=SYNC_CHECK)} 的 summary，沿用
 * {@code (kind, sop, project, owner, biz_date)} 唯一键，不新建任务表或调度服务。
 * 只有真实项目成员、工作日且授权目标通过时才会建 run、汇入事实或读取证据。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class SyncCheckService {

    public static final String KIND = "SYNC_CHECK";

    public static final String SOP_CODE = "fact-sync";

    public static final int SOP_VERSION = 1;

    private static final String STATE_READY = "READY";

    private static final String STATE_NEED_INPUT = "NEED_INPUT";

    private static final String STATE_RETRYABLE = "RETRYABLE";

    /** 正常无工作：休息日/无资料的范围由调用方按既有 skipped 回执处理。 */
    public static class NoWorkException extends IllegalStateException {
        public NoWorkException(String message) {
            super(message);
        }
    }

    /** 当前身份没有该项目读权限：在创建 run 和读事实之前拒绝。 */
    public static class AccessDeniedException extends IllegalStateException {
        public AccessDeniedException(String message) {
            super(message);
        }
    }

    /** 本次汇入/检查瞬时失败：已把本代 run 释放回 PENDING，调用方可稍后同键重试。 */
    public static class RetryableException extends IllegalStateException {
        public RetryableException(String message) {
            super(message);
        }
    }

    private final AiRunService runService;

    private final ProjectFactService factService;

    private final ProjectFactAccessGuard projectFactAccessGuard;

    private final WorklogComplianceService worklogComplianceService;

    private final Clock clock;

    private final ObjectMapper objectMapper;

    public AiRun run(Long ownerUserId, Long projectId, LocalDate bizDate) {
        if (ownerUserId == null || projectId == null) {
            throw new IllegalArgumentException("ownerUserId/projectId 不能为空");
        }
        LocalDate day = bizDate == null ? LocalDate.now(clock) : bizDate;
        if (!worklogComplianceService.isWorkday(day)) {
            throw new NoWorkException("业务日 " + day + " 不是工作日，未发起同步巡检");
        }
        if (!projectFactAccessGuard.canRead(ownerUserId, projectId)) {
            throw new AccessDeniedException("无权读取该项目资料，未发起同步巡检");
        }

        AiRun run = runService.createOrGet(new AiRunService.CreateRun(
                KIND, SOP_CODE, SOP_VERSION, projectId, ownerUserId, day, "AUTOLOOP"));
        if (terminal(run.getStatus())) {
            return run;
        }

        AiRunService.PendingClaim claim = runService.claimPending(
                run.getId(), "sync-check", Duration.ofMinutes(5));
        if (!claim.acquired()) {
            // 另一个请求已经在 RUNNING：复用进行中记录，不重复汇入。
            return claim.run();
        }
        AiRun claimed = claim.run();
        int epoch = claimed.getEpoch() == null ? 0 : claimed.getEpoch();
        try {
            // 权限复核也必须在本代失败回收边界内：查询本身抛错时不能把 run 留在 RUNNING。
            if (!projectFactAccessGuard.canRead(ownerUserId, projectId)) {
                releaseClaimed(run.getId(), epoch, summary(STATE_RETRYABLE, "无权读取项目资料"));
                throw new AccessDeniedException("无权读取该项目资料，未发起同步巡检");
            }
            // 汇入下界从业务日窗口推导，补跑不会只按“现在往回 6 小时”漏掉旧业务日。
            LocalDateTime since = day.minusDays(2).atStartOfDay();
            LocalDateTime until = day.plusDays(1).atStartOfDay();
            // 18:30 的快照不会冒充 22:00 的事实真相，夜间批仍自行重查。
            factService.ingestProjectWindow(projectId, since, until);
            List<ProjectFact> usable = factService.queryForNightUsable(
                    ownerUserId, projectId, since, until, 50);
            boolean shareable = !usable.isEmpty();
            String message = shareable ? "资料可用"
                    : factService.hasVisibleNightFacts(ownerUserId, projectId, since, until)
                            ? "待补项目可共享的资料" : "待补资料";
            String summary = objectMapper.writeValueAsString(Map.of(
                    "state", shareable ? STATE_READY : STATE_NEED_INPUT,
                    "message", message));
            return runService.finishRun(run.getId(), epoch, RunStatus.SUCCEEDED, summary);
        } catch (AccessDeniedException e) {
            throw e;
        } catch (Exception e) {
            log.warn("下班同步巡检失败 run={} project={} : {}", run.getId(), projectId, e.getMessage());
            releaseClaimed(run.getId(), epoch,
                    summary(STATE_RETRYABLE, "同步检查失败，可稍后重试"));
            throw new RetryableException("同步检查失败，可稍后重试");
        }
    }

    /** 只释放本代 claim；异常只记日志，绝不让回收失败掩盖原始业务错误。 */
    private void releaseClaimed(Long runId, int epoch, String summary) {
        try {
            boolean released = runService.releaseInitializationFailure(
                    runId, epoch, "sync-check", RunStatus.PENDING, summary);
            if (!released) {
                log.error("下班同步巡检失败且本代租约已变化 run={} epoch={}", runId, epoch);
            }
        } catch (RuntimeException releaseError) {
            log.error("下班同步巡检失败且释放租约异常 run={} : {}",
                    runId, releaseError.getMessage());
        }
    }

    private boolean terminal(String status) {
        return RunStatus.SUCCEEDED.name().equals(status)
                || RunStatus.PARTIAL.name().equals(status)
                || RunStatus.FAILED.name().equals(status)
                || RunStatus.CANCELLED.name().equals(status);
    }

    private String summary(String state, String message) {
        try {
            return objectMapper.writeValueAsString(Map.of("state", state, "message", message));
        } catch (Exception e) {
            return "{\"state\":\"" + state + "\",\"message\":\"" + message + "\"}";
        }
    }
}

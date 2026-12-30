package com.bu.management.orchestration;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.bu.management.entity.AiInvocation;
import com.bu.management.entity.AiRun;
import com.bu.management.entity.AiRunNode;
import com.bu.management.mapper.AiInvocationMapper;
import com.bu.management.mapper.AiRunMapper;
import com.bu.management.mapper.AiRunNodeMapper;
import jakarta.annotation.PreDestroy;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

/**
 * CODE_TASK 崩溃恢复扫描：接管租约已过期的 RUNNING 云端编码运行。
 *
 * <p>严禁自动重派或重跑：
 * <ul>
 *   <li>若存在 STARTED/UNKNOWN 的 {@code pi_runner_dispatch} 或历史 {@code loopforge_dispatch} 调用记录，
 *       将 {@code code_exec} 收敛为 UNKNOWN、{@code ai_run} 收敛为 PARTIAL 并释放租约，提示先核对远端状态；</li>
 *   <li>否则将仍停留在 RUNNING 的节点标 FAILED（{@code errorCode=CRASH_RECOVERED}），
 *       {@code ai_run} 标 FAILED 并释放租约。</li>
 * </ul>
 *
 * <p>只扫描 {@code lease_expires_at IS NOT NULL AND lease_expires_at < now}，避免误伤
 * {@code prepareApprovedCodeRun} 刚创建、尚未异步领取租约的过渡态记录。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class CodeTaskRecoveryService {

    /** 单轮有界，避免一次扫描长时间持有资源；按租约到期先后处理。 */
    static final int BATCH_LIMIT = 20;

    static final String ERROR_CODE_CRASH_RECOVERED = "CRASH_RECOVERED";
    static final String SUMMARY_UNRESOLVED_REMOTE =
            "检测到租约过期且存在未决远端调用，请先核对远端状态";
    static final String SUMMARY_CRASH_RECOVERED =
            "检测到运行租约过期且无未决远端调用，已按崩溃恢复标记失败";

    private final AiRunMapper runMapper;

    private final AiRunNodeMapper nodeMapper;

    private final AiInvocationMapper invocationMapper;

    private final Clock clock;

    /** 同一进程只允许一个恢复任务，避免 tick 重入；真正执行不占用 Spring 全局调度线程。 */
    private final AtomicBoolean running = new AtomicBoolean();

    /** 连续异常时轮转游标，避免固定前 20 条饿死后续候选。 */
    private final AtomicInteger cursor = new AtomicInteger();

    private final ExecutorService executor = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "code-task-recovery");
        thread.setDaemon(true);
        return thread;
    });

    /** 非阻塞入口：由 {@link InvocationRecoveryScheduler} 派发。 */
    public void triggerAsync() {
        if (!running.compareAndSet(false, true)) {
            return;
        }
        try {
            executor.execute(() -> {
                try {
                    recoverExpired();
                } catch (Exception e) {
                    log.warn("过期 CODE_TASK 恢复任务异常：{}", e.getMessage());
                } finally {
                    running.set(false);
                }
            });
        } catch (RuntimeException e) {
            running.set(false);
            throw e;
        }
    }

    @PreDestroy
    void shutdown() {
        executor.shutdownNow();
    }

    /** 恢复扫描主体：有界、逐 run 容错；供异步入口与单测直接调用。 */
    public void recoverExpired() {
        LocalDateTime now = LocalDateTime.now(clock);
        List<AiRun> candidates = runMapper.selectList(Wrappers.<AiRun>lambdaQuery()
                .eq(AiRun::getKind, CodeTaskRunService.KIND_CODE_TASK)
                .eq(AiRun::getStatus, RunStatus.RUNNING.name())
                .isNotNull(AiRun::getLeaseExpiresAt)
                .lt(AiRun::getLeaseExpiresAt, now)
                .orderByAsc(AiRun::getLeaseExpiresAt)
                .orderByAsc(AiRun::getId)
                .last("limit " + BATCH_LIMIT + " offset " + Math.max(cursor.get(), 0)));
        if (candidates == null || candidates.isEmpty()) {
            cursor.set(0);
            return;
        }

        boolean allFailed = true;
        for (AiRun run : candidates) {
            try {
                recoverOne(run, now);
                allFailed = false;
            } catch (Exception e) {
                log.warn("过期 CODE_TASK 恢复失败，留待下一轮 run={} : {}", run.getId(), e.getMessage());
            }
        }
        if (candidates.size() < BATCH_LIMIT) {
            cursor.set(0);
        } else if (allFailed) {
            cursor.addAndGet(BATCH_LIMIT);
        } else {
            cursor.set(0);
        }
    }

    private void recoverOne(AiRun run, LocalDateTime now) {
        if (run == null || run.getId() == null) {
            return;
        }
        Long unresolvedCount = invocationMapper.selectCount(Wrappers.<AiInvocation>lambdaQuery()
                .eq(AiInvocation::getRunId, run.getId())
                .in(AiInvocation::getToolName, CodeTaskRunService.DISPATCH_TOOL_NAMES)
                .in(AiInvocation::getStatus, "STARTED", "UNKNOWN"));
        boolean hasUnresolvedRemote = unresolvedCount != null && unresolvedCount > 0;

        if (hasUnresolvedRemote) {
            AiRunNode nodePatch = new AiRunNode();
            nodePatch.setStatus(NodeStatus.UNKNOWN.name());
            nodePatch.setErrorCode("UNKNOWN_OUTCOME");
            nodePatch.setErrorMessage(SUMMARY_UNRESOLVED_REMOTE);
            nodePatch.setFinishedAt(now);
            nodeMapper.update(nodePatch, Wrappers.<AiRunNode>lambdaUpdate()
                    .eq(AiRunNode::getRunId, run.getId())
                    .eq(AiRunNode::getNodeKey, CodeTaskRunService.NODE_CODE_EXEC)
                    .in(AiRunNode::getStatus,
                            NodeStatus.PENDING.name(),
                            NodeStatus.READY.name(),
                            NodeStatus.RUNNING.name()));

            int updated = runMapper.update(null, Wrappers.<AiRun>lambdaUpdate()
                    .eq(AiRun::getId, run.getId())
                    .eq(AiRun::getStatus, RunStatus.RUNNING.name())
                    .eq(AiRun::getEpoch, run.getEpoch())
                    .isNotNull(AiRun::getLeaseExpiresAt)
                    .lt(AiRun::getLeaseExpiresAt, now)
                    .set(AiRun::getStatus, RunStatus.PARTIAL.name())
                    .set(AiRun::getLeaseOwner, null)
                    .set(AiRun::getLeaseExpiresAt, null)
                    .set(AiRun::getSummary, SUMMARY_UNRESOLVED_REMOTE)
                    .set(AiRun::getUpdatedAt, now));
            log.warn("CODE_TASK 租约过期且存在未决远端调用，已收敛为 PARTIAL/UNKNOWN run={} updated={}",
                    run.getId(), updated);
            return;
        }

        AiRunNode nodePatch = new AiRunNode();
        nodePatch.setStatus(NodeStatus.FAILED.name());
        nodePatch.setErrorCode(ERROR_CODE_CRASH_RECOVERED);
        nodePatch.setErrorMessage(SUMMARY_CRASH_RECOVERED);
        nodePatch.setFinishedAt(now);
        nodeMapper.update(nodePatch, Wrappers.<AiRunNode>lambdaUpdate()
                .eq(AiRunNode::getRunId, run.getId())
                .eq(AiRunNode::getStatus, NodeStatus.RUNNING.name()));

        int updated = runMapper.update(null, Wrappers.<AiRun>lambdaUpdate()
                .eq(AiRun::getId, run.getId())
                .eq(AiRun::getStatus, RunStatus.RUNNING.name())
                .eq(AiRun::getEpoch, run.getEpoch())
                .isNotNull(AiRun::getLeaseExpiresAt)
                .lt(AiRun::getLeaseExpiresAt, now)
                .set(AiRun::getStatus, RunStatus.FAILED.name())
                .set(AiRun::getLeaseOwner, null)
                .set(AiRun::getLeaseExpiresAt, null)
                .set(AiRun::getSummary, SUMMARY_CRASH_RECOVERED)
                .set(AiRun::getFinishedAt, now)
                .set(AiRun::getUpdatedAt, now));
        log.warn("CODE_TASK 租约过期且无未决远端调用，已标记 CRASH_RECOVERED/FAILED run={} updated={}",
                run.getId(), updated);
    }
}

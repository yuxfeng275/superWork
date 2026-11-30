package com.bu.management.orchestration;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.bu.management.entity.AiRun;
import com.bu.management.mapper.AiRunMapper;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

/**
 * 夜间批恢复：接已有 NIGHT_BATCH 的过期 RUNNING，以及已批准但接续前崩溃的 WAITING_HUMAN；
 * 不创建旧业务日 run、不续跑真正待审批的 run。
 *
 * <p>先复核触发前的身份/项目、AUTOLOOP 令牌与授权组合，再把领取/节点裁决交给
 * NightBatchService；任何单 run 异常只记录，不阻塞后续候选。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class NightRunRecoveryService {

    /** 单轮有界，避免一次扫描长时间持有资源；按租约到期先后处理。 */
    static final int BATCH_LIMIT = 20;

    private final AiRunMapper runMapper;

    private final AiRunService runService;

    private final NightBatchService nightBatchService;

    private final NightRunAuthorizationService authorization;

    private final Clock clock;

    /** 同一进程只允许一个恢复任务，避免 tick 重入；真正执行不占用 Spring 全局调度线程。 */
    private final AtomicBoolean running = new AtomicBoolean();

    /** 连续异常时轮转而不会永远卡在固定的前 20 条。 */
    private final AtomicInteger cursor = new AtomicInteger();

    /** 已批准等待窗口的独立游标：坏数据/拒绝不能永久占满前 20。 */
    private final AtomicInteger approvedCursor = new AtomicInteger();

    private final ExecutorService executor = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "night-run-recovery");
        thread.setDaemon(true);
        return thread;
    });

    /** 非阻塞入口：现有 InvocationRecoveryScheduler 只负责派发。 */
    public void triggerAsync() {
        if (!running.compareAndSet(false, true)) {
            return;
        }
        try {
            executor.execute(() -> {
                try {
                    recoverExpired();
                } catch (Exception e) {
                    log.warn("过期夜间批恢复任务异常：{}", e.getMessage());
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

    /** 恢复扫描主体：有界、逐 run 容错；供异步入口和合成测试直接调用。 */
    public void recoverExpired() {
        LocalDateTime now = LocalDateTime.now(clock);
        List<AiRun> candidates = runMapper.selectList(Wrappers.<AiRun>lambdaQuery()
                .eq(AiRun::getKind, "NIGHT_BATCH")
                .eq(AiRun::getStatus, RunStatus.RUNNING.name())
                .and(w -> w.isNull(AiRun::getLeaseExpiresAt)
                        .or().le(AiRun::getLeaseExpiresAt, now))
                .orderByAsc(AiRun::getLeaseExpiresAt)
                .orderByAsc(AiRun::getId)
                .last("limit " + BATCH_LIMIT + " offset " + Math.max(cursor.get(), 0)));
        boolean allFailed = !candidates.isEmpty();
        for (AiRun run : candidates) {
            try {
                recoverOne(run, false);
                allFailed = false;
            } catch (Exception e) {
                log.warn("过期夜间批恢复失败，留待下一轮 run={} : {}", run.getId(), e.getMessage());
            }
        }
        if (candidates.size() < BATCH_LIMIT) {
            cursor.set(0);
        } else if (allFailed) {
            // 整窗异常：下一次从下一段开始，后续合规 run 不会被固定前 20 条饿死。
            cursor.addAndGet(BATCH_LIMIT);
        } else {
            cursor.set(0);
        }

        // 新审批事务会把 run 置为 RUNNING 无租约；这里仅兼容历史/提交后崩溃的 WAITING_HUMAN，
        // 且 SQL 已限定必须存在 APPROVED gate，真正待审批的 run 不进入该列表。
        List<AiRun> approvedWaiting = runMapper.selectApprovedWaitingRuns(
                BATCH_LIMIT, Math.max(approvedCursor.get(), 0));
        boolean approvedProgress = false;
        if (approvedWaiting != null) {
            for (AiRun run : approvedWaiting) {
                try {
                    approvedProgress |= recoverOne(run, true);
                } catch (Exception e) {
                    log.warn("已批准夜间批接续失败，留待下一轮 run={} : {}",
                            run.getId(), e.getMessage());
                }
            }
            if (approvedWaiting.size() < BATCH_LIMIT) {
                approvedCursor.set(0);
            } else if (!approvedProgress) {
                approvedCursor.addAndGet(BATCH_LIMIT);
            } else {
                approvedCursor.set(0);
            }
        }
    }

    /** @return true 表示该候选已离开等待/过期集合，窗口可以继续前进。 */
    private boolean recoverOne(AiRun run, boolean approvedWaiting) {
        String denial = authorization.denial(run);
        if (denial != null) {
            boolean failed = runService.failExpiredRecovery(run.getId(), denial);
            log.warn("夜间批恢复拒绝 run={} reason={} marked={}",
                    run.getId(), denial, failed);
            return failed;
        }
        if (approvedWaiting) {
            AiRun after = nightBatchService.resumeApprovedGate(run.getId());
            return after != null && !RunStatus.WAITING_HUMAN.name().equals(after.getStatus());
        }
        nightBatchService.recoverExpired(run.getId());
        return true;
    }
}

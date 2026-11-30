package com.bu.management.orchestration;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.bu.management.entity.AiRun;
import com.bu.management.mapper.AiRunMapper;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

/**
 * 过期夜间批恢复：只接已有 NIGHT_BATCH 的过期 RUNNING，不创建旧业务日 run。
 *
 * <p>先复核触发前的身份/项目与 AUTOLOOP 授权组合，再把领取/节点裁决交给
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

    private final NightRunTargetValidator targetValidator;

    private final NightRunTargetPolicy targetPolicy;

    private final Clock clock;

    /** 同一进程只允许一个恢复任务，避免 tick 重入；真正执行不占用 Spring 全局调度线程。 */
    private final AtomicBoolean running = new AtomicBoolean();

    /** 连续异常时轮转而不会永远卡在固定的前 20 条。 */
    private final AtomicInteger cursor = new AtomicInteger();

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
                recoverOne(run);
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
    }

    private void recoverOne(AiRun run) {
        String denial = authorizationDenial(run);
        if (denial != null) {
            boolean failed = runService.failExpiredRecovery(run.getId(), denial);
            log.warn("过期夜间批恢复拒绝 run={} reason={} marked={}",
                    run.getId(), denial, failed);
            return;
        }
        nightBatchService.recoverExpired(run.getId());
    }

    /** null 表示通过；返回人可读的拒绝原因，扫描据此落可读失败。 */
    private String authorizationDenial(AiRun run) {
        if (run.getProjectId() == null || run.getOwnerUserId() == null) {
            return "恢复拒绝：run 缺少项目或执行成员";
        }
        if ("AUTOLOOP".equals(run.getTriggerSource())) {
            Set<String> targets;
            try {
                targets = targetPolicy.configuredTargets();
            } catch (IllegalArgumentException e) {
                return "恢复拒绝：定时授权组合配置非法";
            }
            if (targets.isEmpty()) {
                return "恢复拒绝：未配置定时授权组合";
            }
            if (!targets.contains(run.getProjectId() + ":" + run.getOwnerUserId())) {
                return "恢复拒绝：原定时授权组合已撤销";
            }
        }
        NightRunTargetValidator.TargetCheck check =
                targetValidator.validate(run.getOwnerUserId(), run.getProjectId(), null);
        return check.allowed() ? null : "恢复拒绝：" + check.message();
    }
}

package com.bu.management.orchestration;

import com.bu.management.capability.CapabilityContext;
import com.bu.management.entity.AiRun;
import com.bu.management.entity.AiRunNode;
import com.bu.management.mapper.AiRunMapper;
import com.bu.management.mapper.AiRunNodeMapper;
import java.time.LocalDateTime;
import java.util.Objects;
import java.util.function.Supplier;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/**
 * 夜间本地业务写的最后一道租约边界。
 *
 * <p>只包住「真正落库」的极短事务，不在锁内调用模型或 Jev：先锁同一 run 行，
 * 再核对当前状态/代次/租约、节点 attempt/epoch/状态，然后执行制品或晨报写入。
 * 领取更新与这里按同一 run 行锁排序；旧回调即使已经过了终验，只要新领取先提交就会失败。
 */
@Service
@RequiredArgsConstructor
public class NightWriteLeaseGuard {

    private final AiRunMapper runMapper;

    private final AiRunNodeMapper nodeMapper;

    @Transactional(isolation = Isolation.READ_COMMITTED, rollbackFor = Exception.class)
    public <T> T withinActiveRun(CapabilityContext ctx, Supplier<T> write) {
        if (ctx == null || !ctx.orchestrated() || ctx.nightExecution() == null) {
            throw new IllegalStateException(NightToolGuard.DENIED);
        }
        CapabilityContext.NightExecution exec = ctx.nightExecution();
        if (exec.aiRunId() == null || exec.nodeId() == null || ctx.userId() == null
                || exec.nodeType() == null) {
            throw new IllegalStateException(NightToolGuard.DENIED);
        }
        AiRun run = runMapper.selectByIdForUpdate(exec.aiRunId());
        LocalDateTime now = LocalDateTime.now();
        if (run == null || !"NIGHT_BATCH".equals(run.getKind())
                || !RunStatus.RUNNING.name().equals(run.getStatus())
                || !ctx.userId().equals(run.getOwnerUserId())
                || run.getLeaseExpiresAt() == null
                || !run.getLeaseExpiresAt().isAfter(now)) {
            throw new IllegalStateException(NightToolGuard.DENIED);
        }
        AiRunNode node = nodeMapper.selectById(exec.nodeId());
        if (node == null || !Objects.equals(node.getRunId(), run.getId())
                || !Objects.equals(node.getEpoch(), run.getEpoch())
                || !NodeStatus.RUNNING.name().equals(node.getStatus())
                || node.getAttempt() == null || node.getAttempt() != exec.attempt()
                || !exec.nodeType().equals(node.getNodeKey())) {
            throw new IllegalStateException(NightToolGuard.DENIED);
        }
        return write.get();
    }
}

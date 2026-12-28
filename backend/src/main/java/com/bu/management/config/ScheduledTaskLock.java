package com.bu.management.config;

import java.net.InetAddress;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.UUID;
import java.util.function.Supplier;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.util.StringUtils;

/**
 * 基于 MySQL 表的轻量分布式定时任务锁（零新增依赖）。
 *
 * <p>抢锁流程：
 * <ol>
 *   <li>{@code INSERT IGNORE INTO scheduled_task_lock ...} 原子插入新锁行；</li>
 *   <li>若锁行已存在，执行 {@code UPDATE ... WHERE task_key = ? AND locked_until <= ?} 抢占已过期租约；</li>
 *   <li>任务结束后在 {@code finally} 中按 {@code task_key + locked_by} 精准释放，避免误删已被其他节点接管的锁。</li>
 * </ol>
 *
 * <p>当 Spring 容器存在 {@link PlatformTransactionManager} 时，抢锁与释放统一使用
 * {@code PROPAGATION_REQUIRES_NEW} 独立提交，避免外层 {@code @Transactional} 延迟提交或回滚导致锁状态异常。
 */
@Slf4j
@Component
public class ScheduledTaskLock {

    private static final String INSERT_SQL =
            "INSERT IGNORE INTO scheduled_task_lock (task_key, locked_by, locked_until, updated_at) "
                    + "VALUES (?, ?, ?, ?)";

    private static final String STEAL_EXPIRED_SQL =
            "UPDATE scheduled_task_lock SET locked_by = ?, locked_until = ?, updated_at = ? "
                    + "WHERE task_key = ? AND locked_until <= ?";

    private static final String RELEASE_SQL =
            "DELETE FROM scheduled_task_lock WHERE task_key = ? AND locked_by = ?";

    private static final ScheduledTaskLock NOOP =
            new ScheduledTaskLock(null, Clock.systemUTC(), "noop", null);

    @Nullable
    private final JdbcTemplate jdbcTemplate;
    private final Clock clock;
    private final String instanceId;
    @Nullable
    private final PlatformTransactionManager transactionManager;

    @Autowired
    public ScheduledTaskLock(
            JdbcTemplate jdbcTemplate,
            ObjectProvider<PlatformTransactionManager> transactionManagerProvider) {
        this(jdbcTemplate, Clock.systemUTC(), defaultInstanceId(),
                transactionManagerProvider == null ? null : transactionManagerProvider.getIfAvailable());
    }

    /** 便于单元测试注入固定时钟。 */
    public ScheduledTaskLock(JdbcTemplate jdbcTemplate, Clock clock) {
        this(jdbcTemplate, clock, defaultInstanceId(), null);
    }

    /** 便于单元测试模拟多节点抢锁与过期接管。 */
    public ScheduledTaskLock(JdbcTemplate jdbcTemplate, Clock clock, String instanceId) {
        this(jdbcTemplate, clock, instanceId, null);
    }

    private ScheduledTaskLock(
            @Nullable JdbcTemplate jdbcTemplate,
            Clock clock,
            String instanceId,
            @Nullable PlatformTransactionManager transactionManager) {
        this.jdbcTemplate = jdbcTemplate;
        this.clock = clock == null ? Clock.systemUTC() : clock;
        this.instanceId = StringUtils.hasText(instanceId) ? truncateOwner(instanceId) : defaultInstanceId();
        this.transactionManager = transactionManager;
    }

    /** 返回空实现（单测不依赖数据库时使用）。 */
    public static ScheduledTaskLock noop() {
        return NOOP;
    }

    /** Null-safe 快捷调用：lock 为 null 时直接执行任务，兼容 Mockito {@code @InjectMocks} 单测场景。 */
    public static boolean run(
            @Nullable ScheduledTaskLock lock, String taskKey, Duration lease, Runnable task) {
        if (lock == null) {
            task.run();
            return true;
        }
        return lock.runIfAcquired(taskKey, lease, task);
    }

    /**
     * 尝试抢占指定任务的分布式锁。
     *
     * @param taskKey 任务唯一键
     * @param lease   租约时长（必须大于 0）
     * @return {@code true} 表示抢锁成功；{@code false} 表示锁被其他节点持有或抢锁失败
     */
    public boolean tryAcquire(String taskKey, Duration lease) {
        validateArgs(taskKey, lease);
        if (jdbcTemplate == null) {
            return true;
        }
        try {
            return Boolean.TRUE.equals(executeInRequiresNew(() -> doTryAcquire(taskKey, lease)));
        } catch (Exception e) {
            log.warn("定时任务抢锁异常，本轮跳过执行 taskKey={} owner={}: {}",
                    taskKey, instanceId, e.getMessage());
            return false;
        }
    }

    /**
     * 释放当前节点持有的任务锁。释放异常仅记 warn 日志，不向上抛出以免掩盖业务异常。
     */
    public void release(String taskKey) {
        if (!StringUtils.hasText(taskKey) || jdbcTemplate == null) {
            return;
        }
        try {
            executeInRequiresNew(() -> jdbcTemplate.update(RELEASE_SQL, taskKey, instanceId));
        } catch (Exception e) {
            log.warn("定时任务释放锁异常 taskKey={} owner={}: {}",
                    taskKey, instanceId, e.getMessage());
        }
    }

    /**
     * 抢锁成功后执行任务并在 {@code finally} 中释放锁；未抢到锁则直接跳过。
     *
     * @return {@code true} 表示已抢到锁并执行；{@code false} 表示未抢到锁已跳过
     */
    public boolean runIfAcquired(String taskKey, Duration lease, Runnable task) {
        if (task == null) {
            throw new IllegalArgumentException("task must not be null");
        }
        if (!tryAcquire(taskKey, lease)) {
            log.debug("定时任务锁已被其他节点持有，跳过本轮执行 taskKey={}", taskKey);
            return false;
        }
        try {
            task.run();
            return true;
        } finally {
            release(taskKey);
        }
    }

    public String getInstanceId() {
        return instanceId;
    }

    private boolean doTryAcquire(String taskKey, Duration lease) {
        Instant now = clock.instant();
        Timestamp nowTs = toUtcTimestamp(now);
        Timestamp untilTs = toUtcTimestamp(now.plus(lease));

        int inserted = 0;
        try {
            inserted = jdbcTemplate.update(INSERT_SQL, taskKey, instanceId, untilTs, nowTs);
        } catch (DuplicateKeyException ignored) {
            inserted = 0;
        }
        if (inserted > 0) {
            return true;
        }

        int stolen = jdbcTemplate.update(STEAL_EXPIRED_SQL, instanceId, untilTs, nowTs, taskKey, nowTs);
        return stolen > 0;
    }

    private <T> T executeInRequiresNew(Supplier<T> action) {
        if (transactionManager == null) {
            return action.get();
        }
        TransactionTemplate template = new TransactionTemplate(transactionManager);
        template.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        return template.execute(status -> action.get());
    }

    private static void validateArgs(String taskKey, Duration lease) {
        if (!StringUtils.hasText(taskKey)) {
            throw new IllegalArgumentException("taskKey must not be blank");
        }
        if (lease == null || lease.isZero() || lease.isNegative()) {
            throw new IllegalArgumentException("lease must be positive");
        }
    }

    private static Timestamp toUtcTimestamp(Instant instant) {
        return Timestamp.valueOf(LocalDateTime.ofInstant(instant, ZoneOffset.UTC));
    }

    private static String defaultInstanceId() {
        String host = "unknown";
        try {
            host = InetAddress.getLocalHost().getHostName();
        } catch (Exception ignored) {
            // 无法解析主机名时使用默认值
        }
        long pid = ProcessHandle.current().pid();
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        return truncateOwner(host + ":" + pid + ":" + suffix);
    }

    private static String truncateOwner(String raw) {
        return raw.length() > 128 ? raw.substring(0, 128) : raw;
    }
}

package com.bu.management.config;

import java.net.InetAddress;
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
 *   <li>每次抢锁生成唯一 {@code owner}（{@code instanceId + ":" + randomToken}），避免同进程超租约重入误删新锁；</li>
 *   <li>{@code INSERT IGNORE INTO scheduled_task_lock ...} 原子插入新锁行；</li>
 *   <li>若锁行已存在，执行 {@code UPDATE ... WHERE task_key = ? AND locked_until <= ?} 抢占已过期租约；</li>
 *   <li>时间字段统一按 UTC {@link LocalDateTime} 直接通过 JDBC 4.2 绑定，避免 JVM / DB 时区双重转换偏差；</li>
 *   <li>任务结束后在 {@code finally} 中按 {@code task_key + locked_by} 精准释放：若尚未达到最小冷却时间
 *       {@code lockAtLeastFor}，则将 {@code locked_until} 收缩至冷却截止时刻以防多节点时钟偏差重跑，否则删除锁行。</li>
 * </ol>
 *
 * <p>当 Spring 容器存在 {@link PlatformTransactionManager} 时，抢锁与释放统一使用
 * {@code PROPAGATION_REQUIRES_NEW} 独立提交，避免外层 {@code @Transactional} 延迟提交或回滚导致锁状态异常。
 */
@Slf4j
@Component
public class ScheduledTaskLock {

    /** 默认最小持锁冷却时间，防止快执行/异步派发任务在多节点时钟偏差下重复触发。 */
    public static final Duration DEFAULT_LOCK_AT_LEAST_FOR = Duration.ofSeconds(30);

    private static final String INSERT_SQL =
            "INSERT IGNORE INTO scheduled_task_lock (task_key, locked_by, locked_until, updated_at) "
                    + "VALUES (?, ?, ?, ?)";

    private static final String STEAL_EXPIRED_SQL =
            "UPDATE scheduled_task_lock SET locked_by = ?, locked_until = ?, updated_at = ? "
                    + "WHERE task_key = ? AND locked_until <= ?";

    private static final String HOLD_UNTIL_SQL =
            "UPDATE scheduled_task_lock SET locked_until = ?, updated_at = ? "
                    + "WHERE task_key = ? AND locked_by = ?";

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

    /** Null-safe 快捷调用（显式指定最小冷却时间 {@code lockAtLeastFor}）。 */
    public static boolean run(
            @Nullable ScheduledTaskLock lock,
            String taskKey,
            Duration lease,
            Duration lockAtLeastFor,
            Runnable task) {
        if (lock == null) {
            task.run();
            return true;
        }
        return lock.runIfAcquired(taskKey, lease, lockAtLeastFor, task);
    }

    /**
     * 尝试抢占指定任务的分布式锁（使用节点级默认 {@code instanceId} 作为 {@code locked_by}）。
     *
     * @param taskKey 任务唯一键
     * @param lease   租约时长（必须大于 0）
     * @return {@code true} 表示抢锁成功；{@code false} 表示锁被其他节点持有或抢锁失败
     */
    public boolean tryAcquire(String taskKey, Duration lease) {
        return tryAcquireWithOwner(taskKey, lease, instanceId, clock.instant());
    }

    /**
     * 释放当前节点默认 {@code instanceId} 持有的任务锁。释放异常仅记 warn 日志，不向上抛出以免掩盖业务异常。
     */
    public void release(String taskKey) {
        releaseWithOwner(taskKey, instanceId, null);
    }

    /**
     * 抢锁成功后执行任务并在 {@code finally} 中按默认最小冷却时间释放锁；未抢到锁则直接跳过。
     *
     * @return {@code true} 表示已抢到锁并执行；{@code false} 表示未抢到锁已跳过
     */
    public boolean runIfAcquired(String taskKey, Duration lease, Runnable task) {
        validateArgs(taskKey, lease);
        return runIfAcquired(taskKey, lease, defaultMinLock(lease), task);
    }

    /**
     * 抢锁成功后执行任务并在 {@code finally} 中按指定最小冷却时间 {@code lockAtLeastFor} 释放锁；
     * 未抢到锁则直接跳过。
     *
     * @param taskKey        任务唯一键
     * @param lease          最大租约时长（必须大于 0）
     * @param lockAtLeastFor 最小冷却持锁时长（可为 {@link Duration#ZERO}，不超过 {@code lease}）
     * @param task           待执行任务
     * @return {@code true} 表示已抢到锁并执行；{@code false} 表示未抢到锁已跳过
     */
    public boolean runIfAcquired(
            String taskKey, Duration lease, @Nullable Duration lockAtLeastFor, Runnable task) {
        if (task == null) {
            throw new IllegalArgumentException("task must not be null");
        }
        validateArgs(taskKey, lease);
        Duration effectiveMinLock = clampMinLock(lease, lockAtLeastFor);

        Instant acquiredAt = clock.instant();
        String owner = newAcquisitionOwner();
        if (!tryAcquireWithOwner(taskKey, lease, owner, acquiredAt)) {
            log.debug("定时任务锁已被其他节点持有，跳过本轮执行 taskKey={}", taskKey);
            return false;
        }
        try {
            task.run();
            return true;
        } finally {
            Instant holdUntil = effectiveMinLock.isZero() ? null : acquiredAt.plus(effectiveMinLock);
            releaseWithOwner(taskKey, owner, holdUntil);
        }
    }

    public String getInstanceId() {
        return instanceId;
    }

    private boolean tryAcquireWithOwner(
            String taskKey, Duration lease, String owner, Instant acquiredAt) {
        validateArgs(taskKey, lease);
        if (jdbcTemplate == null) {
            return true;
        }
        try {
            return Boolean.TRUE.equals(
                    executeInRequiresNew(() -> doTryAcquire(taskKey, lease, owner, acquiredAt)));
        } catch (Exception e) {
            log.warn("定时任务抢锁异常，本轮跳过执行 taskKey={} owner={}: {}",
                    taskKey, owner, e.getMessage());
            return false;
        }
    }

    private void releaseWithOwner(String taskKey, String owner, @Nullable Instant holdUntil) {
        if (!StringUtils.hasText(taskKey) || jdbcTemplate == null) {
            return;
        }
        try {
            executeInRequiresNew(() -> {
                Instant now = clock.instant();
                if (holdUntil != null && now.isBefore(holdUntil)) {
                    return jdbcTemplate.update(
                            HOLD_UNTIL_SQL,
                            toUtcDateTime(holdUntil),
                            toUtcDateTime(now),
                            taskKey,
                            owner);
                }
                return jdbcTemplate.update(RELEASE_SQL, taskKey, owner);
            });
        } catch (Exception e) {
            log.warn("定时任务释放锁异常 taskKey={} owner={}: {}",
                    taskKey, owner, e.getMessage());
        }
    }

    private boolean doTryAcquire(String taskKey, Duration lease, String owner, Instant now) {
        LocalDateTime nowUtc = toUtcDateTime(now);
        LocalDateTime untilUtc = toUtcDateTime(now.plus(lease));

        int inserted = 0;
        try {
            inserted = jdbcTemplate.update(INSERT_SQL, taskKey, owner, untilUtc, nowUtc);
        } catch (DuplicateKeyException ignored) {
            inserted = 0;
        }
        if (inserted > 0) {
            return true;
        }

        int stolen = jdbcTemplate.update(STEAL_EXPIRED_SQL, owner, untilUtc, nowUtc, taskKey, nowUtc);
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

    private String newAcquisitionOwner() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        int maxPrefix = 128 - 1 - suffix.length();
        String prefix = instanceId.length() > maxPrefix ? instanceId.substring(0, maxPrefix) : instanceId;
        return prefix + ":" + suffix;
    }

    private static Duration defaultMinLock(Duration lease) {
        return lease.compareTo(DEFAULT_LOCK_AT_LEAST_FOR) < 0 ? lease : DEFAULT_LOCK_AT_LEAST_FOR;
    }

    private static Duration clampMinLock(Duration lease, @Nullable Duration lockAtLeastFor) {
        if (lockAtLeastFor == null || lockAtLeastFor.isZero()) {
            return Duration.ZERO;
        }
        if (lockAtLeastFor.isNegative()) {
            throw new IllegalArgumentException("lockAtLeastFor must not be negative");
        }
        return lockAtLeastFor.compareTo(lease) > 0 ? lease : lockAtLeastFor;
    }

    private static void validateArgs(String taskKey, Duration lease) {
        if (!StringUtils.hasText(taskKey)) {
            throw new IllegalArgumentException("taskKey must not be blank");
        }
        if (lease == null || lease.isZero() || lease.isNegative()) {
            throw new IllegalArgumentException("lease must be positive");
        }
    }

    private static LocalDateTime toUtcDateTime(Instant instant) {
        return LocalDateTime.ofInstant(instant, ZoneOffset.UTC);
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

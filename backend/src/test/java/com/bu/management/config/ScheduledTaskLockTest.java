package com.bu.management.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/**
 * 基于真实 H2（MySQL 兼容模式）验证 {@link ScheduledTaskLock} 的原子抢锁、互斥跳过、
 * 过期接管、同进程超租约重入防误删、最小冷却保护与异常释放语义。
 */
class ScheduledTaskLockTest {

    private static final Instant BASE_TIME = Instant.parse("2026-12-28T08:00:00Z");

    private JdbcTemplate jdbcTemplate;

    @BeforeEach
    void setUp() {
        DriverManagerDataSource dataSource = new DriverManagerDataSource(
                "jdbc:h2:mem:scheduled_task_lock_test;MODE=MySQL;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE",
                "sa",
                "");
        dataSource.setDriverClassName("org.h2.Driver");
        jdbcTemplate = new JdbcTemplate(dataSource);
        jdbcTemplate.execute("DROP TABLE IF EXISTS scheduled_task_lock");
        jdbcTemplate.execute("""
                CREATE TABLE scheduled_task_lock (
                    task_key     VARCHAR(128) NOT NULL,
                    locked_by    VARCHAR(128) NOT NULL,
                    locked_until DATETIME(3)  NOT NULL,
                    updated_at   DATETIME(3)  NOT NULL,
                    PRIMARY KEY (task_key)
                )
                """);
    }

    @Test
    @DisplayName("抢锁成功执行并在无冷却期时结束后释放锁")
    void acquiresRunsAndReleasesLock() {
        Clock clock = Clock.fixed(BASE_TIME, ZoneOffset.UTC);
        ScheduledTaskLock nodeA = new ScheduledTaskLock(jdbcTemplate, clock, "node-a");
        AtomicInteger runs = new AtomicInteger();

        boolean executed = nodeA.runIfAcquired("demo.task", Duration.ofMinutes(5), Duration.ZERO, () -> {
            runs.incrementAndGet();
            String owner = jdbcTemplate.queryForObject(
                    "SELECT locked_by FROM scheduled_task_lock WHERE task_key = ?",
                    String.class, "demo.task");
            assertThat(owner).startsWith("node-a:");
        });

        assertThat(executed).isTrue();
        assertThat(runs.get()).isEqualTo(1);
        Integer remaining = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM scheduled_task_lock WHERE task_key = ?",
                Integer.class, "demo.task");
        assertThat(remaining).isZero();
    }

    @Test
    @DisplayName("锁已被其他节点占用且未过期时跳过执行")
    void skipsWhenLockHeldByAnotherNode() {
        Clock clock = Clock.fixed(BASE_TIME, ZoneOffset.UTC);
        ScheduledTaskLock nodeA = new ScheduledTaskLock(jdbcTemplate, clock, "node-a");
        ScheduledTaskLock nodeB = new ScheduledTaskLock(jdbcTemplate, clock, "node-b");

        assertThat(nodeA.tryAcquire("demo.task", Duration.ofMinutes(5))).isTrue();

        AtomicInteger nodeBRuns = new AtomicInteger();
        boolean executed = nodeB.runIfAcquired("demo.task", Duration.ofMinutes(5), nodeBRuns::incrementAndGet);

        assertThat(executed).isFalse();
        assertThat(nodeBRuns.get()).isZero();
        String owner = jdbcTemplate.queryForObject(
                "SELECT locked_by FROM scheduled_task_lock WHERE task_key = ?",
                String.class, "demo.task");
        assertThat(owner).isEqualTo("node-a");
    }

    @Test
    @DisplayName("锁过期后可被另一节点接管，且旧节点延迟释放不会误删新节点锁")
    void expiredLockCanBeStolenAndOldOwnerCannotReleaseNewLock() {
        Clock t0 = Clock.fixed(BASE_TIME, ZoneOffset.UTC);
        Clock tExpired = Clock.fixed(BASE_TIME.plus(Duration.ofMinutes(5)), ZoneOffset.UTC);

        ScheduledTaskLock nodeA = new ScheduledTaskLock(jdbcTemplate, t0, "node-a");
        ScheduledTaskLock nodeB = new ScheduledTaskLock(jdbcTemplate, tExpired, "node-b");

        assertThat(nodeA.tryAcquire("demo.task", Duration.ofMinutes(5))).isTrue();
        assertThat(nodeB.tryAcquire("demo.task", Duration.ofMinutes(5))).isTrue();

        String ownerAfterSteal = jdbcTemplate.queryForObject(
                "SELECT locked_by FROM scheduled_task_lock WHERE task_key = ?",
                String.class, "demo.task");
        assertThat(ownerAfterSteal).isEqualTo("node-b");

        // 旧节点迟到释放不应删除已被 node-b 接管的锁
        nodeA.release("demo.task");
        String ownerAfterStaleRelease = jdbcTemplate.queryForObject(
                "SELECT locked_by FROM scheduled_task_lock WHERE task_key = ?",
                String.class, "demo.task");
        assertThat(ownerAfterStaleRelease).isEqualTo("node-b");

        // 新节点释放后锁行被清理
        nodeB.release("demo.task");
        Integer remaining = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM scheduled_task_lock WHERE task_key = ?",
                Integer.class, "demo.task");
        assertThat(remaining).isZero();
    }

    @Test
    @DisplayName("同一 ScheduledTaskLock 实例超租约重入时，旧执行结束不误删新执行的活锁")
    void sameInstanceOverrunReentryDoesNotDeleteNewActiveLock() {
        MutableClock clock = new MutableClock(BASE_TIME);
        ScheduledTaskLock singleNode = new ScheduledTaskLock(jdbcTemplate, clock, "node-same");
        AtomicReference<String> firstOwner = new AtomicReference<>();
        AtomicReference<String> secondOwner = new AtomicReference<>();

        boolean firstExecuted = singleNode.runIfAcquired("demo.reentry", Duration.ofMinutes(5), Duration.ZERO, () -> {
            firstOwner.set(jdbcTemplate.queryForObject(
                    "SELECT locked_by FROM scheduled_task_lock WHERE task_key = ?",
                    String.class, "demo.reentry"));

            // 模拟第一次执行超过租约后，同一进程内另一调度线程接管过期锁并保持持有（通过冷却期保留）
            clock.setInstant(BASE_TIME.plus(Duration.ofMinutes(5)));
            boolean secondExecuted = singleNode.runIfAcquired(
                    "demo.reentry",
                    Duration.ofMinutes(5),
                    Duration.ofMinutes(5),
                    () -> secondOwner.set(jdbcTemplate.queryForObject(
                            "SELECT locked_by FROM scheduled_task_lock WHERE task_key = ?",
                            String.class, "demo.reentry")));
            assertThat(secondExecuted).isTrue();
        });

        assertThat(firstExecuted).isTrue();
        assertThat(firstOwner.get()).isNotBlank();
        assertThat(secondOwner.get()).isNotBlank().isNotEqualTo(firstOwner.get());

        // 第一次执行 finally 结束后，第二次执行的活锁仍应完好保留
        String remainingOwner = jdbcTemplate.queryForObject(
                "SELECT locked_by FROM scheduled_task_lock WHERE task_key = ?",
                String.class, "demo.reentry");
        assertThat(remainingOwner).isEqualTo(secondOwner.get());
    }

    @Test
    @DisplayName("快执行任务在 lockAtLeastFor 冷却期内不删除锁，其他节点被互斥拦截，冷却过期后可接管")
    void holdsLockUntilLockAtLeastForOnFastCompletion() {
        MutableClock clock = new MutableClock(BASE_TIME);
        ScheduledTaskLock nodeA = new ScheduledTaskLock(jdbcTemplate, clock, "node-a");
        ScheduledTaskLock nodeB = new ScheduledTaskLock(jdbcTemplate, clock, "node-b");

        boolean executedA = nodeA.runIfAcquired(
                "email.sync.hourly", Duration.ofMinutes(15), Duration.ofMinutes(5), () -> {
                    // 模拟异步派发仅耗时 50ms
                    clock.setInstant(BASE_TIME.plusMillis(50));
                });
        assertThat(executedA).isTrue();

        // 冷却期内锁行应保留，且 locked_until 收缩至 acquiredAt + 5m
        LocalDateTime lockedUntil = jdbcTemplate.queryForObject(
                "SELECT locked_until FROM scheduled_task_lock WHERE task_key = ?",
                LocalDateTime.class, "email.sync.hourly");
        assertThat(lockedUntil)
                .isEqualTo(LocalDateTime.ofInstant(BASE_TIME.plus(Duration.ofMinutes(5)), ZoneOffset.UTC));

        // 冷却期内其他节点（如 NTP 偏差 1 秒）应被互斥拦截
        clock.setInstant(BASE_TIME.plusSeconds(1));
        AtomicInteger nodeBRuns = new AtomicInteger();
        assertThat(nodeB.runIfAcquired(
                "email.sync.hourly", Duration.ofMinutes(15), Duration.ofMinutes(5), nodeBRuns::incrementAndGet))
                .isFalse();
        assertThat(nodeBRuns.get()).isZero();

        // 冷却期到期后其他节点可正常接管
        clock.setInstant(BASE_TIME.plus(Duration.ofMinutes(5)));
        assertThat(nodeB.runIfAcquired(
                "email.sync.hourly", Duration.ofMinutes(15), Duration.ZERO, nodeBRuns::incrementAndGet))
                .isTrue();
        assertThat(nodeBRuns.get()).isEqualTo(1);
    }

    @Test
    @DisplayName("任务抛出异常时仍释放锁并透传业务异常")
    void releasesLockEvenWhenTaskThrows() {
        Clock clock = Clock.fixed(BASE_TIME, ZoneOffset.UTC);
        ScheduledTaskLock nodeA = new ScheduledTaskLock(jdbcTemplate, clock, "node-a");

        assertThatThrownBy(() -> nodeA.runIfAcquired("demo.task", Duration.ofMinutes(5), Duration.ZERO, () -> {
            throw new IllegalStateException("boom");
        })).isInstanceOf(IllegalStateException.class).hasMessage("boom");

        Integer remaining = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM scheduled_task_lock WHERE task_key = ?",
                Integer.class, "demo.task");
        assertThat(remaining).isZero();
    }

    private static final class MutableClock extends Clock {
        private Instant current;

        private MutableClock(Instant initial) {
            this.current = initial;
        }

        private void setInstant(Instant next) {
            this.current = next;
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return current;
        }
    }
}

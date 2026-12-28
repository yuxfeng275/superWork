package com.bu.management.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/**
 * 基于真实 H2（MySQL 兼容模式）验证 {@link ScheduledTaskLock} 的原子抢锁、互斥跳过、过期接管与异常释放语义。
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
    @DisplayName("抢锁成功执行并在结束后释放锁")
    void acquiresRunsAndReleasesLock() {
        Clock clock = Clock.fixed(BASE_TIME, ZoneOffset.UTC);
        ScheduledTaskLock nodeA = new ScheduledTaskLock(jdbcTemplate, clock, "node-a");
        AtomicInteger runs = new AtomicInteger();

        boolean executed = nodeA.runIfAcquired("demo.task", Duration.ofMinutes(5), () -> {
            runs.incrementAndGet();
            Integer countWhileRunning = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM scheduled_task_lock WHERE task_key = ? AND locked_by = ?",
                    Integer.class, "demo.task", "node-a");
            assertThat(countWhileRunning).isEqualTo(1);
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
    @DisplayName("任务抛出异常时仍释放锁并透传业务异常")
    void releasesLockEvenWhenTaskThrows() {
        Clock clock = Clock.fixed(BASE_TIME, ZoneOffset.UTC);
        ScheduledTaskLock nodeA = new ScheduledTaskLock(jdbcTemplate, clock, "node-a");

        assertThatThrownBy(() -> nodeA.runIfAcquired("demo.task", Duration.ofMinutes(5), () -> {
            throw new IllegalStateException("boom");
        })).isInstanceOf(IllegalStateException.class).hasMessage("boom");

        Integer remaining = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM scheduled_task_lock WHERE task_key = ?",
                Integer.class, "demo.task");
        assertThat(remaining).isZero();
    }
}

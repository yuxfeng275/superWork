package com.bu.management.orchestration;

import static org.assertj.core.api.Assertions.assertThat;

import com.bu.management.entity.AiRun;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

/** 真实 H2：同一 owner 并发领取只有一个赢家；有效租约不可重入；过期后换代恢复。 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:night_run_lease;MODE=MySQL;DB_CLOSE_DELAY=-1;"
                + "DATABASE_TO_LOWER=TRUE;LOCK_TIMEOUT=30000;NON_KEYWORDS=USER"
})
@ActiveProfiles("test")
class NightRunLeaseDbTest {

    private static final Long OWNER = 7L;
    private static final Long PROJECT = 11L;
    private static final LocalDate BIZ_DATE = LocalDate.of(2026, 12, 4);

    @Autowired private AiRunService runService;
    @Autowired private JdbcTemplate jdbc;

    @BeforeEach
    void setUp() {
        jdbc.execute("DROP TABLE IF EXISTS ai_run");
        jdbc.execute("""
                CREATE TABLE ai_run (
                    id BIGINT AUTO_INCREMENT PRIMARY KEY,
                    run_no VARCHAR(32) NOT NULL,
                    kind VARCHAR(24) NOT NULL,
                    sop_code VARCHAR(64) NOT NULL,
                    sop_version INT NOT NULL,
                    project_id BIGINT NULL,
                    owner_user_id BIGINT NOT NULL,
                    biz_date DATE NOT NULL,
                    trigger_source VARCHAR(24) NOT NULL,
                    status VARCHAR(16) NOT NULL,
                    epoch INT NOT NULL DEFAULT 0,
                    lease_owner VARCHAR(64) NULL,
                    lease_expires_at TIMESTAMP NULL,
                    attempt INT NOT NULL DEFAULT 0,
                    summary VARCHAR(1000) NULL,
                    started_at TIMESTAMP NULL,
                    finished_at TIMESTAMP NULL,
                    created_at TIMESTAMP NOT NULL,
                    updated_at TIMESTAMP NOT NULL,
                    CONSTRAINT uk_run_biz UNIQUE (kind, sop_code, project_id, owner_user_id, biz_date)
                )
                """);
    }

    @AfterEach
    void tearDown() {
        jdbc.execute("DROP TABLE IF EXISTS ai_run");
    }

    @Test
    @DisplayName("同 owner 两线程领取 PENDING：只一个 acquired，epoch 只涨一次")
    void sameOwnerConcurrentClaimHasOneWinner() throws Exception {
        AiRun run = createRun();
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch start = new CountDownLatch(1);
        try {
            Future<AiRunService.ClaimResult> a = pool.submit(() -> {
                start.await();
                return runService.claimForExecution(run.getId(), "night-batch",
                        Duration.ofMinutes(30), AiRunService.ClaimMode.NORMAL);
            });
            Future<AiRunService.ClaimResult> b = pool.submit(() -> {
                start.await();
                return runService.claimForExecution(run.getId(), "night-batch",
                        Duration.ofMinutes(30), AiRunService.ClaimMode.NORMAL);
            });
            start.countDown();
            List<AiRunService.ClaimResult> results = List.of(
                    a.get(10, TimeUnit.SECONDS), b.get(10, TimeUnit.SECONDS));

            assertThat(results.stream().filter(AiRunService.ClaimResult::acquired).count())
                    .isEqualTo(1);
            assertThat(jdbc.queryForObject("SELECT epoch FROM ai_run WHERE id=?",
                    Integer.class, run.getId())).isEqualTo(1);
            assertThat(jdbc.queryForObject("SELECT lease_owner FROM ai_run WHERE id=?",
                    String.class, run.getId())).isEqualTo("night-batch");
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("有效租约同 owner 不能第二赢家；到期后可换代恢复")
    void validLeaseBlocksSecondClaimAndExpiredLeaseRecovers() {
        AiRun run = createRun();
        AiRunService.ClaimResult first = runService.claimForExecution(
                run.getId(), "night-batch", Duration.ofMinutes(30),
                AiRunService.ClaimMode.NORMAL);
        assertThat(first.acquired()).isTrue();

        AiRunService.ClaimResult sameOwner = runService.claimForExecution(
                run.getId(), "night-batch", Duration.ofMinutes(30),
                AiRunService.ClaimMode.NORMAL);
        assertThat(sameOwner.acquired()).isFalse();
        assertThat(sameOwner.run().getEpoch()).isEqualTo(1);

        jdbc.update("UPDATE ai_run SET lease_expires_at=? WHERE id=?",
                java.sql.Timestamp.valueOf(LocalDateTime.now().minusSeconds(1)), run.getId());
        AiRunService.ClaimResult recovered = runService.claimForExecution(
                run.getId(), "night-batch", Duration.ofMinutes(30),
                AiRunService.ClaimMode.RECOVERY);
        assertThat(recovered.acquired()).isTrue();
        assertThat(recovered.run().getEpoch()).isEqualTo(2);
    }

    @Test
    @DisplayName("延迟审批不能抢恢复进程的有效 RUNNING 租约；输方返回实际 epoch2")
    void delayedApprovalCannotStealActiveRecoveryLease() {
        AiRun run = createRun();
        assertThat(runService.claimForExecution(run.getId(), "night-batch",
                Duration.ofMinutes(30), AiRunService.ClaimMode.NORMAL).acquired()).isTrue();
        jdbc.update("UPDATE ai_run SET lease_expires_at=? WHERE id=?",
                java.sql.Timestamp.valueOf(LocalDateTime.now().minusSeconds(1)), run.getId());
        AiRunService.ClaimResult recovery = runService.claimForExecution(
                run.getId(), "night-batch", Duration.ofMinutes(30),
                AiRunService.ClaimMode.RECOVERY);
        assertThat(recovery.acquired()).isTrue();
        assertThat(recovery.run().getEpoch()).isEqualTo(2);

        AiRunService.ClaimResult delayedApproval = runService.claimForExecution(
                run.getId(), "night-batch", Duration.ofMinutes(30),
                AiRunService.ClaimMode.APPROVED);

        assertThat(delayedApproval.acquired()).isFalse();
        assertThat(delayedApproval.run().getEpoch()).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT epoch FROM ai_run WHERE id=?",
                Integer.class, run.getId())).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT lease_owner FROM ai_run WHERE id=?",
                String.class, run.getId())).isEqualTo("night-batch");
    }

    @Test
    @DisplayName("恢复与审批续跑并发：只有一方推进 epoch，不能第二次开模型")
    void recoveryAndApprovalRaceHasOneWinner() throws Exception {
        AiRun run = createRun();
        assertThat(runService.claimForExecution(run.getId(), "night-batch",
                Duration.ofMinutes(30), AiRunService.ClaimMode.NORMAL).acquired()).isTrue();
        jdbc.update("UPDATE ai_run SET lease_expires_at=? WHERE id=?",
                java.sql.Timestamp.valueOf(LocalDateTime.now().minusSeconds(1)), run.getId());

        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch start = new CountDownLatch(1);
        try {
            Future<AiRunService.ClaimResult> recovery = pool.submit(() -> {
                start.await();
                return runService.claimForExecution(run.getId(), "night-batch",
                        Duration.ofMinutes(30), AiRunService.ClaimMode.RECOVERY);
            });
            Future<AiRunService.ClaimResult> approval = pool.submit(() -> {
                start.await();
                return runService.claimForExecution(run.getId(), "night-batch",
                        Duration.ofMinutes(30), AiRunService.ClaimMode.APPROVED);
            });
            start.countDown();
            List<AiRunService.ClaimResult> results = List.of(
                    recovery.get(10, TimeUnit.SECONDS), approval.get(10, TimeUnit.SECONDS));

            assertThat(results.stream().filter(AiRunService.ClaimResult::acquired).count())
                    .isEqualTo(1);
            assertThat(jdbc.queryForObject("SELECT epoch FROM ai_run WHERE id=?",
                    Integer.class, run.getId())).isEqualTo(2);
            assertThat(jdbc.queryForObject("SELECT lease_owner FROM ai_run WHERE id=?",
                    String.class, run.getId())).isEqualTo("night-batch");
        } finally {
            pool.shutdownNow();
        }
    }

    private AiRun createRun() {
        return runService.createOrGet(new AiRunService.CreateRun(
                "NIGHT_BATCH", NightBatchService.SOP_CODE, NightBatchService.SOP_VERSION,
                PROJECT, OWNER, BIZ_DATE, "AUTOLOOP"));
    }
}

package com.bu.management.orchestration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.bu.management.capability.CapabilityContext;
import com.bu.management.entity.AiRun;
import com.bu.management.entity.AiRunNode;
import com.bu.management.mapper.AiRunMapper;
import com.bu.management.mapper.AiRunNodeMapper;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

/** 旧回调过了终验后，真正写库前仍要用同一 run 锁重验代次/租约。 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:night_write_guard;MODE=MySQL;DB_CLOSE_DELAY=-1;"
                + "DATABASE_TO_LOWER=TRUE;LOCK_TIMEOUT=30000;NON_KEYWORDS=USER"
})
@ActiveProfiles("test")
class NightWriteLeaseGuardDbTest {

    private static final Long OWNER = 7L;
    private static final Long PROJECT = 11L;
    private static final LocalDate BIZ_DATE = LocalDate.of(2026, 12, 4);

    @Autowired private AiRunService runService;
    @Autowired private AiRunMapper runMapper;
    @Autowired private AiRunNodeMapper nodeMapper;
    @Autowired private NightWriteLeaseGuard guard;
    @Autowired private JdbcTemplate jdbc;

    @BeforeEach
    void setUp() {
        dropTables();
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
                    updated_at TIMESTAMP NOT NULL
                )
                """);
        jdbc.execute("""
                CREATE TABLE ai_run_node (
                    id BIGINT AUTO_INCREMENT PRIMARY KEY,
                    run_id BIGINT NOT NULL,
                    node_key VARCHAR(64) NOT NULL,
                    seq INT NOT NULL,
                    executor_kind VARCHAR(16) NOT NULL,
                    status VARCHAR(16) NOT NULL,
                    attempt INT NOT NULL DEFAULT 0,
                    max_attempt INT NOT NULL DEFAULT 2,
                    rework_count INT NOT NULL DEFAULT 0,
                    epoch INT NOT NULL DEFAULT 0,
                    deps VARCHAR(300) NULL,
                    gate_required TINYINT NOT NULL DEFAULT 0,
                    executor_session_id VARCHAR(120) NULL,
                    input_json VARCHAR(1000) NULL,
                    output_json VARCHAR(1000) NULL,
                    error_code VARCHAR(64) NULL,
                    error_message VARCHAR(1000) NULL,
                    started_at TIMESTAMP NULL,
                    finished_at TIMESTAMP NULL,
                    CONSTRAINT uk_node UNIQUE (run_id, node_key)
                )
                """);
    }

    @AfterEach
    void tearDown() {
        dropTables();
    }

    @Test
    @DisplayName("持有有效租约时写入通过；新代领取后旧回调在 handler 前被拒")
    void oldCallbackCannotWriteAfterNewClaim() {
        AiRun run = runService.createOrGet(new AiRunService.CreateRun(
                "NIGHT_BATCH", NightBatchService.SOP_CODE, NightBatchService.SOP_VERSION,
                PROJECT, OWNER, BIZ_DATE, "AUTOLOOP"));
        AiRun claimed = runService.claim(run.getId(), "night-batch", Duration.ofMinutes(30));
        AiRunNode node = new AiRunNode();
        node.setRunId(run.getId());
        node.setNodeKey("brief");
        node.setSeq(3);
        node.setExecutorKind("sidecar");
        node.setStatus(NodeStatus.RUNNING.name());
        node.setAttempt(1);
        node.setMaxAttempt(2);
        node.setReworkCount(0);
        node.setEpoch(claimed.getEpoch());
        node.setDeps("[\"draft\"]");
        node.setGateRequired(0);
        nodeMapper.insert(node);

        CapabilityContext.NightExecution exec = new CapabilityContext.NightExecution(
                run.getId(), node.getId(), 1, "brief", BIZ_DATE, BIZ_DATE.plusDays(3));
        CapabilityContext ctx = CapabilityContext.orchestrated(
                OWNER, "agent-run", true, exec);

        AtomicInteger writes = new AtomicInteger();
        assertThat(guard.withinActiveRun(ctx, () -> writes.incrementAndGet())).isEqualTo(1);

        jdbc.update("UPDATE ai_run SET lease_expires_at=? WHERE id=?",
                java.sql.Timestamp.valueOf(LocalDateTime.now().minusMinutes(1)), run.getId());
        assertThat(runService.claimForExecution(run.getId(), "night-batch",
                Duration.ofMinutes(30), AiRunService.ClaimMode.RECOVERY).acquired()).isTrue();

        assertThatThrownBy(() -> guard.withinActiveRun(ctx, () -> writes.incrementAndGet()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("已拒绝");
        assertThat(writes).hasValue(1);
    }

    private void dropTables() {
        jdbc.execute("DROP TABLE IF EXISTS ai_run_node");
        jdbc.execute("DROP TABLE IF EXISTS ai_run");
    }
}

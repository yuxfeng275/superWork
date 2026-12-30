package com.bu.management.orchestration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.bu.management.entity.AiGate;
import com.bu.management.entity.AiRun;
import com.bu.management.entity.AiRunNode;
import com.bu.management.mapper.AiGateMapper;
import com.bu.management.mapper.AiRunNodeMapper;
import java.time.LocalDate;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

/** 真实批准入口：实际 AiArtifactService + mapper + H2，决策制品与 gate/node/run 同事务。 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:night_gate_artifact;MODE=MySQL;DB_CLOSE_DELAY=-1;"
                + "DATABASE_TO_LOWER=TRUE;LOCK_TIMEOUT=30000;NON_KEYWORDS=USER"
})
@ActiveProfiles("test")
class NightGateArtifactDbTest {

    private static final Long OWNER = 7L;
    private static final Long PROJECT = 11L;
    private static final Long ASSIGNEE = 9L;

    @Autowired private AiGateService gateService;
    @Autowired private AiRunService runService;
    @Autowired private AiGateMapper gateMapper;
    @Autowired private AiRunNodeMapper nodeMapper;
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
                    updated_at TIMESTAMP NOT NULL,
                    CONSTRAINT uk_run_biz UNIQUE (kind, sop_code, project_id, owner_user_id, biz_date)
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
        jdbc.execute("""
                CREATE TABLE ai_gate (
                    id BIGINT AUTO_INCREMENT PRIMARY KEY,
                    run_id BIGINT NOT NULL,
                    node_id BIGINT NOT NULL,
                    status VARCHAR(16) NOT NULL,
                    assignee_user_id BIGINT NOT NULL,
                    requested_from_status VARCHAR(16) NOT NULL,
                    requested_attempt INT NOT NULL,
                    requested_rework INT NOT NULL,
                    question VARCHAR(500) NULL,
                    decision VARCHAR(1000) NULL,
                    reject_to VARCHAR(64) NULL,
                    artifact_id BIGINT NULL,
                    decided_by BIGINT NULL,
                    decided_at TIMESTAMP NULL,
                    due_at TIMESTAMP NULL,
                    created_at TIMESTAMP NOT NULL
                )
                """);
        jdbc.execute("""
                CREATE TABLE ai_artifact (
                    id BIGINT AUTO_INCREMENT PRIMARY KEY,
                    project_id BIGINT NOT NULL,
                    owner_user_id BIGINT NOT NULL,
                    task_id VARCHAR(64) NULL,
                    run_id BIGINT NULL,
                    node_id BIGINT NULL,
                    attempt INT NULL,
                    kind VARCHAR(24) NOT NULL,
                    title VARCHAR(300) NOT NULL,
                    content CLOB NULL,
                    evidence CLOB NULL,
                    repo_id BIGINT NULL,
                    branch VARCHAR(120) NULL,
                    mr_url VARCHAR(500) NULL,
                    commit_sha VARCHAR(64) NULL,
                    test_summary CLOB NULL,
                    status VARCHAR(16) NOT NULL DEFAULT 'DRAFT',
                    reject_reason VARCHAR(500) NULL,
                    reviewer_id BIGINT NULL,
                    decided_at TIMESTAMP NULL,
                    created_at TIMESTAMP NOT NULL,
                    updated_at TIMESTAMP NOT NULL
                )
                """);
    }

    @AfterEach
    void tearDown() {
        dropTables();
    }

    @Test
    @DisplayName("真实 AiArtifactService：一次批准只落一份 DECISION，绑定 gate 且 run 可接续")
    void realArtifactServicePersistsOneDecisionAndContinuation() {
        Waiting waiting = waitingRun();

        AiGate done = gateService.approve(waiting.gate().getId(), ASSIGNEE, "可以", 1, 0);

        assertThat(done.getStatus()).isEqualTo(AiGateService.STATUS_APPROVED);
        assertThat(done.getArtifactId()).isNotNull();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ai_artifact WHERE kind='DECISION'",
                Integer.class)).isEqualTo(1);
        Map<String, Object> artifact = jdbc.queryForMap(
                "SELECT project_id, owner_user_id, kind, status, evidence FROM ai_artifact WHERE id=?",
                done.getArtifactId());
        assertThat(((Number) artifact.get("project_id")).longValue()).isEqualTo(PROJECT);
        assertThat(((Number) artifact.get("owner_user_id")).longValue()).isEqualTo(ASSIGNEE);
        assertThat(artifact.get("kind")).isEqualTo("DECISION");
        assertThat(artifact.get("status")).isEqualTo("DRAFT");
        assertThat(artifact.get("evidence")).isEqualTo("[]");
        assertThat(jdbc.queryForObject("SELECT artifact_id FROM ai_gate WHERE id=?",
                Long.class, waiting.gate().getId())).isEqualTo(done.getArtifactId());
        assertThat(jdbc.queryForObject("SELECT decided_by FROM ai_gate WHERE id=?",
                Long.class, waiting.gate().getId())).isEqualTo(ASSIGNEE);
        assertThat(jdbc.queryForObject("SELECT status FROM ai_run_node WHERE id=?",
                String.class, waiting.node().getId())).isEqualTo("SUCCEEDED");
        assertThat(runService.require(waiting.run().getId()).getStatus()).isEqualTo("RUNNING");

        AiRunService.ClaimResult continuation = runService.claimForExecution(
                waiting.run().getId(), "night-batch", java.time.Duration.ofMinutes(30),
                AiRunService.ClaimMode.APPROVED);
        assertThat(continuation.acquired()).isTrue();
        assertThat(continuation.run().getEpoch()).isEqualTo(2);

        assertThatThrownBy(() -> gateService.approve(waiting.gate().getId(), ASSIGNEE,
                "再批一次", 1, 0))
                .isInstanceOf(IllegalStateException.class);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ai_artifact WHERE kind='DECISION'",
                Integer.class)).isEqualTo(1);
    }

    @Test
    @DisplayName("真实制品写入失败：gate/node/run 整体回滚，不留批准半行")
    void realArtifactFailureRollsBackGateNodeAndRun() {
        Waiting waiting = waitingRun();
        jdbc.execute("DROP TABLE ai_artifact");

        assertThatThrownBy(() -> gateService.approve(waiting.gate().getId(), ASSIGNEE, "可以", 1, 0))
                .isInstanceOf(RuntimeException.class);

        AiGate gate = gateMapper.selectById(waiting.gate().getId());
        assertThat(gate.getStatus()).isEqualTo(AiGateService.STATUS_PENDING);
        assertThat(gate.getDecidedAt()).isNull();
        assertThat(jdbc.queryForObject("SELECT status FROM ai_run_node WHERE id=?",
                String.class, waiting.node().getId())).isEqualTo("WAITING_GATE");
        assertThat(runService.require(waiting.run().getId()).getStatus()).isEqualTo("WAITING_HUMAN");
    }

    private Waiting waitingRun() {
        AiRun run = runService.createOrGet(new AiRunService.CreateRun(
                "NIGHT_BATCH", NightBatchService.SOP_CODE, NightBatchService.SOP_VERSION,
                PROJECT, OWNER, LocalDate.of(2026, 12, 4), "AUTOLOOP"));
        run = runService.claim(run.getId(), "night-batch", java.time.Duration.ofMinutes(30));
        jdbc.update("UPDATE ai_run SET status='WAITING_HUMAN', lease_owner=NULL, lease_expires_at=NULL WHERE id=?",
                run.getId());
        AiRunNode node = new AiRunNode();
        node.setRunId(run.getId());
        node.setNodeKey("draft");
        node.setSeq(2);
        node.setExecutorKind("sidecar");
        node.setStatus("WAITING_GATE");
        node.setAttempt(1);
        node.setMaxAttempt(2);
        node.setReworkCount(0);
        node.setEpoch(run.getEpoch());
        node.setDeps("[\"facts\"]");
        node.setGateRequired(1);
        nodeMapper.insert(node);

        AiGate gate = new AiGate();
        gate.setRunId(run.getId());
        gate.setNodeId(node.getId());
        gate.setStatus(AiGateService.STATUS_PENDING);
        gate.setAssigneeUserId(ASSIGNEE);
        gate.setRequestedFromStatus("WAITING_GATE");
        gate.setRequestedAttempt(1);
        gate.setRequestedRework(0);
        gate.setQuestion("请确认");
        gate.setCreatedAt(java.time.LocalDateTime.now());
        gateMapper.insert(gate);
        return new Waiting(runService.require(run.getId()), node, gate);
    }

    private void dropTables() {
        jdbc.execute("DROP TABLE IF EXISTS ai_artifact");
        jdbc.execute("DROP TABLE IF EXISTS ai_gate");
        jdbc.execute("DROP TABLE IF EXISTS ai_run_node");
        jdbc.execute("DROP TABLE IF EXISTS ai_run");
    }

    private record Waiting(AiRun run, AiRunNode node, AiGate gate) {
    }
}

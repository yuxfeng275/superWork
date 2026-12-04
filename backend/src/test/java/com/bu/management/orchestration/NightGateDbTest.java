package com.bu.management.orchestration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.bu.management.entity.AiArtifact;
import com.bu.management.entity.AiGate;
import com.bu.management.entity.AiRun;
import com.bu.management.entity.AiRunNode;
import com.bu.management.mapper.AiGateMapper;
import com.bu.management.mapper.AiRunMapper;
import com.bu.management.mapper.AiRunNodeMapper;
import com.bu.management.service.AiArtifactService;
import java.time.LocalDate;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.mockito.ArgumentCaptor;
import org.springframework.test.context.ActiveProfiles;

/** 夜间闸门：暂停/审批/历史半途都按同一 run 行锁和短事务落库。 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:night_gate;MODE=MySQL;DB_CLOSE_DELAY=-1;"
                + "DATABASE_TO_LOWER=TRUE;LOCK_TIMEOUT=30000;NON_KEYWORDS=USER"
})
@ActiveProfiles("test")
class NightGateDbTest {

    private static final Long OWNER = 7L;
    private static final Long PROJECT = 11L;
    private static final Long ASSIGNEE = 9L;

    @SpyBean private AiGateService gateService;
    @Autowired private AiRunService runService;
    @Autowired private AiGateMapper gateMapper;
    @Autowired private AiRunMapper runMapper;
    @Autowired private AiRunNodeMapper nodeMapper;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private DataSource dataSource;
    @MockBean private AiArtifactService artifactService;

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
                CREATE TABLE ai_invocation (
                    id BIGINT AUTO_INCREMENT PRIMARY KEY,
                    run_id BIGINT NULL,
                    node_id BIGINT NULL,
                    attempt INT NULL,
                    tool_name VARCHAR(100) NULL,
                    status VARCHAR(16) NOT NULL,
                    result_json CLOB NULL,
                    created_at TIMESTAMP NULL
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
    }

    @AfterEach
    void tearDown() {
        dropTables();
    }

    @Test
    @DisplayName("暂停边界：节点等待、gate 待审、run 等待一起提交，租约清空")
    void pauseNodeGateAndRunAtomically() {
        AiRun run = runningRun();
        AiRunNode node = insertNode(run.getId(), "draft", 2, "RUNNING", 1, 1);

        AiGate gate = gateService.requestNightGateAndPause(run.getId(), node.getId(),
                run.getEpoch(), 1, ASSIGNEE, "请确认", null, "{\"summary\":\"方案\"}");

        assertThat(gate.getStatus()).isEqualTo(AiGateService.STATUS_PENDING);
        assertThat(nodeStatus(node.getId())).isEqualTo("WAITING_GATE");
        AiRun after = runService.require(run.getId());
        assertThat(after.getStatus()).isEqualTo("WAITING_HUMAN");
        assertThat(after.getLeaseOwner()).isNull();
        assertThat(after.getLeaseExpiresAt()).isNull();
        assertThat(countGates(run.getId())).isEqualTo(1);
    }

    @Test
    @DisplayName("旧 epoch 或过期租约：暂停事务零行，不插 gate、不改 node/run")
    void staleEpochOrExpiredLeaseCannotPause() {
        AiRun run = runningRun();
        AiRunNode node = insertNode(run.getId(), "draft", 2, "RUNNING", 1, 1);
        jdbc.update("UPDATE ai_run SET epoch=2 WHERE id=?", run.getId());

        assertThatThrownBy(() -> gateService.requestNightGateAndPause(run.getId(), node.getId(),
                1, 1, ASSIGNEE, "请确认", null, "{\"summary\":\"方案\"}"))
                .isInstanceOf(IllegalStateException.class);
        assertThat(countGates(run.getId())).isZero();
        assertThat(nodeStatus(node.getId())).isEqualTo("RUNNING");

        AiRun second = runningRun(LocalDate.of(2026, 12, 5));
        AiRunNode secondNode = insertNode(second.getId(), "draft", 2, "RUNNING", 1, 1);
        jdbc.update("UPDATE ai_run SET lease_expires_at=? WHERE id=?",
                java.sql.Timestamp.valueOf(java.time.LocalDateTime.now().minusMinutes(1)),
                second.getId());
        assertThatThrownBy(() -> gateService.requestNightGateAndPause(second.getId(),
                secondNode.getId(), 1, 1, ASSIGNEE, "请确认", null, "{\"summary\":\"方案\"}"))
                .isInstanceOf(IllegalStateException.class);
        assertThat(countGates(second.getId())).isZero();
    }

    @Test
    @DisplayName("等锁跨过到期点：取得 run 锁后重新取时，旧进程零 gate、零 node/run 改写")
    void lockWaitAcrossLeaseExpiryCannotPause() throws Exception {
        AiRun run = runningRun();
        AiRunNode node = insertNode(run.getId(), "draft", 2, "RUNNING", 1, 1);
        CountDownLatch entered = new CountDownLatch(1);
        doAnswer(invocation -> {
            entered.countDown();
            return invocation.callRealMethod();
        }).when(gateService).requestNightGateAndPause(anyLong(), anyLong(), any(Integer.class),
                any(Integer.class), anyLong(), any(), any(), any());

        ExecutorService pool = Executors.newSingleThreadExecutor();
        try (Connection holder = dataSource.getConnection()) {
            holder.setAutoCommit(false);
            try (PreparedStatement lock = holder.prepareStatement(
                    "SELECT id FROM ai_run WHERE id=? FOR UPDATE")) {
                lock.setLong(1, run.getId());
                lock.executeQuery().close();
            }
            Future<AiGate> future = pool.submit(() -> gateService.requestNightGateAndPause(
                    run.getId(), node.getId(), 1, 1, ASSIGNEE, "请确认", null,
                    "{\"summary\":\"方案\"}"));

            // latch 确认服务已进入方法、正在尝试拿 run 锁；此时再制造“锁等待跨到期”。
            assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
            java.time.LocalDateTime soon = java.time.LocalDateTime.now().plusSeconds(1);
            try (PreparedStatement update = holder.prepareStatement(
                    "UPDATE ai_run SET lease_expires_at=? WHERE id=?")) {
                update.setTimestamp(1, java.sql.Timestamp.valueOf(soon));
                update.setLong(2, run.getId());
                update.executeUpdate();
            }
            Thread.sleep(1300L);
            holder.commit();

            assertThatThrownBy(() -> future.get(5, TimeUnit.SECONDS))
                    .isInstanceOf(java.util.concurrent.ExecutionException.class)
                    .hasCauseInstanceOf(IllegalStateException.class);
        } finally {
            pool.shutdownNow();
        }

        assertThat(countGates(run.getId())).isZero();
        assertThat(nodeStatus(node.getId())).isEqualTo("RUNNING");
        assertThat(runService.require(run.getId()).getStatus()).isEqualTo("RUNNING");
    }

    @Test
    @DisplayName("审批原子提交：gate APPROVED、节点 SUCCEEDED、决策制品绑定、run 可领取")
    void approvePersistsGateNodeArtifactAndContinuationState() {
        Waiting waiting = waitingRun();
        AiArtifact artifact = new AiArtifact();
        artifact.setId(55L);
        when(artifactService.create(anyLong(), anyLong(), any())).thenReturn(artifact);

        AiGate done = gateService.approve(waiting.gate().getId(), ASSIGNEE, "可以", 1, 0);

        assertThat(done.getStatus()).isEqualTo(AiGateService.STATUS_APPROVED);
        assertThat(done.getArtifactId()).isEqualTo(55L);
        assertThat(nodeStatus(waiting.node().getId())).isEqualTo("SUCCEEDED");
        assertThat(jdbc.queryForObject("SELECT artifact_id FROM ai_gate WHERE id=?",
                Long.class, waiting.gate().getId())).isEqualTo(55L);
        ArgumentCaptor<AiArtifactService.ArtifactCreateRequest> request =
                ArgumentCaptor.forClass(AiArtifactService.ArtifactCreateRequest.class);
        verify(artifactService).create(eq(ASSIGNEE), eq(PROJECT), request.capture());
        assertThat(request.getValue().content())
                .contains("\"requestedAttempt\":1")
                .contains("\"requestedRework\":0")
                .contains("\"decidedBy\":9");
        AiRun after = runService.require(waiting.run().getId());
        assertThat(after.getStatus()).isEqualTo("RUNNING");
        assertThat(after.getLeaseOwner()).isNull();
        assertThat(after.getLeaseExpiresAt()).isNull();
    }

    @Test
    @DisplayName("改代后人工批准仍匹配同一 node/attempt/rework，节点采纳当前 run epoch")
    void approvalAfterEpochAdvanceAdoptsCurrentRunEpoch() {
        Waiting waiting = waitingRun();
        jdbc.update("UPDATE ai_run SET epoch=2 WHERE id=?", waiting.run().getId());
        AiArtifact artifact = new AiArtifact();
        artifact.setId(66L);
        when(artifactService.create(anyLong(), anyLong(), any())).thenReturn(artifact);

        gateService.approve(waiting.gate().getId(), ASSIGNEE, "改代后仍批", 1, 0);

        assertThat(nodeStatus(waiting.node().getId())).isEqualTo("SUCCEEDED");
        assertThat(jdbc.queryForObject("SELECT epoch FROM ai_run_node WHERE id=?",
                Integer.class, waiting.node().getId())).isEqualTo(2);
        assertThat(runService.require(waiting.run().getId()).getStatus()).isEqualTo("RUNNING");
    }

    @Test
    @DisplayName("审批制品失败：gate/node/run 全部回滚，不留已批准半行")
    void approveArtifactFailureRollsBackApproval() {
        Waiting waiting = waitingRun();
        when(artifactService.create(anyLong(), anyLong(), any()))
                .thenThrow(new IllegalStateException("synthetic artifact down"));

        assertThatThrownBy(() -> gateService.approve(waiting.gate().getId(), ASSIGNEE, "可以", 1, 0))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("synthetic artifact down");

        AiGate gate = gateMapper.selectById(waiting.gate().getId());
        assertThat(gate.getStatus()).isEqualTo(AiGateService.STATUS_PENDING);
        assertThat(gate.getDecidedAt()).isNull();
        assertThat(nodeStatus(waiting.node().getId())).isEqualTo("WAITING_GATE");
        assertThat(runService.require(waiting.run().getId()).getStatus()).isEqualTo("WAITING_HUMAN");
    }

    @Test
    @DisplayName("历史半途：APPROVED gate + WAITING_GATE 节点只补推进一次，不重复决策制品")
    void historicalApprovedHalfIsRecoveredWithoutDuplicateArtifact() {
        Waiting waiting = waitingRun();
        jdbc.update("""
                UPDATE ai_gate SET status='APPROVED', decided_by=?, decided_at=? WHERE id=?
                """, ASSIGNEE, java.sql.Timestamp.valueOf(java.time.LocalDateTime.now()),
                waiting.gate().getId());

        assertThat(gateService.finalizeApprovedNightGate(waiting.run().getId())).isTrue();
        assertThat(gateService.finalizeApprovedNightGate(waiting.run().getId())).isFalse();

        assertThat(nodeStatus(waiting.node().getId())).isEqualTo("SUCCEEDED");
        AiRun after = runService.require(waiting.run().getId());
        assertThat(after.getStatus()).isEqualTo("RUNNING");
        assertThat(after.getLeaseOwner()).isNull();
        verify(artifactService, never()).create(anyLong(), anyLong(), any());
    }

    @Test
    @DisplayName("只有 APPROVED_RETRY 授权新版本；普通批准/打回不授权，版本跨 attempt 稳定")
    void onlyApprovedRetryAuthorizesStableVersion() {
        Waiting retried = waitingRun();
        gateService.retry(retried.gate().getId(), ASSIGNEE, 1, 0);

        String first = gateService.approvedRetryVersion(
                retried.run().getId(), retried.node().getId(), 2, 1);
        String laterAttempt = gateService.approvedRetryVersion(
                retried.run().getId(), retried.node().getId(), 3, 1);
        assertThat(first).startsWith("retry:");
        assertThat(laterAttempt).isEqualTo(first);
        assertThat(gateService.approvedRetryVersion(
                retried.run().getId(), retried.node().getId(), 2, 2)).isEqualTo("none");

        jdbc.update("UPDATE ai_gate SET status='APPROVED' WHERE id=?",
                retried.gate().getId());
        assertThat(gateService.approvedRetryVersion(
                retried.run().getId(), retried.node().getId(), 2, 1)).isEqualTo("none");
        jdbc.update("UPDATE ai_gate SET status='REJECTED' WHERE id=?",
                retried.gate().getId());
        assertThat(gateService.approvedRetryVersion(
                retried.run().getId(), retried.node().getId(), 2, 1)).isEqualTo("none");
    }

    @Test
    @DisplayName("真实 NightToolGuard：APPROVED_RETRY gate 才给稳定返工版本")
    void guardUsesPersistedApprovedRetryVersion() {
        Waiting retried = waitingRun();
        gateService.retry(retried.gate().getId(), ASSIGNEE, 1, 0);
        jdbc.update("""
                UPDATE ai_run SET status='RUNNING', lease_owner='night-batch',
                    lease_expires_at=? WHERE id=?
                """, java.sql.Timestamp.valueOf(java.time.LocalDateTime.now().plusMinutes(10)),
                retried.run().getId());
        jdbc.update("UPDATE ai_run_node SET status='RUNNING', attempt=2 WHERE id=?",
                retried.node().getId());
        NightRunTargetValidator validator = mock(NightRunTargetValidator.class);
        when(validator.validate(eq(OWNER), eq(PROJECT), any())).thenReturn(
                new NightRunTargetValidator.TargetCheck(true, 200, "success"));
        NightBriefDateStore dateStore = mock(NightBriefDateStore.class);
        when(dateStore.require(retried.run().getId())).thenReturn(LocalDate.of(2026, 12, 5));
        NightToolGuard guard = new NightToolGuard(runMapper, nodeMapper, validator,
                dateStore, gateService);

        NightToolGuard.Decision decision = guard.validate(
                retried.run().getId(), retried.node().getId(), 2, OWNER);

        assertThat(decision.allowed()).isTrue();
        assertThat(decision.approvalVersion()).isEqualTo("retry:" + retried.gate().getId());
    }

    @Test
    @DisplayName("历史批准 + 同节点未决调用：finalize 不补 SUCCEEDED，批准与等待状态保留")
    void historicalApprovedWithUnresolvedDoesNotFinalize() {
        Waiting waiting = waitingRun();
        jdbc.update("""
                UPDATE ai_gate SET status='APPROVED', decided_by=?, decided_at=? WHERE id=?
                """, ASSIGNEE, java.sql.Timestamp.valueOf(java.time.LocalDateTime.now()),
                waiting.gate().getId());
        jdbc.update("""
                INSERT INTO ai_invocation(run_id,node_id,attempt,tool_name,status,created_at)
                VALUES(?,?,?,?,?,?)
                """, waiting.run().getId(), waiting.node().getId(), 1, "save_artifact",
                "UNKNOWN", java.sql.Timestamp.valueOf(java.time.LocalDateTime.now()));

        assertThat(gateService.finalizeApprovedNightGate(waiting.run().getId())).isFalse();
        assertThat(nodeStatus(waiting.node().getId())).isEqualTo("WAITING_GATE");
        assertThat(gateMapper.selectById(waiting.gate().getId()).getStatus())
                .isEqualTo(AiGateService.STATUS_APPROVED);
        assertThat(runService.require(waiting.run().getId()).getStatus())
                .isEqualTo("WAITING_HUMAN");
    }

    @Test
    @DisplayName("仍待审的 gate 不补推进；打回状态也不补推进")
    void pendingOrRejectedGateDoesNotFinalize() {
        Waiting waiting = waitingRun();
        assertThat(gateService.finalizeApprovedNightGate(waiting.run().getId())).isFalse();
        assertThat(nodeStatus(waiting.node().getId())).isEqualTo("WAITING_GATE");

        jdbc.update("UPDATE ai_gate SET status='REJECTED' WHERE id=?", waiting.gate().getId());
        assertThat(gateService.finalizeApprovedNightGate(waiting.run().getId())).isFalse();
        assertThat(runService.require(waiting.run().getId()).getStatus()).isEqualTo("WAITING_HUMAN");
    }

    private AiRun runningRun() {
        return runningRun(LocalDate.of(2026, 12, 4));
    }

    private AiRun runningRun(LocalDate bizDate) {
        AiRun run = runService.createOrGet(new AiRunService.CreateRun(
                "NIGHT_BATCH", NightBatchService.SOP_CODE, NightBatchService.SOP_VERSION,
                PROJECT, OWNER, bizDate, "AUTOLOOP"));
        return runService.claim(run.getId(), "night-batch", java.time.Duration.ofMinutes(30));
    }

    private Waiting waitingRun() {
        AiRun run = runningRun();
        jdbc.update("UPDATE ai_run SET status='WAITING_HUMAN', lease_owner=NULL, lease_expires_at=NULL WHERE id=?",
                run.getId());
        AiRunNode node = insertNode(run.getId(), "draft", 2, "WAITING_GATE", 1, 1);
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

    private AiRunNode insertNode(Long runId, String key, int seq, String status,
                                 int attempt, int epoch) {
        AiRunNode node = new AiRunNode();
        node.setRunId(runId);
        node.setNodeKey(key);
        node.setSeq(seq);
        node.setExecutorKind("sidecar");
        node.setStatus(status);
        node.setAttempt(attempt);
        node.setMaxAttempt(2);
        node.setReworkCount(0);
        node.setEpoch(epoch);
        node.setDeps(seq == 1 ? "[]" : "[\"facts\"]");
        node.setGateRequired(1);
        nodeMapper.insert(node);
        return node;
    }

    private String nodeStatus(Long nodeId) {
        return jdbc.queryForObject("SELECT status FROM ai_run_node WHERE id=?", String.class, nodeId);
    }

    private int countGates(Long runId) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM ai_gate WHERE run_id=?", Integer.class, runId);
    }

    private void dropTables() {
        jdbc.execute("DROP TABLE IF EXISTS ai_gate");
        jdbc.execute("DROP TABLE IF EXISTS ai_invocation");
        jdbc.execute("DROP TABLE IF EXISTS ai_run_node");
        jdbc.execute("DROP TABLE IF EXISTS ai_run");
    }

    private record Waiting(AiRun run, AiRunNode node, AiGate gate) {
    }
}

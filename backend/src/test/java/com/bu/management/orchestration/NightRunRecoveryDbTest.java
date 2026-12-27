package com.bu.management.orchestration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.bu.management.config.ProjectContextProperties;
import com.bu.management.entity.AiRun;
import com.bu.management.entity.AiRunNode;
import com.bu.management.mapper.AiArtifactMapper;
import com.bu.management.mapper.AiBriefMapper;
import com.bu.management.mapper.AiInvocationMapper;
import com.bu.management.mapper.AiRunMapper;
import com.bu.management.mapper.AiRunNodeMapper;
import com.bu.management.mapper.ProjectMapper;
import com.bu.management.service.AutomationRunService;
import com.bu.management.service.ProjectFactService;
import com.bu.management.service.WorklogComplianceService;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

/** 真实 H2：过期 RUNNING 恢复、节点依赖与旧执行器写入隔离。 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:night_run_recovery;MODE=MySQL;DB_CLOSE_DELAY=-1;"
                + "DATABASE_TO_LOWER=TRUE;LOCK_TIMEOUT=30000;NON_KEYWORDS=USER"
})
@ActiveProfiles("test")
class NightRunRecoveryDbTest {

    private static final Long OWNER = 7L;
    private static final Long PROJECT = 11L;
    private static final LocalDate BIZ_DATE = LocalDate.of(2026, 12, 4);

    @Autowired private AiRunService runService;
    @Autowired private AiRunMapper runMapper;
    @Autowired private AiRunNodeMapper nodeMapper;
    @Autowired private JdbcTemplate jdbc;

    private ProjectFactService factService;
    private AutomationRunService automation;
    private AiInvocationMapper invocationMapper;
    private NightBatchService nightBatch;
    private NightRunRecoveryService recovery;
    private NightRunTargetValidator targetValidator;
    private AiGateService gateService;
    private WorklogComplianceService worklog;
    private Clock clock;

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
        factService = mock(ProjectFactService.class);
        automation = mock(AutomationRunService.class);
        invocationMapper = mock(AiInvocationMapper.class);
        when(factService.queryForNightUsable(any(), any(), any(), any(), anyInt()))
                .thenReturn(List.of());
        targetValidator = mock(NightRunTargetValidator.class);
        when(targetValidator.validate(any(), any(), any()))
                .thenReturn(new NightRunTargetValidator.TargetCheck(true, 200, "success"));
        ProjectContextProperties properties = new ProjectContextProperties();
        properties.setToken("synthetic-token");
        properties.setNightRunTargets(PROJECT + ":" + OWNER);
        clock = Clock.fixed(Instant.parse("2026-12-04T14:00:00Z"), ZoneId.of("Asia/Shanghai"));
        worklog = mock(WorklogComplianceService.class);
        when(worklog.isWorkday(any())).thenReturn(true);
        when(worklog.nextWorkday(any())).thenReturn(BIZ_DATE.plusDays(1));
        gateService = mock(AiGateService.class);
        NightBriefDateStore dateStore = new NightBriefDateStore(nodeMapper, worklog, new ObjectMapper());
        nightBatch = new NightBatchService(runService, nodeMapper, factService, automation,
                mock(AiArtifactMapper.class), mock(AiBriefMapper.class),
                invocationMapper, mock(ProjectMapper.class),
                gateService, clock, worklog, dateStore, new ObjectMapper(),
                mock(NightRunAuthorizationService.class), mock(AiInvocationService.class));
        recovery = new NightRunRecoveryService(runMapper, runService, nightBatch,
                new NightRunAuthorizationService(targetValidator,
                        new NightRunTargetPolicy(properties)), clock);
    }

    @AfterEach
    void tearDown() {
        dropTables();
    }

    @Test
    @DisplayName("过期 RUNNING：同一库新实例恢复，保留成功节点并接续安全查询；旧代写入零")
    void expiredRunRecoversWithoutReplayingOldEpoch() {
        AiRun run = createRunning("AUTOLOOP", 1);
        insertNode(run.getId(), "facts", 1, "none", "PENDING", 1);
        insertNode(run.getId(), "draft", 2, "sidecar", "PENDING", 1);
        insertNode(run.getId(), "brief", 3, "sidecar", "PENDING", 1);
        expireLease(run.getId());

        NightRunRecoveryService restarted = new NightRunRecoveryService(runMapper, runService,
                nightBatch, new NightRunAuthorizationService(targetValidator,
                        new NightRunTargetPolicy(targetProperties())), clock);
        restarted.recoverExpired();

        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ai_run", Long.class)).isEqualTo(1);
        assertThat(runService.require(run.getId()).getStatus()).isEqualTo(RunStatus.PARTIAL.name());
        assertThat(nodeStatus(run.getId(), "facts")).isEqualTo("SUCCEEDED");
        assertThat(nodeStatus(run.getId(), "draft")).isEqualTo("FAILED");
        assertThat(nodeStatus(run.getId(), "brief")).isEqualTo("PENDING");
        verify(automation, never()).run(anyLong(), anyLong(), anyString(), anyString(),
                any(), any(), anyLong(), anyLong(), anyInt(), any(), any());
        assertThatThrownBy(() -> runService.finishNode(1L, 1, NodeStatus.SUCCEEDED,
                "{\"summary\":\"old\"}", null, null))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    @DisplayName("过期 RUNNING 的中断模型节点：标 UNKNOWN，后续 PENDING 不自动派发")
    void interruptedModelNodeStopsDownstream() {
        AiRun run = createRunning("AUTOLOOP", 1);
        insertNode(run.getId(), "facts", 1, "none", "SUCCEEDED", 1);
        insertNode(run.getId(), "draft", 2, "sidecar", "RUNNING", 1);
        insertNode(run.getId(), "brief", 3, "sidecar", "PENDING", 1);
        expireLease(run.getId());

        recovery.recoverExpired();

        assertThat(runService.require(run.getId()).getStatus()).isEqualTo(RunStatus.PARTIAL.name());
        assertThat(nodeStatus(run.getId(), "draft")).isEqualTo("UNKNOWN");
        assertThat(nodeStatus(run.getId(), "brief")).isEqualTo("PENDING");
        verify(automation, never()).run(anyLong(), anyLong(), anyString(), anyString(),
                any(), any(), anyLong(), anyLong(), anyInt(), any(), any());
    }

    @Test
    @DisplayName("成功节点之后仍有未厘清调用：恢复阻断后续，不用后续模型替代核对")
    void unresolvedInvocationAfterSucceededBlocksRecovery() {
        AiRun run = createRunning("AUTOLOOP", 1);
        insertNode(run.getId(), "facts", 1, "none", "SUCCEEDED", 1);
        insertNode(run.getId(), "draft", 2, "sidecar", "SUCCEEDED", 1);
        insertNode(run.getId(), "brief", 3, "sidecar", "PENDING", 1);
        when(invocationMapper.selectCount(any())).thenReturn(1L);
        Long draftId = jdbc.queryForObject(
                "SELECT id FROM ai_run_node WHERE run_id=? AND node_key='draft'",
                Long.class, run.getId());
        expireLease(run.getId());

        recovery.recoverExpired();

        assertThat(runService.require(run.getId()).getStatus()).isEqualTo(RunStatus.PARTIAL.name());
        assertThat(nodeStatus(run.getId(), "brief")).isEqualTo("PENDING");
        assertThat(jdbc.queryForObject(
                "SELECT status FROM ai_run_node WHERE id=?", String.class, draftId))
                .isEqualTo("SUCCEEDED");
        verify(automation, never()).run(anyLong(), anyLong(), anyString(), anyString(),
                any(), any(), anyLong(), anyLong(), anyInt(), any(), any());
    }

    @Test
    @DisplayName("真实 DAO 前缀校验：PENDING/FAILED/UNKNOWN 前置都不会越过已成功 draft 派晨报")
    void realDaoPrefixRejectsGapsAndDoesNotClaimOrCallModel() {
        AiRun run = createRunning("API", 1);
        jdbc.update("UPDATE ai_run SET status='WAITING_HUMAN', lease_owner=NULL, lease_expires_at=NULL WHERE id=?",
                run.getId());
        insertNode(run.getId(), "facts", 1, "none", "PENDING", 1);
        insertNode(run.getId(), "draft", 2, "sidecar", "SUCCEEDED", 1);
        insertNode(run.getId(), "brief", 3, "sidecar", "PENDING", 1);

        for (String status : List.of("PENDING", "FAILED", "UNKNOWN")) {
            jdbc.update("UPDATE ai_run_node SET status=? WHERE run_id=? AND node_key='facts'",
                    status, run.getId());
            assertThatThrownBy(() -> nightBatch.resumeAfterGate(run.getId()))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("前序节点未完成");
            assertThat(runService.require(run.getId()).getStatus())
                    .isEqualTo(RunStatus.WAITING_HUMAN.name());
            assertThat(runService.require(run.getId()).getEpoch()).isEqualTo(1);
        }
        verify(automation, never()).run(anyLong(), anyLong(), anyString(), anyString(),
                any(), any(), anyLong(), anyLong(), anyInt(), any(), any());
    }

    @Test
    @DisplayName("历史批准 + 同节点未决调用：保留批准/等待节点，晨报零派发")
    void historicalApprovedGateWithUnresolvedInvocationBlocksBrief() {
        AiRun run = createRunning("AUTOLOOP", 1);
        insertNode(run.getId(), "facts", 1, "none", "SUCCEEDED", 1);
        insertNode(run.getId(), "draft", 2, "sidecar", "WAITING_GATE", 1);
        insertNode(run.getId(), "brief", 3, "sidecar", "PENDING", 1);
        Long draftId = jdbc.queryForObject(
                "SELECT id FROM ai_run_node WHERE run_id=? AND node_key='draft'",
                Long.class, run.getId());
        when(gateService.hasPendingGate(run.getId(), draftId)).thenReturn(false);
        when(gateService.hasApprovedGateForNode(run.getId(), draftId, 0, 0)).thenReturn(true);
        // facts 已核对；draft 仍有一次 STARTED/UNKNOWN。
        when(invocationMapper.selectCount(any())).thenReturn(0L, 1L);
        expireLease(run.getId());

        recovery.recoverExpired();

        assertThat(runService.require(run.getId()).getStatus()).isEqualTo(RunStatus.PARTIAL.name());
        assertThat(nodeStatus(run.getId(), "draft")).isEqualTo("WAITING_GATE");
        assertThat(nodeStatus(run.getId(), "brief")).isEqualTo("PENDING");
        verify(gateService, never()).hasApprovedGateForNode(run.getId(), draftId, 0, 0);
        verify(automation, never()).run(anyLong(), anyLong(), anyString(), anyString(),
                any(), any(), anyLong(), anyLong(), anyInt(), any(), any());
    }

    @Test
    @DisplayName("仍在待人的 gate 即使有未决调用也不改写成失败，晨报零派发")
    void pendingGateWithUnresolvedInvocationStaysWaiting() {
        AiRun run = createRunning("AUTOLOOP", 1);
        insertNode(run.getId(), "facts", 1, "none", "SUCCEEDED", 1);
        insertNode(run.getId(), "draft", 2, "sidecar", "WAITING_GATE", 1);
        insertNode(run.getId(), "brief", 3, "sidecar", "PENDING", 1);
        Long draftId = jdbc.queryForObject(
                "SELECT id FROM ai_run_node WHERE run_id=? AND node_key='draft'",
                Long.class, run.getId());
        when(gateService.hasPendingGate(run.getId(), draftId)).thenReturn(true);
        expireLease(run.getId());

        recovery.recoverExpired();

        assertThat(runService.require(run.getId()).getStatus())
                .isEqualTo(RunStatus.WAITING_HUMAN.name());
        assertThat(nodeStatus(run.getId(), "draft")).isEqualTo("WAITING_GATE");
        assertThat(nodeStatus(run.getId(), "brief")).isEqualTo("PENDING");
        verify(automation, never()).run(anyLong(), anyLong(), anyString(), anyString(),
                any(), any(), anyLong(), anyLong(), anyInt(), any(), any());
    }

    @Test
    @DisplayName("历史中断的 APPROVED gate + WAITING_GATE：只补节点状态并继续，不重复决策")
    void historicalApprovedGateNodeContinues() {
        AiRun run = createRunning("AUTOLOOP", 1);
        insertNode(run.getId(), "facts", 1, "none", "SUCCEEDED", 1);
        insertNode(run.getId(), "draft", 2, "sidecar", "WAITING_GATE", 1);
        insertNode(run.getId(), "brief", 3, "sidecar", "PENDING", 1);
        Long draftId = jdbc.queryForObject(
                "SELECT id FROM ai_run_node WHERE run_id=? AND node_key='draft'",
                Long.class, run.getId());
        when(gateService.hasPendingGate(run.getId(), draftId)).thenReturn(false);
        when(gateService.hasApprovedGateForNode(run.getId(), draftId, 0, 0)).thenReturn(true);
        expireLease(run.getId());

        recovery.recoverExpired();

        assertThat(nodeStatus(run.getId(), "draft")).isEqualTo("SUCCEEDED");
        assertThat(jdbc.queryForObject(
                "SELECT epoch FROM ai_run_node WHERE id=?", Integer.class, draftId)).isEqualTo(2);
        verify(gateService).hasApprovedGateForNode(run.getId(), draftId, 0, 0);
        verify(automation, never()).run(anyLong(), anyLong(), anyString(), anyString(),
                any(), any(), anyLong(), anyLong(), anyInt(), any(), any());
    }

    @Test
    @DisplayName("恢复遇到未批准闸门：保持 WAITING_HUMAN，不派模型也不重复建闸")
    void pendingGateWaitsForHuman() {
        AiRun run = createRunning("AUTOLOOP", 1);
        insertNode(run.getId(), "facts", 1, "none", "SUCCEEDED", 1);
        insertNode(run.getId(), "draft", 2, "sidecar", "WAITING_GATE", 1);
        insertNode(run.getId(), "brief", 3, "sidecar", "PENDING", 1);
        Long draftId = jdbc.queryForObject(
                "SELECT id FROM ai_run_node WHERE run_id=? AND node_key='draft'",
                Long.class, run.getId());
        when(gateService.hasPendingGate(run.getId(), draftId)).thenReturn(true);
        expireLease(run.getId());

        recovery.recoverExpired();

        assertThat(runService.require(run.getId()).getStatus())
                .isEqualTo(RunStatus.WAITING_HUMAN.name());
        assertThat(nodeStatus(run.getId(), "draft")).isEqualTo("WAITING_GATE");
        assertThat(nodeStatus(run.getId(), "brief")).isEqualTo("PENDING");
        assertThat(jdbc.queryForObject(
                "SELECT epoch FROM ai_run_node WHERE id=?", Integer.class, draftId)).isEqualTo(2);
        verify(gateService).hasPendingGate(run.getId(), draftId);
        verify(automation, never()).run(anyLong(), anyLong(), anyString(), anyString(),
                any(), any(), anyLong(), anyLong(), anyInt(), any(), any());
    }

    @Test
    @DisplayName("恢复初始化失败：本代清租约后下一轮还能恢复同一 run")
    void initializationFailureCanBeRecoveredAgain() {
        AiRun run = createRunning("AUTOLOOP", 1);
        insertNode(run.getId(), "facts", 1, "none", "PENDING", 1);
        insertNode(run.getId(), "draft", 2, "sidecar", "PENDING", 1);
        insertNode(run.getId(), "brief", 3, "sidecar", "PENDING", 1);
        expireLease(run.getId());
        when(worklog.nextWorkday(any()))
                .thenThrow(new IllegalStateException("synthetic date store down"))
                .thenReturn(BIZ_DATE.plusDays(1));

        recovery.recoverExpired();

        AiRun failedOnce = runService.require(run.getId());
        assertThat(failedOnce.getStatus()).isEqualTo(RunStatus.RUNNING.name());
        assertThat(failedOnce.getLeaseOwner()).isNull();
        assertThat(failedOnce.getLeaseExpiresAt()).isNull();

        recovery.recoverExpired();

        assertThat(runService.require(run.getId()).getStatus()).isEqualTo(RunStatus.PARTIAL.name());
        assertThat(nodeStatus(run.getId(), "facts")).isEqualTo("SUCCEEDED");
    }

    @Test
    @DisplayName("恢复授权拒绝：过期 run 标记可读 FAILED，不读事实/不派模型")
    void revokedTargetMarksReadableFailure() {
        AiRun run = createRunning("AUTOLOOP", 1);
        expireLease(run.getId());
        when(targetValidator.validate(any(), any(), any()))
                .thenReturn(new NightRunTargetValidator.TargetCheck(false, 400, "执行成员已撤权"));

        recovery.recoverExpired();

        AiRun after = runService.require(run.getId());
        assertThat(after.getStatus()).isEqualTo(RunStatus.FAILED.name());
        assertThat(after.getSummary()).contains("恢复拒绝");
        verify(automation, never()).run(anyLong(), anyLong(), anyString(), anyString(),
                any(), any(), anyLong(), anyLong(), anyInt(), any(), any());
    }

    private AiRun createRunning(String source, int epoch) {
        AiRun run = runService.createOrGet(new AiRunService.CreateRun(
                "NIGHT_BATCH", NightBatchService.SOP_CODE, NightBatchService.SOP_VERSION,
                PROJECT, OWNER, BIZ_DATE, source));
        return runService.claim(run.getId(), "night-batch", Duration.ofMinutes(30));
    }

    private void expireLease(Long runId) {
        jdbc.update("UPDATE ai_run SET lease_expires_at=? WHERE id=?",
                java.sql.Timestamp.valueOf(LocalDateTime.now(clock).minusMinutes(5)), runId);
    }

    private void insertNode(Long runId, String key, int seq, String executorKind,
                            String status, int epoch) {
        AiRunNode node = new AiRunNode();
        node.setRunId(runId);
        node.setNodeKey(key);
        node.setSeq(seq);
        node.setExecutorKind(executorKind);
        node.setStatus(status);
        node.setAttempt(0);
        node.setMaxAttempt(2);
        node.setReworkCount(0);
        node.setEpoch(epoch);
        node.setDeps(seq == 1 ? "[]" : "[\"" + (seq == 2 ? "facts" : "draft") + "\"]");
        node.setGateRequired(0);
        nodeMapper.insert(node);
    }

    private String nodeStatus(Long runId, String key) {
        return jdbc.queryForObject(
                "SELECT status FROM ai_run_node WHERE run_id=? AND node_key=?",
                String.class, runId, key);
    }

    private ProjectContextProperties targetProperties() {
        ProjectContextProperties properties = new ProjectContextProperties();
        properties.setToken("synthetic-token");
        properties.setNightRunTargets(PROJECT + ":" + OWNER);
        return properties;
    }

    private void dropTables() {
        jdbc.execute("DROP TABLE IF EXISTS ai_gate");
        jdbc.execute("DROP TABLE IF EXISTS ai_run_node");
        jdbc.execute("DROP TABLE IF EXISTS ai_run");
    }
}

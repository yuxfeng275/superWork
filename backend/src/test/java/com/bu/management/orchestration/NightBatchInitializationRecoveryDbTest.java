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
import java.time.LocalDate;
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

/**
 * 真实 AiRunService 状态机 + H2 行状态：初始化失败只释放本代租约，同键可以再次真实 claim；
 * 旧 epoch 不能释放现任租约；审批续跑失败不会重放已完成节点。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:night_init_recovery;MODE=MySQL;DB_CLOSE_DELAY=-1;"
                + "DATABASE_TO_LOWER=TRUE;LOCK_TIMEOUT=30000;NON_KEYWORDS=USER"
})
@ActiveProfiles("test")
class NightBatchInitializationRecoveryDbTest {

    private static final Long OWNER = 7L;
    private static final Long PROJECT = 11L;
    private static final LocalDate BIZ_DATE = LocalDate.of(2026, 12, 4);

    @Autowired private AiRunService runService;
    @Autowired private AiRunMapper runMapper;
    @Autowired private AiRunNodeMapper nodeMapper;
    @Autowired private JdbcTemplate jdbcTemplate;

    private ProjectFactService factService;
    private AutomationRunService automationRunService;
    private AiArtifactMapper artifactMapper;
    private AiBriefMapper briefMapper;
    private AiInvocationMapper invocationMapper;
    private ProjectMapper projectMapper;
    private AiGateService gateService;
    private WorklogComplianceService worklogComplianceService;
    private NightBatchService service;

    @BeforeEach
    void setUp() {
        jdbcTemplate.execute("DROP TABLE IF EXISTS ai_run_node");
        jdbcTemplate.execute("DROP TABLE IF EXISTS ai_run");
        jdbcTemplate.execute("""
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
        jdbcTemplate.execute("""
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

        factService = mock(ProjectFactService.class);
        automationRunService = mock(AutomationRunService.class);
        artifactMapper = mock(AiArtifactMapper.class);
        briefMapper = mock(AiBriefMapper.class);
        invocationMapper = mock(AiInvocationMapper.class);
        projectMapper = mock(ProjectMapper.class);
        gateService = mock(AiGateService.class);
        worklogComplianceService = mock(WorklogComplianceService.class);
        when(factService.queryForNightUsable(anyLong(), anyLong(), any(), any(), anyInt()))
                .thenReturn(List.of());

        Clock clock = Clock.fixed(java.time.Instant.parse("2026-12-04T14:00:00Z"),
                ZoneId.of("Asia/Shanghai"));
        NightBriefDateStore store = new NightBriefDateStore(nodeMapper, worklogComplianceService,
                new ObjectMapper());
        service = new NightBatchService(runService, nodeMapper, factService, automationRunService,
                artifactMapper, briefMapper, invocationMapper, projectMapper, gateService,
                clock, worklogComplianceService, store, new ObjectMapper(),
                mock(NightRunAuthorizationService.class), mock(AiInvocationService.class));
    }

    @AfterEach
    void tearDown() {
        jdbcTemplate.execute("DROP TABLE IF EXISTS ai_run_node");
        jdbcTemplate.execute("DROP TABLE IF EXISTS ai_run");
    }

    @Test
    @DisplayName("真实状态机：初始化失败释放 PENDING，同键再次 claim 同一 run 并执行一次")
    void initializationFailureReleasesPendingAndSameRunCanBeClaimedAgain() {
        when(worklogComplianceService.nextWorkday(BIZ_DATE))
                .thenThrow(new IllegalStateException("synthetic calendar down"))
                .thenReturn(LocalDate.of(2026, 12, 7));

        assertThatThrownBy(() -> service.run(OWNER, PROJECT, BIZ_DATE, "API"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("初始化失败")
                .hasMessageContaining("可稍后重试");

        Long runId = jdbcTemplate.queryForObject("SELECT id FROM ai_run", Long.class);
        assertThat(jdbcTemplate.queryForObject("SELECT status FROM ai_run WHERE id=?",
                String.class, runId)).isEqualTo("PENDING");
        assertThat(jdbcTemplate.queryForObject("SELECT epoch FROM ai_run WHERE id=?",
                Integer.class, runId)).isEqualTo(1);
        assertThat(jdbcTemplate.queryForObject("SELECT lease_owner FROM ai_run WHERE id=?",
                String.class, runId)).isNull();
        assertThat(jdbcTemplate.queryForObject("SELECT lease_expires_at FROM ai_run WHERE id=?",
                Object.class, runId)).isNull();
        verify(automationRunService, never()).run(anyLong(), anyLong(), anyString(), anyString(),
                any(), any(), anyLong(), anyLong(), anyInt(), any(), any());

        AiRun retried = service.run(OWNER, PROJECT, BIZ_DATE, "API");

        assertThat(retried.getId()).isEqualTo(runId);
        assertThat(retried.getStatus()).isEqualTo(RunStatus.PARTIAL.name());
        assertThat(jdbcTemplate.queryForObject("SELECT COUNT(*) FROM ai_run", Long.class)).isEqualTo(1);
        assertThat(jdbcTemplate.queryForObject("SELECT epoch FROM ai_run WHERE id=?",
                Integer.class, runId)).isEqualTo(2);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT input_json FROM ai_run_node WHERE run_id=? AND node_key='brief'",
                String.class, runId)).contains("2026-12-07");
        assertThat(jdbcTemplate.queryForObject(
                "SELECT status FROM ai_run_node WHERE run_id=? AND node_key='brief'",
                String.class, runId)).isEqualTo("FAILED");
        verify(automationRunService, never()).run(anyLong(), anyLong(), anyString(), anyString(),
                any(), any(), anyLong(), anyLong(), anyInt(), any(), any());
    }

    @Test
    @DisplayName("旧 epoch/错误 owner 不能释放现任 RUNNING 租约")
    void staleEpochCannotReleaseCurrentLease() {
        AiRun run = runService.createOrGet(new AiRunService.CreateRun(
                "NIGHT_BATCH", NightBatchService.SOP_CODE, NightBatchService.SOP_VERSION,
                PROJECT, OWNER, BIZ_DATE, "API"));
        AiRun claimed = runService.claim(run.getId(), "night-batch", Duration.ofMinutes(30));

        assertThat(runService.releaseInitializationFailure(run.getId(), claimed.getEpoch() - 1,
                "night-batch", RunStatus.PENDING, "stale")).isFalse();
        assertThat(runService.releaseInitializationFailure(run.getId(), claimed.getEpoch(),
                "other-worker", RunStatus.PENDING, "stale")).isFalse();
        assertThat(jdbcTemplate.queryForObject("SELECT status FROM ai_run WHERE id=?",
                String.class, run.getId())).isEqualTo("RUNNING");
        assertThat(jdbcTemplate.queryForObject("SELECT lease_owner FROM ai_run WHERE id=?",
                String.class, run.getId())).isEqualTo("night-batch");

        assertThat(runService.releaseInitializationFailure(run.getId(), claimed.getEpoch(),
                "night-batch", RunStatus.PENDING, "release")).isTrue();
        assertThat(jdbcTemplate.queryForObject("SELECT status FROM ai_run WHERE id=?",
                String.class, run.getId())).isEqualTo("PENDING");
        assertThat(jdbcTemplate.queryForObject("SELECT lease_owner FROM ai_run WHERE id=?",
                String.class, run.getId())).isNull();
    }

    @Test
    @DisplayName("WAITING_HUMAN 续跑初始化失败：恢复等待，已完成节点不重放")
    void waitingHumanFailureKeepsCompletedNodes() {
        AiRun run = runService.createOrGet(new AiRunService.CreateRun(
                "NIGHT_BATCH", NightBatchService.SOP_CODE, NightBatchService.SOP_VERSION,
                PROJECT, OWNER, BIZ_DATE, "API"));
        AiRun claimed = runService.claim(run.getId(), "night-batch", Duration.ofMinutes(30));
        runService.finishRun(run.getId(), claimed.getEpoch(), RunStatus.WAITING_HUMAN, "等待审批");
        insertNode(run.getId(), "facts", 1, "SUCCEEDED", claimed.getEpoch());
        insertNode(run.getId(), "draft", 2, "SUCCEEDED", claimed.getEpoch());
        insertNode(run.getId(), "brief", 3, "PENDING", claimed.getEpoch());
        when(worklogComplianceService.nextWorkday(BIZ_DATE))
                .thenThrow(new IllegalStateException("synthetic calendar down"));

        assertThatThrownBy(() -> service.resumeAfterGate(run.getId()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("初始化失败");

        assertThat(jdbcTemplate.queryForObject("SELECT status FROM ai_run WHERE id=?",
                String.class, run.getId())).isEqualTo("WAITING_HUMAN");
        assertThat(jdbcTemplate.queryForObject("SELECT epoch FROM ai_run WHERE id=?",
                Integer.class, run.getId())).isEqualTo(2);
        assertThat(jdbcTemplate.queryForObject("SELECT lease_owner FROM ai_run WHERE id=?",
                String.class, run.getId())).isNull();
        assertThat(nodeStatus(run.getId(), "facts")).isEqualTo("SUCCEEDED");
        assertThat(nodeStatus(run.getId(), "draft")).isEqualTo("SUCCEEDED");
        assertThat(nodeStatus(run.getId(), "brief")).isEqualTo("PENDING");
        verify(automationRunService, never()).run(anyLong(), anyLong(), anyString(), anyString(),
                any(), any(), anyLong(), anyLong(), anyInt(), any(), any());
    }

    private void insertNode(Long runId, String key, int seq, String status, int epoch) {
        AiRunNode node = new AiRunNode();
        node.setRunId(runId);
        node.setNodeKey(key);
        node.setSeq(seq);
        node.setExecutorKind("none");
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
        return jdbcTemplate.queryForObject(
                "SELECT status FROM ai_run_node WHERE run_id=? AND node_key=?",
                String.class, runId, key);
    }
}

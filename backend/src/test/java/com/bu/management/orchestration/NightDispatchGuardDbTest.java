package com.bu.management.orchestration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.bu.management.entity.AiArtifact;
import com.bu.management.entity.AiGate;
import com.bu.management.entity.AiRun;
import com.bu.management.entity.AiRunNode;
import com.bu.management.entity.Project;
import com.bu.management.entity.ProjectFact;
import com.bu.management.mapper.AiArtifactMapper;
import com.bu.management.mapper.AiBriefMapper;
import com.bu.management.mapper.AiGateMapper;
import com.bu.management.mapper.AiInvocationMapper;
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
import org.springframework.test.util.ReflectionTestUtils;
import org.mockito.ArgumentCaptor;

/** 三入口统一派发门禁：前置失败/当前节点未决都不能启动后继 Sidecar。 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:night_dispatch_guard;MODE=MySQL;DB_CLOSE_DELAY=-1;"
                + "DATABASE_TO_LOWER=TRUE;LOCK_TIMEOUT=30000;NON_KEYWORDS=USER"
})
@ActiveProfiles("test")
class NightDispatchGuardDbTest {

    private static final Long OWNER = 7L;
    private static final Long PROJECT = 11L;
    private static final Long MANAGER = 9L;
    private static final LocalDate BIZ_DATE = LocalDate.of(2026, 12, 4);

    @Autowired private AiRunService runService;
    @Autowired private AiInvocationService invocationService;
    @Autowired private AiRunNodeMapper nodeMapper;
    @Autowired private AiInvocationMapper invocationMapper;
    @Autowired private AiGateMapper gateMapper;
    @Autowired private AiGateService gateService;
    @Autowired private AiBriefMapper briefMapper;
    @Autowired private JdbcTemplate jdbc;

    private ProjectFactService factService;
    private AutomationRunService automation;
    private NightBatchService nightBatch;
    private AiArtifactMapper artifactMapper;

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
                    call_id VARCHAR(64) NULL,
                    logical_action_key VARCHAR(120) NULL,
                    tool_name VARCHAR(100) NULL,
                    args_json CLOB NULL,
                    status VARCHAR(16) NOT NULL,
                    result_json CLOB NULL,
                    error_code VARCHAR(64) NULL,
                    started_at TIMESTAMP NULL,
                    finished_at TIMESTAMP NULL,
                    replayed_from BIGINT NULL,
                    approval_json CLOB NULL,
                    created_at TIMESTAMP NULL
                )
                """);
        jdbc.execute("""
                CREATE TABLE ai_brief (
                    id BIGINT AUTO_INCREMENT PRIMARY KEY,
                    user_id BIGINT NOT NULL,
                    project_id BIGINT NOT NULL DEFAULT 0,
                    brief_date DATE NOT NULL,
                    content CLOB NOT NULL,
                    source_task VARCHAR(64) NULL,
                    delivered_at TIMESTAMP NULL,
                    delivery_channel VARCHAR(20) NULL,
                    created_at TIMESTAMP NOT NULL,
                    updated_at TIMESTAMP NOT NULL,
                    CONSTRAINT uk_brief_user_day UNIQUE (user_id, brief_date, project_id)
                )
                """);
        // 故意做成不完整表：真实 gate insert 会在事务内失败，用于验证无半提交。
        jdbc.execute("CREATE TABLE ai_gate (id BIGINT AUTO_INCREMENT PRIMARY KEY)");

        factService = mock(ProjectFactService.class);
        automation = mock(AutomationRunService.class);
        artifactMapper = mock(AiArtifactMapper.class);
        ProjectFact fact = new ProjectFact();
        fact.setId(5L);
        fact.setProjectId(PROJECT);
        when(factService.queryForNightUsable(eq(OWNER), eq(PROJECT), any(), any(), anyInt()))
                .thenReturn(List.of(fact));
        when(automation.run(anyLong(), anyLong(), anyString(), anyString(), any(), any(),
                anyLong(), anyLong(), anyInt(), any(), any()))
                .thenAnswer(inv -> {
                    int attempt = inv.getArgument(8);
                    String args = "{\"projectId\":" + PROJECT + ",\"kind\":\"PLAN\","
                            + "\"title\":\"方案\",\"content\":\"正文\"}";
                    jdbc.update("""
                            INSERT INTO ai_invocation(run_id,node_id,attempt,call_id,
                                logical_action_key,tool_name,status,args_json,result_json)
                            VALUES(?,?,?,?,?,?,?,?,?)
                            """, inv.getArgument(6), inv.getArgument(7), attempt, "draft-call",
                            invocationService.logicalActionKey("save_artifact", args, attempt),
                            "save_artifact", "SUCCEEDED", args,
                            "{\"content\":\"制品已入评审队列（id=17，kind=PLAN，状态 IN_REVIEW）\","
                                    + "\"isError\":false}");
                    return new AutomationRunService.RunResult("r1", 1L, "p", "m", "方案已出", null, 1);
                });
        AiArtifact artifact = new AiArtifact();
        artifact.setId(17L);
        artifact.setProjectId(PROJECT);
        artifact.setOwnerUserId(OWNER);
        artifact.setKind("PLAN");
        artifact.setTitle("方案");
        artifact.setContent("正文");
        when(artifactMapper.selectById(17L)).thenReturn(artifact);
        Project project = new Project();
        project.setId(PROJECT);
        project.setManagerId(MANAGER);
        ProjectMapper projectMapper = mock(ProjectMapper.class);
        when(projectMapper.selectById(PROJECT)).thenReturn(project);
        WorklogComplianceService worklog = mock(WorklogComplianceService.class);
        NightBriefDateStore dateStore = mock(NightBriefDateStore.class);
        when(dateStore.ensure(anyLong(), any(), anyInt())).thenReturn(BIZ_DATE.plusDays(1));
        nightBatch = new NightBatchService(runService, nodeMapper, factService, automation,
                artifactMapper, briefMapper, invocationMapper, projectMapper,
                gateService, Clock.fixed(Instant.parse("2026-12-04T14:00:00Z"),
                        ZoneId.of("Asia/Shanghai")), worklog, dateStore, new ObjectMapper(),
                mock(NightRunAuthorizationService.class), invocationService);
        ReflectionTestUtils.setField(nightBatch, "gateEnabled", false);
    }

    @AfterEach
    void tearDown() {
        dropTables();
    }

    @Test
    @DisplayName("正常 run()：建闸插入失败后 draft 可读失败，brief 仍 PENDING 且不派晨报")
    void gateInsertFailureBlocksNormalBriefDispatch() {
        ReflectionTestUtils.setField(nightBatch, "gateEnabled", true);
        java.time.LocalDateTime deliveredAt = java.time.LocalDateTime.of(2026, 12, 5, 7, 30);
        insertDeliveredBrief("已送达原文", deliveredAt);

        AiRun run = nightBatch.run(OWNER, PROJECT, BIZ_DATE, "API");

        assertThat(run.getStatus()).isEqualTo(RunStatus.PARTIAL.name());
        assertThat(nodeStatus(run.getId(), "draft")).isEqualTo("FAILED");
        assertThat(nodeError(run.getId(), "draft")).contains("夜间节点暂停失败");
        assertThat(nodeStatus(run.getId(), "brief")).isEqualTo("PENDING");
        assertThat(nodeAttempt(run.getId(), "brief")).isZero();
        assertThat(invocationCount(run.getId(), "brief")).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ai_gate", Integer.class)).isZero();
        assertThat(briefContent()).isEqualTo("已送达原文");
        assertThat(briefDeliveredAt()).isEqualTo(deliveredAt);
        ArgumentCaptor<String> titles = ArgumentCaptor.forClass(String.class);
        verify(automation, times(1)).run(anyLong(), anyLong(), titles.capture(), anyString(),
                any(), any(), anyLong(), anyLong(), anyInt(), any(), any());
        assertThat(titles.getValue()).contains("产出待评审方案");
    }

    @Test
    @DisplayName("正常前驱成功时已送达晨报仍记 BRIEF_LOCKED，不改原文/送达时间")
    void deliveredBriefWithSuccessfulPrefixRemainsLocked() {
        java.time.LocalDateTime deliveredAt = java.time.LocalDateTime.of(2026, 12, 5, 7, 30);
        insertDeliveredBrief("已送达原文", deliveredAt);

        AiRun run = nightBatch.run(OWNER, PROJECT, BIZ_DATE, "API");

        assertThat(run.getStatus()).isEqualTo(RunStatus.PARTIAL.name());
        assertThat(nodeStatus(run.getId(), "draft")).isEqualTo("SUCCEEDED");
        assertThat(nodeStatus(run.getId(), "brief")).isEqualTo("FAILED");
        assertThat(nodeErrorCode(run.getId(), "brief")).isEqualTo("BRIEF_LOCKED");
        assertThat(nodeAttempt(run.getId(), "brief")).isZero();
        assertThat(briefContent()).isEqualTo("已送达原文");
        assertThat(briefDeliveredAt()).isEqualTo(deliveredAt);
        verify(automation, times(1)).run(anyLong(), anyLong(), anyString(), anyString(),
                any(), any(), anyLong(), anyLong(), anyInt(), any(), any());
    }

    @Test
    @DisplayName("直接审批 APPROVED：即将启动的 brief 有旧 STARTED 时保留记录、attempt 不增、不派模型")
    void approvedContinuationDoesNotStartNodeWithOldStartedInvocation() {
        AiRun run = createPrefixedRun("STARTED", true);

        AiRun result = nightBatch.resumeAfterGate(run.getId());

        assertThat(result.getStatus()).isEqualTo(RunStatus.PARTIAL.name());
        assertThat(nodeStatus(run.getId(), "brief")).isEqualTo("UNKNOWN");
        assertThat(nodeAttempt(run.getId(), "brief")).isEqualTo(1);
        assertThat(invocationCount(run.getId(), "brief")).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ai_brief", Integer.class)).isZero();
        verify(automation, never()).run(anyLong(), anyLong(), anyString(), anyString(),
                any(), any(), anyLong(), anyLong(), anyInt(), any(), any());
    }

    @Test
    @DisplayName("恢复 RECOVERY：同一组 brief 旧 UNKNOWN 不启动新 attempt，记录保留")
    void recoveryDoesNotStartNodeWithOldUnknownInvocation() {
        AiRun run = createPrefixedRun("UNKNOWN", false);

        AiRun result = nightBatch.recoverExpired(run.getId());

        assertThat(result.getStatus()).isEqualTo(RunStatus.PARTIAL.name());
        assertThat(nodeStatus(run.getId(), "brief")).isEqualTo("UNKNOWN");
        assertThat(nodeAttempt(run.getId(), "brief")).isEqualTo(1);
        assertThat(invocationCount(run.getId(), "brief")).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ai_brief", Integer.class)).isZero();
        verify(automation, never()).run(anyLong(), anyLong(), anyString(), anyString(),
                any(), any(), anyLong(), anyLong(), anyInt(), any(), any());
    }

    private AiRun createPrefixedRun(String invocationStatus, boolean directApproval) {
        AiRun run = runService.createOrGet(new AiRunService.CreateRun(
                "NIGHT_BATCH", NightBatchService.SOP_CODE, NightBatchService.SOP_VERSION,
                PROJECT, OWNER, BIZ_DATE, "AUTOLOOP"));
        run = runService.claim(run.getId(), "night-batch", Duration.ofMinutes(30));
        if (directApproval) {
            jdbc.update("UPDATE ai_run SET status='WAITING_HUMAN', lease_owner=NULL, lease_expires_at=NULL WHERE id=?",
                    run.getId());
        } else {
            jdbc.update("UPDATE ai_run SET lease_expires_at=? WHERE id=?",
                    java.sql.Timestamp.valueOf(java.time.LocalDateTime.now().minusMinutes(1)),
                    run.getId());
        }
        insertNode(run.getId(), "facts", 1, "none", "SUCCEEDED", 1);
        insertNode(run.getId(), "draft", 2, "sidecar", "SUCCEEDED", 1);
        insertNode(run.getId(), "brief", 3, "sidecar", "READY", 1);
        Long briefId = jdbc.queryForObject(
                "SELECT id FROM ai_run_node WHERE run_id=? AND node_key='brief'",
                Long.class, run.getId());
        jdbc.update("""
                INSERT INTO ai_invocation(run_id,node_id,attempt,tool_name,status,created_at)
                VALUES(?,?,?,?,?,?)
                """, run.getId(), briefId, 1, "save_daily_brief", invocationStatus,
                java.sql.Timestamp.valueOf(java.time.LocalDateTime.now()));
        return runService.require(run.getId());
    }

    private void insertNode(Long runId, String key, int seq, String executorKind,
                            String status, int attempt) {
        AiRunNode node = new AiRunNode();
        node.setRunId(runId);
        node.setNodeKey(key);
        node.setSeq(seq);
        node.setExecutorKind(executorKind);
        node.setStatus(status);
        node.setAttempt(attempt);
        node.setMaxAttempt(2);
        node.setReworkCount(0);
        node.setEpoch(1);
        node.setDeps(seq == 1 ? "[]" : "[\"" + (seq == 2 ? "facts" : "draft") + "\"]");
        node.setGateRequired(0);
        nodeMapper.insert(node);
    }

    private String nodeStatus(Long runId, String key) {
        return jdbc.queryForObject(
                "SELECT status FROM ai_run_node WHERE run_id=? AND node_key=?",
                String.class, runId, key);
    }

    private String nodeError(Long runId, String key) {
        return jdbc.queryForObject(
                "SELECT error_message FROM ai_run_node WHERE run_id=? AND node_key=?",
                String.class, runId, key);
    }

    private int nodeAttempt(Long runId, String key) {
        return jdbc.queryForObject(
                "SELECT attempt FROM ai_run_node WHERE run_id=? AND node_key=?",
                Integer.class, runId, key);
    }

    private int invocationCount(Long runId, String key) {
        return jdbc.queryForObject("""
                SELECT COUNT(*) FROM ai_invocation i
                JOIN ai_run_node n ON n.id=i.node_id
                WHERE i.run_id=? AND n.node_key=?
                """, Integer.class, runId, key);
    }

    private void insertDeliveredBrief(String content, java.time.LocalDateTime deliveredAt) {
        jdbc.update("""
                INSERT INTO ai_brief(user_id, project_id, brief_date, content, delivered_at,
                                     delivery_channel, created_at, updated_at)
                VALUES(?,?,?,?,?,?,?,?)
                """, OWNER, PROJECT, BIZ_DATE.plusDays(1), content,
                java.sql.Timestamp.valueOf(deliveredAt), "IN_APP",
                java.sql.Timestamp.valueOf(deliveredAt.minusMinutes(5)),
                java.sql.Timestamp.valueOf(deliveredAt.minusMinutes(5)));
    }

    private String briefContent() {
        return jdbc.queryForObject("SELECT content FROM ai_brief WHERE user_id=? AND project_id=? AND brief_date=?",
                String.class, OWNER, PROJECT, BIZ_DATE.plusDays(1));
    }

    private java.time.LocalDateTime briefDeliveredAt() {
        return jdbc.queryForObject("SELECT delivered_at FROM ai_brief WHERE user_id=? AND project_id=? AND brief_date=?",
                java.time.LocalDateTime.class, OWNER, PROJECT, BIZ_DATE.plusDays(1));
    }

    private String nodeErrorCode(Long runId, String key) {
        return jdbc.queryForObject(
                "SELECT error_code FROM ai_run_node WHERE run_id=? AND node_key=?",
                String.class, runId, key);
    }

    private void dropTables() {
        jdbc.execute("DROP TABLE IF EXISTS ai_gate");
        jdbc.execute("DROP TABLE IF EXISTS ai_invocation");
        jdbc.execute("DROP TABLE IF EXISTS ai_brief");
        jdbc.execute("DROP TABLE IF EXISTS ai_run_node");
        jdbc.execute("DROP TABLE IF EXISTS ai_run");
    }
}

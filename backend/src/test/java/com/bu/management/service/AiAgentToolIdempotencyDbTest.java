package com.bu.management.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.bu.management.capability.CapabilityContext;
import com.bu.management.capability.CapabilityDescriptor;
import com.bu.management.capability.CapabilityGateway;
import com.bu.management.capability.CapabilityKind;
import com.bu.management.capability.CapabilityRegistry;
import com.bu.management.capability.CapabilityResult;
import com.bu.management.capability.CapabilityRisk;
import com.bu.management.entity.AiInvocation;
import com.bu.management.mapper.IssueMapper;
import com.bu.management.mapper.RequirementMapper;
import com.bu.management.mapper.TaskMapper;
import com.bu.management.mapper.WorkLogMapper;
import com.bu.management.orchestration.AiInvocationService;
import com.bu.management.orchestration.InvocationStore;
import com.bu.management.orchestration.NightToolGuard;
import com.bu.management.orchestration.NightWriteLeaseGuard;
import com.bu.management.plugin.artifact.SaveArtifactCapability;
import com.bu.management.plugin.brief.SaveDailyBriefCapability;
import com.bu.management.vo.AiAgentToolResult;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

/** 真实 save_artifact 能力 + 实际制品/调用 mapper：同意图只有一个真实产物。 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:ai_agent_tool_idem;MODE=MySQL;DB_CLOSE_DELAY=-1;"
                + "DATABASE_TO_LOWER=TRUE;LOCK_TIMEOUT=30000;NON_KEYWORDS=USER"
})
@ActiveProfiles("test")
class AiAgentToolIdempotencyDbTest {

    private static final Long OWNER = 7L;
    private static final Long PROJECT = 9L;
    private static final Long RUN = 5L;
    private static final Long NODE = 11L;
    private static final String RUN_ID = "run-idem";
    private static final LocalDate BIZ_DATE = LocalDate.of(2026, 12, 4);
    private static final LocalDate BRIEF_DATE = LocalDate.of(2026, 12, 5);

    @Autowired private AiInvocationService invocationService;
    @Autowired private AiArtifactService artifactService;
    @Autowired private ProjectBriefService projectBriefService;
    @Autowired private InvocationStore persistedStore;
    @Autowired private JdbcTemplate jdbc;

    private AiAgentToolService service;
    private InvocationStore callbackStore;
    private CapabilityGateway gateway;
    private NightToolGuard guard;
    private AtomicReference<NightToolGuard.Decision> decision;
    private SaveArtifactCapability capability;

    @BeforeEach
    void setUp() {
        dropTables();
        jdbc.execute("""
                CREATE TABLE ai_invocation (
                    id BIGINT AUTO_INCREMENT PRIMARY KEY,
                    run_id BIGINT NOT NULL,
                    node_id BIGINT NOT NULL,
                    attempt INT NOT NULL,
                    call_id VARCHAR_IGNORECASE(64) NOT NULL,
                    logical_action_key VARCHAR(120) NOT NULL,
                    tool_name VARCHAR(64) NOT NULL,
                    args_json CLOB NOT NULL,
                    status VARCHAR(16) NOT NULL,
                    result_json CLOB NULL,
                    error_code VARCHAR(64) NULL,
                    started_at TIMESTAMP NOT NULL,
                    finished_at TIMESTAMP NULL,
                    replayed_from BIGINT NULL,
                    approval_json CLOB NULL,
                    CONSTRAINT uk_inv_call UNIQUE (run_id, node_id, attempt, call_id),
                    CONSTRAINT uk_inv_action UNIQUE (run_id, logical_action_key)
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

        jdbc.execute("""
                CREATE TABLE ai_brief (
                    id BIGINT AUTO_INCREMENT PRIMARY KEY,
                    user_id BIGINT NOT NULL,
                    project_id BIGINT NOT NULL,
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

        ProjectFactAccessGuard accessGuard = mock(ProjectFactAccessGuard.class);
        when(accessGuard.canWrite(anyLong(), anyLong())).thenReturn(true);
        NightWriteLeaseGuard leaseGuard = mock(NightWriteLeaseGuard.class);
        when(leaseGuard.withinActiveRun(any(), any())).thenAnswer(inv ->
                ((Supplier<?>) inv.getArgument(1)).get());
        capability = new SaveArtifactCapability(artifactService, accessGuard, leaseGuard);
        gateway = mock(CapabilityGateway.class);
        when(gateway.invoke(eq("save_artifact"), any(), any(CapabilityContext.class)))
                .thenAnswer(inv -> capability.execute(inv.getArgument(1), inv.getArgument(2)));
        SaveDailyBriefCapability briefCapability =
                new SaveDailyBriefCapability(projectBriefService, accessGuard, leaseGuard);
        when(gateway.invoke(eq("save_daily_brief"), any(), any(CapabilityContext.class)))
                .thenAnswer(inv -> briefCapability.execute(inv.getArgument(1), inv.getArgument(2)));
        CapabilityRegistry registry = mock(CapabilityRegistry.class);
        when(registry.find("save_artifact")).thenReturn(Optional.of(new CapabilityDescriptor(
                "save_artifact", CapabilityKind.TOOL, CapabilityRisk.WRITE,
                "save_artifact", "test", new ObjectMapper().createObjectNode(),
                5000, false, "test")));
        when(registry.find("save_daily_brief")).thenReturn(Optional.of(new CapabilityDescriptor(
                "save_daily_brief", CapabilityKind.TOOL, CapabilityRisk.WRITE,
                "save_daily_brief", "test", new ObjectMapper().createObjectNode(),
                5000, false, "test")));
        callbackStore = spy(persistedStore);
        decision = new AtomicReference<>(new NightToolGuard.Decision(
                true, PROJECT, "draft", BIZ_DATE, BRIEF_DATE, "",
                1, 0, "none"));
        guard = mock(NightToolGuard.class);
        when(guard.validate(anyLong(), anyLong(), any(Integer.class), anyLong()))
                .thenAnswer(inv -> decision.get());
        service = new AiAgentToolService(
                mock(TaskMapper.class), mock(RequirementMapper.class), mock(WorkLogMapper.class),
                mock(IssueMapper.class), new ObjectMapper(), mock(ConnectorToolService.class),
                mock(GenericConnectorToolService.class), mock(EmailActionToolService.class),
                mock(WeComCliToolService.class), mock(WeeklyReportService.class),
                mock(JevDecisionService.class), mock(ProjectFactService.class),
                projectBriefService, artifactService, accessGuard,
                mock(OpportunityFollowUpService.class),
                new AiInvocationService(callbackStore, new ObjectMapper()), gateway, registry,
                guard);
        service.registerRun(RUN_ID, OWNER, null, true, RUN, NODE, 1);
    }

    @AfterEach
    void tearDown() {
        dropTables();
    }

    @Test
    @DisplayName("真实 save_artifact：不同 callId/attempt 同业务意图只落一份制品和一份调用")
    void sameIntentWritesOneArtifactAcrossCallIdsAndAttempts() {
        AiAgentToolResult first = service.execute(RUN_ID, "save_artifact", args(), "Call-A");
        AiAgentToolResult second = service.execute(RUN_ID, "save_artifact", args(), "Call-B");
        AiAgentToolResult sameRetryId = service.execute(
                RUN_ID, "save_artifact", args(), "Call-B");

        assertThat(first.isError()).isFalse();
        assertThat(second.isError()).isFalse();
        assertThat(sameRetryId.isError()).isFalse();
        assertThat(count("ai_artifact")).isEqualTo(1);
        assertThat(count("ai_invocation")).isEqualTo(2);
        assertThat(jdbc.queryForObject(
                "SELECT call_id FROM ai_invocation WHERE status='SUCCEEDED'", String.class))
                .isEqualTo("Call-A");
        assertThat(jdbc.queryForObject(
                "SELECT call_id FROM ai_invocation WHERE status='REPLAYED'", String.class))
                .isEqualTo("Call-B");
        assertThat(jdbc.queryForObject(
                "SELECT replayed_from IS NOT NULL FROM ai_invocation WHERE status='REPLAYED'",
                Boolean.class)).isTrue();
    }

    @Test
    @DisplayName("普通重试只换标题/正文仍复用同一制品；已批准返工才新增一份")
    void titleChangeDoesNotCreateOrdinaryNewArtifact() {
        AiAgentToolResult first = service.execute(RUN_ID, "save_artifact",
                argsWithTitle("原标题", "旧正文"), "Call-A");
        AiAgentToolResult renamed = service.execute(RUN_ID, "save_artifact",
                argsWithTitle("改标题", "新正文"), "Call-B");

        assertThat(first.isError()).isFalse();
        assertThat(renamed.isError()).isFalse();
        assertThat(count("ai_artifact")).isEqualTo(1);
        assertThat(count("ai_invocation")).isEqualTo(2);

        decision.set(new NightToolGuard.Decision(true, PROJECT, "draft", BIZ_DATE, BRIEF_DATE,
                "", 2, 1, "retry:g1"));
        AiAgentToolResult approved = service.execute(RUN_ID, "save_artifact",
                argsWithTitle("批准后的标题", "重做正文"), "Call-C");
        assertThat(approved.isError()).isFalse();
        assertThat(count("ai_artifact")).isEqualTo(2);
        assertThat(count("ai_invocation")).isEqualTo(3);
    }

    @Test
    @DisplayName("真实 save_artifact：不同节点/已批准版本各写一份，跨项目零写")
    void nodeAndApprovalVersionAreDistinctButCrossProjectIsDenied() {
        assertThat(service.execute(RUN_ID, "save_artifact", args(), "Call-A").isError()).isFalse();
        service.registerRun(RUN_ID, OWNER, null, true, RUN, 12L, 1);
        assertThat(service.execute(RUN_ID, "save_artifact", args(), "Call-B").isError()).isFalse();
        assertThat(count("ai_artifact")).isEqualTo(2);

        decision.set(new NightToolGuard.Decision(true, PROJECT, "draft", BIZ_DATE, BRIEF_DATE,
                "", 1, 0, "approved:gate-1"));
        service.registerRun(RUN_ID, OWNER, null, true, RUN, NODE, 1);
        assertThat(service.execute(RUN_ID, "save_artifact", args(), "Call-C").isError()).isFalse();
        assertThat(count("ai_artifact")).isEqualTo(3);
        assertThat(count("ai_invocation")).isEqualTo(3);

        int before = count("ai_artifact");
        AiAgentToolResult cross = service.execute(RUN_ID, "save_artifact",
                args(12L), "Call-D");
        assertThat(cross.isError()).isTrue();
        assertThat(count("ai_artifact")).isEqualTo(before);
        assertThat(count("ai_invocation")).isEqualTo(3);
    }

    @Test
    @DisplayName("旧 Sidecar 缺 toolCallId：兼容生成 c-UUID；超长 ID 拒绝且零写")
    void missingCallIdIsCompatibleButOversizeIsRejected() {
        AiAgentToolResult compatible = service.execute(RUN_ID, "save_artifact", args());
        assertThat(compatible.isError()).isFalse();
        assertThat(jdbc.queryForObject("SELECT call_id FROM ai_invocation", String.class))
                .startsWith("c-");
        assertThat(count("ai_artifact")).isEqualTo(1);

        String other = "{\"projectId\":9,\"title\":\"另一个方案\",\"kind\":\"PLAN\","
                + "\"content\":\"正文\",\"evidence\":\"[1]\"}";
        AiAgentToolResult oversize = service.execute(RUN_ID, "save_artifact", other,
                "x".repeat(65));
        assertThat(oversize.isError()).isTrue();
        assertThat(count("ai_artifact")).isEqualTo(1);
        assertThat(count("ai_invocation")).isEqualTo(1);
    }

    @Test
    @DisplayName("显式 ID 原样留存，首尾空白及超长裁剪形式均不可复用物理槽")
    void explicitCallIdIsNeverTrimmedIntoExistingSlot() {
        String id = "Ab".repeat(32);
        assertThat(service.execute(RUN_ID, "save_artifact", args(), id).isError()).isFalse();
        for (String invalid : List.of("", " ", " " + id, id + " ", " " + id.substring(1),
                id.substring(1) + "\u00a0", "\t" + id.substring(1))) {
            assertThat(service.execute(RUN_ID, "save_artifact", args(), invalid).isError()).isTrue();
        }
        assertThat(jdbc.queryForList("SELECT call_id FROM ai_invocation", String.class))
                .containsExactly(id);
        assertThat(count("ai_artifact")).isEqualTo(1);
    }

    @Test
    @DisplayName("真实 save_artifact 同意图并发：只有一个 handler/制品/调用")
    void sameIntentConcurrentWritesOneArtifact() throws Exception {
        CountDownLatch handlerEntered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger handlers = new AtomicInteger();
        when(gateway.invoke(eq("save_artifact"), any(), any(CapabilityContext.class)))
                .thenAnswer(inv -> {
                    handlers.incrementAndGet();
                    handlerEntered.countDown();
                    release.await(5, TimeUnit.SECONDS);
                    return capability.execute(inv.getArgument(1), inv.getArgument(2));
                });
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch start = new CountDownLatch(1);
        try {
            Future<AiAgentToolResult> a = pool.submit(() -> {
                start.await();
                return service.execute(RUN_ID, "save_artifact", args(), "Call-A");
            });
            Future<AiAgentToolResult> b = pool.submit(() -> {
                start.await();
                return service.execute(RUN_ID, "save_artifact", args(), "Call-B");
            });
            start.countDown();
            assertThat(handlerEntered.await(3, TimeUnit.SECONDS)).isTrue();
            release.countDown();
            // 输方可能是 STARTED 拒绝，也可能在赢家完成后回放成功；关键是没有第二次 handler/产物。
            List.of(a.get(5, TimeUnit.SECONDS), b.get(5, TimeUnit.SECONDS));
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
        assertThat(handlers.get()).isEqualTo(1);
        assertThat(count("ai_artifact")).isEqualTo(1);
        // 输方若在赢家完成后才进入，会按真实 Call-B 登记一个 REPLAYED 别名；仍只有一个真实制品。
        assertThat(count("ai_invocation")).isBetween(1, 2);
    }

    @Test
    @DisplayName("旧 V1 SUCCEEDED 同槽不遮蔽真实 APPROVED_RETRY 新版本；后续请求复用新回执")
    void approvedRetryCreatesNewVersionDespiteLegacySuccess() {
        String args = args();
        String oldKey = invocationService.logicalActionKey("save_artifact", args, 1);
        jdbc.update("""
                INSERT INTO ai_invocation(run_id,node_id,attempt,call_id,logical_action_key,
                    tool_name,args_json,status,result_json,started_at)
                VALUES(?,?,?,?,?,?,?,?,?,?)
                """, RUN, NODE, 1, "legacy-success", oldKey, "save_artifact", args,
                "SUCCEEDED", "{\"content\":\"old\",\"isError\":false}",
                java.sql.Timestamp.valueOf(java.time.LocalDateTime.now()));
        decision.set(new NightToolGuard.Decision(true, PROJECT, "draft", BIZ_DATE, BRIEF_DATE,
                "", 2, 1, "retry:g1", 1, 0));

        AiAgentToolResult first = service.execute(RUN_ID, "save_artifact", args, "New-1");
        AiAgentToolResult second = service.execute(RUN_ID, "save_artifact", args, "New-2");

        assertThat(first.isError()).isFalse();
        assertThat(second.isError()).isFalse();
        assertThat(count("ai_artifact")).isEqualTo(1);
        assertThat(count("ai_invocation")).isEqualTo(3);
        assertThat(jdbc.queryForObject(
                "SELECT COUNT(*) FROM ai_invocation WHERE call_id='New-1'",
                Integer.class)).isEqualTo(1);
        assertThat(jdbc.queryForObject(
                "SELECT call_id FROM ai_invocation WHERE call_id='New-2' AND status='REPLAYED'",
                String.class)).isEqualTo("New-2");
    }

    @Test
    @DisplayName("旧实现已执行同一 APPROVED_RETRY：升级后复用旧版，不重复新制品")
    void alreadyExecutedApprovedOldVersionDoesNotDuplicate() {
        jdbc.update("""
                INSERT INTO ai_artifact(project_id,owner_user_id,kind,title,content,evidence,
                    status,created_at,updated_at)
                VALUES(?,?,?,?,?,?,?,?,?)
                """, PROJECT, OWNER, "PLAN", "同一方案", "同一正文", "[1]", "DRAFT",
                java.sql.Timestamp.valueOf(java.time.LocalDateTime.now()),
                java.sql.Timestamp.valueOf(java.time.LocalDateTime.now()));
        String args = args();
        String oldKey = invocationService.logicalActionKey("save_artifact", args, 2);
        jdbc.update("""
                INSERT INTO ai_invocation(run_id,node_id,attempt,call_id,logical_action_key,
                    tool_name,args_json,status,result_json,started_at)
                VALUES(?,?,?,?,?,?,?,?,?,?)
                """, RUN, NODE, 2, "legacy-after-gate", oldKey, "save_artifact", args,
                "SUCCEEDED", "{\"content\":\"制品已入评审队列（id=1，kind=PLAN，状态 DRAFT）\","
                        + "\"isError\":false}",
                java.sql.Timestamp.valueOf(java.time.LocalDateTime.now().minusMinutes(1)));
        decision.set(new NightToolGuard.Decision(true, PROJECT, "draft", BIZ_DATE, BRIEF_DATE,
                "", 3, 1, "retry:g1", 1, 0));

        AiAgentToolResult result = service.execute(RUN_ID, "save_artifact", args, "New-After");

        assertThat(result.isError()).isFalse();
        assertThat(count("ai_artifact")).isEqualTo(1);
        assertThat(count("ai_invocation")).isEqualTo(2);
        assertThat(jdbc.queryForObject(
                "SELECT call_id FROM ai_invocation WHERE call_id='New-After' AND status='REPLAYED'",
                String.class)).isEqualTo("New-After");
        verify(gateway, never()).invoke(eq("save_artifact"), any(), any());
    }

    @Test
    @DisplayName("旧 SUCCEEDED 但真实制品不存在：不伪造成功，handler 零调用")
    void legacySuccessWithoutRealArtifactIsBlocked() {
        String args = args();
        String oldKey = invocationService.logicalActionKey("save_artifact", args, 1);
        jdbc.update("""
                INSERT INTO ai_invocation(run_id,node_id,attempt,call_id,logical_action_key,
                    tool_name,args_json,status,result_json,started_at)
                VALUES(?,?,?,?,?,?,?,?,?,?)
                """, RUN, NODE, 1, "legacy-fake", oldKey, "save_artifact", args, "SUCCEEDED",
                "{\"content\":\"制品已入评审队列（id=999，kind=PLAN，状态 DRAFT）\",\"isError\":false}",
                java.sql.Timestamp.valueOf(java.time.LocalDateTime.now()));

        AiAgentToolResult result = service.execute(RUN_ID, "save_artifact", args, "New-Call");

        assertThat(result.isError()).isTrue();
        assertThat(result.content()).contains("无法与真实制品核对");
        assertThat(count("ai_artifact")).isZero();
        verify(gateway, never()).invoke(eq("save_artifact"), any(), any());
    }

    @Test
    @DisplayName("任意文本里的 id= 指向同项目同成员 PATCH：不能冒充原 PLAN 回执")
    void arbitraryArtifactIdTextIsRejected() {
        insertArtifact(1L, "PATCH", "同一方案");
        String args = args();
        insertLegacyInvocation("legacy-arbitrary", oldKey(args, 1), 1,
                "{\"content\":\"任意文本 id=1\",\"isError\":false}");

        AiAgentToolResult result = service.execute(RUN_ID, "save_artifact", args, "New-Arbitrary");

        assertThat(result.isError()).isTrue();
        assertThat(result.content()).contains("无法与真实制品核对");
        assertThat(count("ai_artifact")).isEqualTo(1);
        assertThat(count("ai_invocation")).isEqualTo(1);
        verify(gateway, never()).invoke(eq("save_artifact"), any(), any());
    }

    @Test
    @DisplayName("原回执形状但真实制品种类不符：不能当作原产物回放")
    void wrongArtifactKindReceiptIsRejected() {
        insertArtifact(1L, "PATCH", "同一方案");
        String args = args();
        insertLegacyInvocation("legacy-wrong-kind", oldKey(args, 1), 1,
                "{\"content\":\"制品已入评审队列（id=1，kind=PATCH，状态 DRAFT）\","
                        + "\"isError\":false}");

        AiAgentToolResult result = service.execute(RUN_ID, "save_artifact", args, "New-WrongKind");

        assertThat(result.isError()).isTrue();
        assertThat(result.content()).contains("无法与真实制品核对");
        assertThat(count("ai_artifact")).isEqualTo(1);
        assertThat(count("ai_invocation")).isEqualTo(1);
        verify(gateway, never()).invoke(eq("save_artifact"), any(), any());
    }

    @Test
    @DisplayName("旧 UNKNOWN 回执不能走真实工具回放成成功")
    void legacyUnknownIsBlockedBeforeHandler() {
        String args = args();
        String oldKey = invocationService.logicalActionKey("save_artifact", args, 1);
        jdbc.update("""
                INSERT INTO ai_invocation(run_id,node_id,attempt,call_id,logical_action_key,
                    tool_name,args_json,status,result_json,started_at)
                VALUES(?,?,?,?,?,?,?,?,?,?)
                """, RUN, NODE, 1, "legacy-call", oldKey, "save_artifact", args, "UNKNOWN",
                null, java.sql.Timestamp.valueOf(java.time.LocalDateTime.now()));

        decision.set(new NightToolGuard.Decision(true, PROJECT, "draft", BIZ_DATE, BRIEF_DATE,
                "", 2, 1, "retry:g1"));
        AiAgentToolResult result = service.execute(RUN_ID, "save_artifact", args, "New-Call");

        assertThat(result.isError()).isTrue();
        assertThat(result.content()).contains("结果未知");
        assertThat(count("ai_artifact")).isZero();
        assertThat(count("ai_invocation")).isEqualTo(1);
        verify(gateway, never()).invoke(eq("save_artifact"), any(), any());
    }

    @Test
    @DisplayName("旧晨报无哈希：按原始入参验证成功，后续同 ID 和旧协议跨 attempt 仍可回放")
    void legacyBriefReplaysOriginalContentAndRecordsAliases() {
        String original = "旧晨报原文";
        Long briefId = insertLegacyBrief(original, briefArgs(original));
        registerBriefAttempt(2);
        String revised = briefArgs("本次换一段正文");

        AiAgentToolResult first = service.execute(RUN_ID, "save_daily_brief", revised, "Brief-A");
        AiAgentToolResult repeated = service.execute(RUN_ID, "save_daily_brief", revised, "Brief-A");
        registerBriefAttempt(3);
        AiAgentToolResult oldProtocol = service.execute(RUN_ID, "save_daily_brief", revised);

        assertThat(first.isError()).isFalse();
        assertThat(repeated).isEqualTo(first);
        assertThat(oldProtocol).isEqualTo(first);
        assertThat(projectBriefService.get(briefId).getContent()).isEqualTo(original);
        assertThat(jdbc.queryForList("""
                SELECT attempt FROM ai_invocation WHERE status='REPLAYED' ORDER BY attempt
                """, Integer.class)).containsExactly(2, 3);
        verify(gateway, never()).invoke(eq("save_daily_brief"), any(), any());
    }

    @Test
    @DisplayName("旧晨报同 ID 被改写时，新请求即使携带现正文也不能回放或重写")
    void modifiedBriefDoesNotReplayOrRewrite() {
        String current = "晨报已被改写";
        Long briefId = insertLegacyBrief(current, briefArgs("旧晨报原文"));
        registerBriefAttempt(2);

        AiAgentToolResult outcome = service.execute(RUN_ID, "save_daily_brief",
                briefArgs(current), "Brief-A");

        assertThat(outcome.isError()).isTrue();
        assertThat(projectBriefService.get(briefId).getContent()).isEqualTo(current);
        assertThat(count("ai_invocation")).isEqualTo(1);
        verify(gateway, never()).invoke(eq("save_daily_brief"), any(), any());
    }

    @Test
    @DisplayName("无哈希的旧晨报缺原始正文时不能靠本次入参伪造核对通过")
    void briefWithMissingOriginalContentDoesNotReplayOrRewrite() {
        String current = "晨报现存正文";
        Long briefId = insertLegacyBrief(current, "{\"projectId\":" + PROJECT + "}");
        registerBriefAttempt(2);

        AiAgentToolResult outcome = service.execute(RUN_ID, "save_daily_brief",
                briefArgs(current), "Brief-A");

        assertThat(outcome.isError()).isTrue();
        assertThat(projectBriefService.get(briefId).getContent()).isEqualTo(current);
        assertThat(count("ai_invocation")).isEqualTo(1);
        verify(gateway, never()).invoke(eq("save_daily_brief"), any(), any());
    }

    @Test
    @DisplayName("真实工具回放登记失败直接报错，成功重试只补别名，制品仍只写一次")
    void aliasPersistenceErrorCannotReportSuccess() {
        AiAgentToolResult source = service.execute(RUN_ID, "save_artifact", args(), "Source");
        assertThat(source.isError()).isFalse();
        doThrow(new DataAccessResourceFailureException("synthetic alias write failure"))
                .doCallRealMethod()
                .when(callbackStore).insert(org.mockito.ArgumentMatchers.argThat(row ->
                        row != null && "Alias".equals(row.getCallId())));

        AiAgentToolResult first = service.execute(RUN_ID, "save_artifact", args(), "Alias");

        assertThat(first.isError()).isTrue();
        assertThat(count("ai_invocation")).isEqualTo(1);
        assertThat(service.execute(RUN_ID, "save_artifact", args(), "Alias")).isEqualTo(source);
        assertThat(count("ai_artifact")).isEqualTo(1);
        assertThat(count("ai_invocation")).isEqualTo(2);
    }

    @ParameterizedTest
    @ValueSource(strings = {"Alias", "alias"})
    @DisplayName("回放插入前同一物理槽被不同来源占去，不能以旧产物冒充完成")
    void aliasRaceRejectsIncompatiblePhysicalSlot(String competingCallId) {
        assertThat(service.execute(RUN_ID, "save_artifact", args(), "Source").isError()).isFalse();
        doAnswer(inv -> {
            AiInvocation alias = inv.getArgument(0);
            jdbc.update("""
                    INSERT INTO ai_invocation(run_id,node_id,attempt,call_id,logical_action_key,
                        tool_name,args_json,status,result_json,started_at,replayed_from)
                    VALUES(?,?,?,?,?,?,?,?,?,CURRENT_TIMESTAMP,?)
                    """, RUN, NODE, alias.getAttempt(), competingCallId, "competing-alias-key",
                    "save_artifact", args(), "REPLAYED", alias.getResultJson(), 999L);
            persistedStore.insert(alias);
            return null;
        }).when(callbackStore).insert(org.mockito.ArgumentMatchers.argThat(row ->
                row != null && "Alias".equals(row.getCallId())));

        AiAgentToolResult outcome = service.execute(RUN_ID, "save_artifact", args(), "Alias");

        assertThat(outcome.isError()).isTrue();
        assertThat(count("ai_artifact")).isEqualTo(1);
        assertThat(count("ai_invocation")).isEqualTo(2);
    }

    @Test
    @DisplayName("相同物理调用同时回放：两请求复用同一条已核对的别名")
    void concurrentAliasUsesSingleVerifiedWinner() throws Exception {
        AiAgentToolResult source = service.execute(RUN_ID, "save_artifact", args(), "Source");
        assertThat(source.isError()).isFalse();
        CountDownLatch bothWriting = new CountDownLatch(2);
        doAnswer(inv -> {
            bothWriting.countDown();
            assertThat(bothWriting.await(5, TimeUnit.SECONDS)).isTrue();
            persistedStore.insert(inv.getArgument(0));
            return null;
        }).when(callbackStore).insert(org.mockito.ArgumentMatchers.argThat(row ->
                row != null && "Alias".equals(row.getCallId())));
        ExecutorService workers = Executors.newFixedThreadPool(2);
        try {
            Future<AiAgentToolResult> first = workers.submit(
                    () -> service.execute(RUN_ID, "save_artifact", args(), "Alias"));
            Future<AiAgentToolResult> second = workers.submit(
                    () -> service.execute(RUN_ID, "save_artifact", args(), "Alias"));
            assertThat(first.get(10, TimeUnit.SECONDS)).isEqualTo(source);
            assertThat(second.get(10, TimeUnit.SECONDS)).isEqualTo(source);
            assertThat(count("ai_artifact")).isEqualTo(1);
            assertThat(count("ai_invocation")).isEqualTo(2);
        } finally {
            workers.shutdownNow();
        }
    }

    private void registerBriefAttempt(int attempt) {
        decision.set(new NightToolGuard.Decision(true, PROJECT, "brief", BIZ_DATE, BRIEF_DATE,
                "", attempt, 0, "none"));
        service.registerRun(RUN_ID, OWNER, null, true, RUN, NODE, attempt);
    }

    private Long insertLegacyBrief(String storedContent, String originalArgs) {
        jdbc.update("""
                INSERT INTO ai_brief(user_id,project_id,brief_date,content,created_at,updated_at)
                VALUES(?,?,?,?,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)
                """, OWNER, PROJECT, BRIEF_DATE, storedContent);
        Long briefId = jdbc.queryForObject("SELECT id FROM ai_brief", Long.class);
        String oldKey = invocationService.logicalActionKey("save_daily_brief", originalArgs, 1);
        String result = new ObjectMapper().createObjectNode()
                .put("content", "晨报已保存（id=" + briefId + "，日期 " + BRIEF_DATE + "）")
                .put("isError", false).toString();
        jdbc.update("""
                INSERT INTO ai_invocation(run_id,node_id,attempt,call_id,logical_action_key,
                    tool_name,args_json,status,result_json,started_at)
                VALUES(?,?,?,?,?,?,?,?,?,CURRENT_TIMESTAMP)
                """, RUN, NODE, 1, "legacy-brief", oldKey, "save_daily_brief",
                originalArgs, "SUCCEEDED", result);
        return briefId;
    }

    private String briefArgs(String content) {
        return new ObjectMapper().createObjectNode().put("projectId", PROJECT)
                .put("content", content).toString();
    }

    private void insertArtifact(Long id, String kind, String title) {
        jdbc.update("""
                INSERT INTO ai_artifact(id,project_id,owner_user_id,kind,title,content,evidence,
                    status,created_at,updated_at)
                VALUES(?,?,?,?,?,?,?,?,?,?)
                """, id, PROJECT, OWNER, kind, title, "旧正文", "[1]", "DRAFT",
                java.sql.Timestamp.valueOf(java.time.LocalDateTime.now()),
                java.sql.Timestamp.valueOf(java.time.LocalDateTime.now()));
    }

    private String oldKey(String args, int attempt) {
        return invocationService.logicalActionKey("save_artifact", args, attempt);
    }

    private void insertLegacyInvocation(String callId, String key, int attempt, String result) {
        jdbc.update("""
                INSERT INTO ai_invocation(run_id,node_id,attempt,call_id,logical_action_key,
                    tool_name,args_json,status,result_json,started_at)
                VALUES(?,?,?,?,?,?,?,?,?,?)
                """, RUN, NODE, attempt, callId, key, "save_artifact", args(), "SUCCEEDED",
                result, java.sql.Timestamp.valueOf(java.time.LocalDateTime.now()));
    }

    private String argsWithTitle(String title, String content) {
        return "{\"projectId\":" + PROJECT + ",\"title\":\"" + title + "\","
                + "\"kind\":\"PLAN\",\"content\":\"" + content + "\","
                + "\"evidence\":\"[1]\"}";
    }

    private String args() {
        return args(PROJECT);
    }

    private String args(Long projectId) {
        return "{\"projectId\":" + projectId + ",\"title\":\"同一方案\","
                + "\"kind\":\"PLAN\",\"content\":\"同一正文\",\"evidence\":\"[1]\"}";
    }

    private int count(String table) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Integer.class);
    }

    private void dropTables() {
        jdbc.execute("DROP TABLE IF EXISTS ai_brief");
        jdbc.execute("DROP TABLE IF EXISTS ai_artifact");
        jdbc.execute("DROP TABLE IF EXISTS ai_invocation");
    }
}

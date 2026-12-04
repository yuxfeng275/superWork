package com.bu.management.orchestration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.bu.management.entity.AiArtifact;
import com.bu.management.entity.AiBrief;
import com.bu.management.entity.AiInvocation;
import com.bu.management.entity.AiRun;
import com.bu.management.entity.AiRunNode;
import com.bu.management.entity.ProjectFact;
import com.bu.management.mapper.AiArtifactMapper;
import com.bu.management.mapper.AiInvocationMapper;
import com.bu.management.mapper.AiBriefMapper;
import com.bu.management.entity.Project;
import com.bu.management.mapper.AiRunNodeMapper;
import com.bu.management.mapper.ProjectMapper;
import com.bu.management.service.AutomationRunService;
import com.bu.management.service.ProjectFactService;
import com.bu.management.service.WorklogComplianceService;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Clock;
import java.time.ZoneId;
import java.time.LocalDate;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

/**
 * 夜间批 SOP 的行为契约：无事实不派活、前驱失败只阻塞真实依赖后继、重复触发不重复执行。
 */
@ExtendWith(MockitoExtension.class)
class NightBatchServiceTest {

    private static final String BRIEF_CONTENT = "{\"items\":[]}";
    private static final String BRIEF_MESSAGE = "晨报已保存（id=21，日期 2026-11-23）";
    private static final String BRIEF_HASH =
            com.bu.management.service.ProjectBriefService.contentSha256(BRIEF_CONTENT);

    @Mock private AiRunService runService;
    @Mock private AiRunNodeMapper nodeMapper;
    @Mock private ProjectFactService factService;
    @Mock private AutomationRunService automationRunService;
    @Mock private AiArtifactMapper artifactMapper;
    @Mock private AiBriefMapper briefMapper;
    @Mock private ProjectMapper projectMapper;
    @Mock private AiInvocationMapper invocationMapper;
    @Mock private AiGateService gateService;
    @Mock private WorklogComplianceService worklogComplianceService;
    @Mock private NightBriefDateStore nightBriefDateStore;
    @Mock private NightRunAuthorizationService authorizationService;

    private static final String DRAFT_ARGS = """
            {"projectId":1,"kind":"PLAN","title":"方案","content":"正文"}
            """;
    private static final String DRAFT_RESULT = """
            {"content":"制品已入评审队列（id=22，kind=PLAN，状态 IN_REVIEW）","isError":false}
            """;
    private static final String BRIEF_ARGS = "{\"projectId\":1}";

    private NightBatchService service;
    private AiInvocationService invocationService;
    private InvocationStore invocationStore;

    @BeforeEach
    void setUp() {
        Clock clock = Clock.fixed(java.time.Instant.parse("2026-11-22T14:00:00Z"),
                ZoneId.of("Asia/Shanghai"));
        invocationStore = mock(InvocationStore.class);
        invocationService = new AiInvocationService(invocationStore, new ObjectMapper());
        service = new NightBatchService(runService, nodeMapper, factService, automationRunService,
                artifactMapper, briefMapper, invocationMapper, projectMapper, gateService,
                clock, worklogComplianceService, nightBriefDateStore, new ObjectMapper(),
                authorizationService, invocationService);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "gateEnabled", false);
        lenient().when(gateService.approvedRetrySnapshot(anyLong(), anyLong(), anyInt(), anyInt()))
                .thenReturn(new AiGateService.RetrySnapshot("none", null, null));
        lenient().when(nightBriefDateStore.ensure(any(), any(), anyInt()))
                .thenReturn(LocalDate.of(2026, 11, 23));
        AiInvocation draftInvocation = draftInvocation();
        AiInvocation briefInvocation = invocation(3L, 1, "save_daily_brief", BRIEF_ARGS,
                compactInvocation(BRIEF_MESSAGE, BRIEF_HASH));
        lenient().when(invocationMapper.selectList(any()))
                .thenReturn(List.of(draftInvocation, briefInvocation));
        lenient().when(artifactMapper.selectById(22L)).thenReturn(artifact());
        lenient().when(briefMapper.selectById(21L)).thenReturn(brief());
    }

    @Test
    @DisplayName("有事实：三个节点依次跑完，run 记 SUCCEEDED")
    void happyPathRunsAllNodes() {
        AiRun run = run(RunStatus.PENDING, 0);
        AiRun claimed = run(RunStatus.RUNNING, 1);
        when(runService.createOrGet(any())).thenReturn(run);
        when(runService.claimForExecution(eq(9L), anyString(), any(), any())).thenReturn(new AiRunService.ClaimResult(claimed, true));
        stubNodeLookups();
        stubNodesLifecycle();
        when(factService.queryForNightUsable(eq(7L), eq(1L), any(), any(), anyInt()))
                .thenReturn(List.of(fact()));
        when(automationRunService.run(anyLong(), anyLong(), anyString(), anyString(), any(), any(),
                anyLong(), anyLong(), anyInt(), any(), any()))
                .thenReturn(new AutomationRunService.RunResult("r1", 1L, "p", "m", "写好了", null, 2));
        when(briefMapper.selectOne(any())).thenReturn(null, brief());
        when(runService.finishRun(anyLong(), anyInt(), any(), anyString()))
                .thenReturn(run(RunStatus.SUCCEEDED, 1));

        service.run(7L, 1L, LocalDate.of(2026, 11, 22), "AUTOLOOP");

        // facts 节点不调模型，另外两个节点各调一次
        verify(automationRunService, times(2)).run(anyLong(), anyLong(), anyString(), anyString(), any(), any(),
                anyLong(), anyLong(), anyInt(), any(), any());
        ArgumentCaptor<RunStatus> status = ArgumentCaptor.forClass(RunStatus.class);
        verify(runService).finishRun(eq(9L), eq(1), status.capture(), anyString());
        assertThat(status.getValue()).isEqualTo(RunStatus.SUCCEEDED);
        verify(nightBriefDateStore).ensure(eq(9L), eq(LocalDate.of(2026, 11, 22)), anyInt());

        // 证据窗口与模型提示都按持久化业务日 11-22，而不是执行时的真实今天。
        ArgumentCaptor<java.time.LocalDateTime> since =
                ArgumentCaptor.forClass(java.time.LocalDateTime.class);
        ArgumentCaptor<java.time.LocalDateTime> until =
                ArgumentCaptor.forClass(java.time.LocalDateTime.class);
        verify(factService).queryForNightUsable(eq(7L), eq(1L), since.capture(),
                until.capture(), eq(50));
        assertThat(since.getValue()).isEqualTo(java.time.LocalDateTime.of(2026, 11, 20, 0, 0));
        assertThat(until.getValue()).isEqualTo(java.time.LocalDateTime.of(2026, 11, 23, 0, 0));

        ArgumentCaptor<LocalDate> passedBizDate = ArgumentCaptor.forClass(LocalDate.class);
        ArgumentCaptor<LocalDate> passedBriefDate = ArgumentCaptor.forClass(LocalDate.class);
        verify(automationRunService, times(2)).run(anyLong(), anyLong(), anyString(), anyString(),
                any(), any(), anyLong(), anyLong(), anyInt(), passedBizDate.capture(),
                passedBriefDate.capture());
        assertThat(passedBizDate.getAllValues()).containsOnly(LocalDate.of(2026, 11, 22));
        assertThat(passedBriefDate.getAllValues()).containsOnly(LocalDate.of(2026, 11, 23));

        ArgumentCaptor<String> outputs = ArgumentCaptor.forClass(String.class);
        verify(runService, org.mockito.Mockito.atLeastOnce()).finishNode(
                anyLong(), anyInt(), eq(NodeStatus.SUCCEEDED), outputs.capture(), isNull(), isNull());
        assertThat(outputs.getAllValues()).anySatisfy(output ->
                assertThat(output).contains("\"summary\"").contains("\"briefId\":21")
                        .contains("\"briefSha256\""));
    }

    @Test
    @DisplayName("开闸门但 draft 零制品：不进人工容器，节点失败/run PARTIAL")
    void missingDeliverableCannotBecomeHumanGateSuccess() {
        org.springframework.test.util.ReflectionTestUtils.setField(service, "gateEnabled", true);
        AiRun run = run(RunStatus.PENDING, 0);
        AiRun claimed = run(RunStatus.RUNNING, 1);
        when(runService.createOrGet(any())).thenReturn(run);
        when(runService.claimForExecution(eq(9L), anyString(), any(), any()))
                .thenReturn(new AiRunService.ClaimResult(claimed, true));
        stubNodeLookups();
        stubNodesLifecycle();
        when(factService.queryForNightUsable(eq(7L), eq(1L), any(), any(), anyInt()))
                .thenReturn(List.of(fact()));
        when(automationRunService.run(anyLong(), anyLong(), anyString(), anyString(), any(), any(),
                anyLong(), anyLong(), anyInt(), any(), any()))
                .thenReturn(new AutomationRunService.RunResult("r1", 1L, "p", "m", "我没产出", null, 1));
        when(invocationMapper.selectList(any())).thenReturn(List.of());
        when(runService.finishRun(anyLong(), anyInt(), any(), anyString()))
                .thenReturn(run(RunStatus.PARTIAL, 1));

        service.run(7L, 1L, LocalDate.of(2026, 11, 22), "API");

        verify(gateService, never()).requestNightGateAndPause(anyLong(), anyLong(), anyInt(),
                anyInt(), anyLong(), anyString(), any(), anyString());
        ArgumentCaptor<RunStatus> status = ArgumentCaptor.forClass(RunStatus.class);
        verify(runService).finishRun(eq(9L), eq(1), status.capture(), anyString());
        assertThat(status.getValue()).isEqualTo(RunStatus.PARTIAL);
    }

    @Test
    @DisplayName("同日已有手写晨报但没有成功 save_daily_brief：节点不算写出，run PARTIAL")
    void existingManualBriefWithoutSuccessfulInvocationIsNotNightOutput() {
        AiRun run = run(RunStatus.PENDING, 0);
        AiRun claimed = run(RunStatus.RUNNING, 1);
        when(runService.createOrGet(any())).thenReturn(run);
        when(runService.claimForExecution(eq(9L), anyString(), any(), any())).thenReturn(new AiRunService.ClaimResult(claimed, true));
        stubNodeLookups();
        stubNodesLifecycle();
        when(factService.queryForNightUsable(eq(7L), eq(1L), any(), any(), anyInt()))
                .thenReturn(List.of(fact()));
        when(automationRunService.run(anyLong(), anyLong(), anyString(), anyString(), any(), any(),
                anyLong(), anyLong(), anyInt(), any(), any()))
                .thenReturn(new AutomationRunService.RunResult("r1", 1L, "p", "m", "我没写", null, 1));
        AiBrief manual = brief();
        manual.setId(77L);
        when(briefMapper.selectOne(any())).thenReturn(manual);
        when(invocationMapper.selectList(any())).thenReturn(List.of(draftInvocation()));
        when(nodeMapper.selectById(anyLong())).thenReturn(node("brief", 3));
        when(runService.finishRun(anyLong(), anyInt(), any(), anyString()))
                .thenReturn(run(RunStatus.PARTIAL, 1));

        service.run(7L, 1L, LocalDate.of(2026, 11, 22), "AUTOLOOP");

        ArgumentCaptor<RunStatus> status = ArgumentCaptor.forClass(RunStatus.class);
        verify(runService).finishRun(eq(9L), eq(1), status.capture(), anyString());
        assertThat(status.getValue()).isEqualTo(RunStatus.PARTIAL);
    }

    @Test
    @DisplayName("MySQL 紧凑回读：按 JSON 字段解析并落成功节点 briefId/briefSha256")
    void compactInvocationJsonProducesBriefMetadata() {
        RunOutcome outcome = runWithInvocationResult(compactInvocation(BRIEF_MESSAGE, BRIEF_HASH));

        assertThat(outcome.status()).isEqualTo(RunStatus.SUCCEEDED);
        assertThat(outcome.briefOutput()).contains("\"briefId\":21")
                .contains("\"briefSha256\":\"" + BRIEF_HASH + "\"");
    }

    @Test
    @DisplayName("MySQL 冒号空格/格式化回读：同值产生同一 briefId/briefSha256")
    void spacedInvocationJsonProducesSameBriefMetadata() {
        String spaced = "{\n"
                + "  \"content\": \"" + BRIEF_MESSAGE + "\",\n"
                + "  \"isError\": false,\n"
                + "  \"contentSha256\": \"" + BRIEF_HASH + "\"\n"
                + "}";
        RunOutcome outcome = runWithInvocationResult(spaced);

        assertThat(outcome.status()).isEqualTo(RunStatus.SUCCEEDED);
        assertThat(outcome.briefOutput()).contains("\"briefId\":21")
                .contains("\"briefSha256\":\"" + BRIEF_HASH + "\"");
    }

    @Test
    @DisplayName("嵌套/无效指纹字段：不当作成功工具结果，节点不落 briefId")
    void nestedOrInvalidHashIsRejected() {
        String nestedOnly = "{\"content\":\"" + BRIEF_MESSAGE + "\",\"isError\":false,"
                + "\"nested\":{\"contentSha256\":\"" + BRIEF_HASH + "\",\"briefId\":99}}";
        RunOutcome outcome = runWithInvocationResult(nestedOnly);

        assertThat(outcome.status()).isEqualTo(RunStatus.PARTIAL);
        assertThat(outcome.briefOutput()).isNull();
    }

    @Test
    @DisplayName("顶层指纹格式非法：不当作成功工具结果")
    void invalidHashFormatIsRejected() {
        String invalid = compactInvocation(BRIEF_MESSAGE, "not-a-valid-sha256");
        RunOutcome outcome = runWithInvocationResult(invalid);

        assertThat(outcome.status()).isEqualTo(RunStatus.PARTIAL);
        assertThat(outcome.briefOutput()).isNull();
    }

    @Test
    @DisplayName("顶层假 id 不参与：briefId 只从受信成功 content 提取")
    void briefIdComesFromTrustedContentNotOuterJson() {
        String withOuterId = "{\"id\":999,\"content\":\"" + BRIEF_MESSAGE + "\","
                + "\"isError\":false,\"contentSha256\":\"" + BRIEF_HASH + "\"}";
        RunOutcome outcome = runWithInvocationResult(withOuterId);

        assertThat(outcome.status()).isEqualTo(RunStatus.SUCCEEDED);
        assertThat(outcome.briefOutput()).contains("\"briefId\":21")
                .doesNotContain("\"briefId\":999");
    }

    @Test
    @DisplayName("本次晨报 REPLAYED 别名：解析同节点成功源，编排读取真实回执")
    void replayAliasIsConsumedAsBriefWrite() {
        AiInvocation source = invocation(3L, 1, "save_daily_brief", legacyBriefArgs(),
                legacyBriefResult());
        RunOutcome outcome = runWithInvocationResult(legacyBriefResult(), source);

        assertThat(outcome.status()).isEqualTo(RunStatus.SUCCEEDED);
        assertThat(outcome.briefOutput()).contains("\"briefId\":21");
    }

    @Test
    @DisplayName("孤立/跨节点 REPLAYED 别名不能被夜间编排当成晨报回执")
    void wrongReplayAliasIsNotABriefWrite() {
        AiInvocation source = invocation(3L, 1, "save_daily_brief", legacyBriefArgs(),
                legacyBriefResult());
        AiInvocation alias = replayAlias(source, 2);
        source.setNodeId(4L);
        RunOutcome outcome = runWithWrites(List.of(draftAtAttempt(2), alias), 2);

        assertThat(outcome.status()).isEqualTo(RunStatus.PARTIAL);
        assertThat(outcome.briefOutput()).isNull();
    }

    @Test
    @DisplayName("旧晨报原始参数和真实正文相符时，编排续跑并冻结该正文指纹")
    void legacyBriefUsesOriginalContent() {
        AiInvocation source = invocation(3L, 1, "save_daily_brief", legacyBriefArgs(),
                legacyBriefResult());

        RunOutcome outcome = runWithWrites(List.of(draftInvocation(), source), 1);

        assertThat(outcome.status()).isEqualTo(RunStatus.SUCCEEDED);
        assertThat(outcome.briefOutput()).contains("\"briefSha256\":\"" + BRIEF_HASH + "\"");
    }

    @Test
    @DisplayName("旧晨报同 ID 已换正文，当前 alias 的输入即使一致也不能代替原始证据")
    void legacyBriefDoesNotUseAliasContentAsEvidence() {
        AiInvocation source = invocation(3L, 1, "save_daily_brief", legacyBriefArgs(),
                legacyBriefResult());
        AiBrief changed = brief();
        changed.setContent("重试改写的正文");
        when(briefMapper.selectById(21L)).thenReturn(changed);

        RunOutcome outcome = runWithInvocationResult(legacyBriefResult(), source);

        assertThat(outcome.status()).isEqualTo(RunStatus.PARTIAL);
        assertThat(outcome.briefOutput()).isNull();
    }

    @Test
    @DisplayName("draft 可使用本次合法 alias 指向的历史产物，保留非 PLAN 业务类型")
    void draftConsumesCurrentAliasForHistoricalArtifact() {
        AiArtifact historical = artifact();
        historical.setKind("CHECKLIST");
        when(artifactMapper.selectById(22L)).thenReturn(historical);
        AiInvocation source = invocation(2L, 1, "save_artifact",
                DRAFT_ARGS.replace("PLAN", "CHECKLIST"), DRAFT_RESULT.replace("PLAN", "CHECKLIST"));
        AiInvocation alias = replayAlias(source, 2);
        AiInvocation brief = invocation(3L, 2, "save_daily_brief", legacyBriefArgs(),
                legacyBriefResult());

        RunOutcome outcome = runWithWrites(List.of(alias, brief), 2);

        assertThat(outcome.status()).isEqualTo(RunStatus.SUCCEEDED);
    }

    @Test
    @DisplayName("同项目其他成员的产物即使恰好命中回执 ID，也不能让 draft 节点成功")
    void draftRejectsArtifactOfAnotherOwner() {
        AiArtifact unrelated = artifact();
        unrelated.setOwnerUserId(8L);
        when(artifactMapper.selectById(22L)).thenReturn(unrelated);

        RunOutcome outcome = runWithWrites(List.of(draftInvocation()), 1);

        assertThat(outcome.status()).isEqualTo(RunStatus.PARTIAL);
        verify(automationRunService, times(1)).run(anyLong(), anyLong(), anyString(), anyString(),
                any(), any(), anyLong(), anyLong(), anyInt(), any(), any());
    }

    @Test
    @DisplayName("同一节点旧 attempt 有真实产物，但本次没有调用关联时不能跳过 draft")
    void draftRequiresCurrentAttemptEvidence() {
        RunOutcome outcome = runWithWrites(List.of(draftInvocation()), 2);

        assertThat(outcome.status()).isEqualTo(RunStatus.PARTIAL);
        verify(artifactMapper, never()).selectById(any());
    }

    @Test
    @DisplayName("同项目同成员制品，原始回执的标题和类别相同但正文不同，不能顶替原产物")
    void draftRejectsUnrelatedContent() {
        AiArtifact unrelated = artifact();
        unrelated.setContent("另一份正文");
        when(artifactMapper.selectById(22L)).thenReturn(unrelated);

        RunOutcome outcome = runWithWrites(List.of(draftInvocation()), 1);

        assertThat(outcome.status()).isEqualTo(RunStatus.PARTIAL);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    @DisplayName("直接回执与合法格式 alias 都不能引用另一批准版本的成功源")
    void draftRejectsReceiptFromDifferentApprovedVersion(boolean throughAlias) {
        int attempt = 3;
        AiInvocation source = draftAtAttempt(throughAlias ? 2 : attempt);
        AiInvocation current = throughAlias ? replayAlias(source, attempt) : source;
        source.setLogicalActionKey(v2Key(source, "retry:99"));
        when(gateService.approvedRetrySnapshot(9L, 2L, attempt, 1))
                .thenReturn(new AiGateService.RetrySnapshot("retry:19", 1, 0));

        RunOutcome outcome = runWithWrites(List.of(current), attempt, 1);

        assertThat(outcome.status()).isEqualTo(RunStatus.PARTIAL);
        verify(artifactMapper, never()).selectById(any());
    }

    @Test
    @DisplayName("本次批准版本的 V2 回执可以完成 draft")
    void draftAcceptsReceiptFromCurrentApprovedVersion() {
        int attempt = 2;
        AiInvocation source = draftAtAttempt(attempt);
        source.setLogicalActionKey(v2Key(source, "retry:19"));
        when(gateService.approvedRetrySnapshot(9L, 2L, attempt, 1))
                .thenReturn(new AiGateService.RetrySnapshot("retry:19", 1, 0));

        RunOutcome outcome = runWithWrites(List.of(source, invocation(3L, attempt,
                "save_daily_brief", legacyBriefArgs(), legacyBriefResult())), attempt, 1);

        assertThat(outcome.status()).isEqualTo(RunStatus.SUCCEEDED);
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 2})
    @DisplayName("批准后只复用在该批准快照之后已成功的历史 V1 原始调用")
    void draftUsesLegacyReceiptOnlyAfterApprovalBoundary(int sourceAttempt) {
        int attempt = 3;
        AiInvocation source = draftAtAttempt(sourceAttempt);
        AiInvocation alias = replayAlias(source, attempt);
        when(gateService.approvedRetrySnapshot(9L, 2L, attempt, 1))
                .thenReturn(new AiGateService.RetrySnapshot("retry:19", 1, 0));

        RunOutcome outcome = runWithWrites(List.of(alias, invocation(3L, attempt,
                "save_daily_brief", legacyBriefArgs(), legacyBriefResult())), attempt, 1);

        assertThat(outcome.status()).isEqualTo(sourceAttempt == 1 ? RunStatus.PARTIAL : RunStatus.SUCCEEDED);
    }

    private String v2Key(AiInvocation source, String version) {
        String intent = invocationService.businessSlot(source.getToolName(), source.getArgsJson(),
                1L, LocalDate.of(2026, 11, 23));
        return invocationService.logicalActionKey(new AiInvocationService.BeginCall(
                9L, source.getNodeId(), source.getAttempt(), source.getCallId(), source.getToolName(),
                source.getArgsJson(), 7L, 1L, intent, version));
    }

    @Test
    @DisplayName("领取后日期初始化失败：按本代 epoch 释放回 PENDING，模型零调用")
    void dateInitializationFailureReleasesClaimedEpoch() {
        AiRun run = run(RunStatus.PENDING, 0);
        AiRun claimed = run(RunStatus.RUNNING, 1);
        when(runService.createOrGet(any())).thenReturn(run);
        when(runService.claimForExecution(eq(9L), anyString(), any(), any())).thenReturn(new AiRunService.ClaimResult(claimed, true));
        when(nightBriefDateStore.ensure(eq(9L), any(), anyInt()))
                .thenThrow(new IllegalStateException("synthetic calendar down"));
        when(runService.releaseInitializationFailure(eq(9L), eq(1), eq("night-batch"),
                eq(RunStatus.PENDING), anyString())).thenReturn(true);

        assertThatThrownBy(() -> service.run(7L, 1L, LocalDate.of(2026, 11, 22), "AUTOLOOP"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("初始化失败")
                .hasMessageContaining("可稍后重试");

        verify(runService).releaseInitializationFailure(eq(9L), eq(1), eq("night-batch"),
                eq(RunStatus.PENDING), anyString());
        verify(runService, never()).finishRun(eq(9L), eq(1), eq(RunStatus.FAILED), anyString());
        verify(automationRunService, never()).run(anyLong(), anyLong(), anyString(), anyString(),
                any(), any(), anyLong(), anyLong(), anyInt(), any(), any());
    }

    @Test
    @DisplayName("读取首批可见事实非空时不因不可见最新一条误判为空")
    void visibleFactsAreReadOnceWithSameBound() {
        AiRun run = run(RunStatus.PENDING, 0);
        AiRun claimed = run(RunStatus.RUNNING, 1);
        when(runService.createOrGet(any())).thenReturn(run);
        when(runService.claimForExecution(eq(9L), anyString(), any(), any())).thenReturn(new AiRunService.ClaimResult(claimed, true));
        stubNodeLookups();
        stubNodesLifecycle();
        // 旧实现先取 limit=1 再做可见性过滤；这里模拟最新原始事实不可见。
        lenient().when(factService.queryForNightUsable(eq(7L), eq(1L), any(), any(), eq(1)))
                .thenReturn(List.of());
        when(factService.queryForNightUsable(eq(7L), eq(1L), any(), any(), eq(50)))
                .thenReturn(List.of(fact()));
        when(automationRunService.run(anyLong(), anyLong(), anyString(), anyString(), any(), any(),
                anyLong(), anyLong(), anyInt(), any(), any()))
                .thenReturn(new AutomationRunService.RunResult("r1", 1L, "p", "m", "写好了", null, 2));
        when(briefMapper.selectOne(any())).thenReturn(null, brief());
        when(runService.finishRun(anyLong(), anyInt(), any(), anyString()))
                .thenReturn(run(RunStatus.SUCCEEDED, 1));

        service.run(7L, 1L, LocalDate.of(2026, 11, 22), "AUTOLOOP");

        verify(factService, times(1))
                .queryForNightUsable(eq(7L), eq(1L), any(), any(), eq(50));
        verify(automationRunService, times(2)).run(anyLong(), anyLong(), anyString(), anyString(),
                any(), any(), anyLong(), anyLong(), anyInt(), any(), any());
    }

    @Test
    @DisplayName("没有事实：制品与晨报节点记 NO_FACTS 失败，run 记 PARTIAL 且不调模型")
    void noFactsSkipsModelWork() {
        AiRun run = run(RunStatus.PENDING, 0);
        AiRun claimed = run(RunStatus.RUNNING, 1);
        when(runService.createOrGet(any())).thenReturn(run);
        when(runService.claimForExecution(eq(9L), anyString(), any(), any())).thenReturn(new AiRunService.ClaimResult(claimed, true));
        stubNodeLookups();
        stubNodesLifecycle();
        when(factService.queryForNightUsable(eq(7L), eq(1L), any(), any(), anyInt())).thenReturn(List.of());
        when(runService.finishRun(anyLong(), anyInt(), any(), anyString()))
                .thenReturn(run(RunStatus.PARTIAL, 1));

        service.run(7L, 1L, LocalDate.of(2026, 11, 22), "CRON");

        verify(automationRunService, never()).run(anyLong(), anyLong(), anyString(), anyString(), any(), any(),
                anyLong(), anyLong(), anyInt(), any(), any());
        ArgumentCaptor<RunStatus> status = ArgumentCaptor.forClass(RunStatus.class);
        verify(runService).finishRun(eq(9L), eq(1), status.capture(), anyString());
        assertThat(status.getValue()).isEqualTo(RunStatus.PARTIAL);
    }

    @Test
    @DisplayName("前驱节点抛错：依赖它的后继不派发，run 记 PARTIAL")
    void nodeFailureDoesNotStopSiblings() {
        AiRun run = run(RunStatus.PENDING, 0);
        AiRun claimed = run(RunStatus.RUNNING, 1);
        when(runService.createOrGet(any())).thenReturn(run);
        when(runService.claimForExecution(eq(9L), anyString(), any(), any())).thenReturn(new AiRunService.ClaimResult(claimed, true));
        stubNodeLookups();
        stubNodesLifecycle();
        when(factService.queryForNightUsable(eq(7L), eq(1L), any(), any(), anyInt())).thenReturn(List.of(fact()));
        when(automationRunService.run(anyLong(), anyLong(), anyString(), anyString(), any(), any(),
                anyLong(), anyLong(), anyInt(), any(), any()))
                .thenThrow(new IllegalStateException("模型超时"));
        when(runService.finishRun(anyLong(), anyInt(), any(), anyString()))
                .thenReturn(run(RunStatus.PARTIAL, 1));
        // 失败落库走 failQuietly：先查节点再直接改状态
        when(nodeMapper.selectById(anyLong())).thenReturn(node("draft", 2));

        service.run(7L, 1L, LocalDate.of(2026, 11, 22), "API");

        // draft 抛错后，依赖它的 brief 不再被派发；失败保持在前驱节点。
        verify(automationRunService, times(1)).run(anyLong(), anyLong(), anyString(), anyString(), any(), any(),
                anyLong(), anyLong(), anyInt(), any(), any());
        ArgumentCaptor<RunStatus> status = ArgumentCaptor.forClass(RunStatus.class);
        verify(runService).finishRun(eq(9L), eq(1), status.capture(), anyString());
        assertThat(status.getValue()).isEqualTo(RunStatus.PARTIAL);
        // 失败节点被显式置 FAILED
        verify(nodeMapper).update(any(AiRunNode.class), any());
    }

    @Test
    @DisplayName("重复触发：已完成的 run 直接返回，不再派活")
    void repeatedTriggerDoesNotRerun() {
        when(runService.createOrGet(any())).thenReturn(run(RunStatus.SUCCEEDED, 3));

        AiRun result = service.run(7L, 1L, LocalDate.of(2026, 11, 22), "CRON");

        assertThat(result.getStatus()).isEqualTo(RunStatus.SUCCEEDED.name());
        verify(runService, never()).claimForExecution(anyLong(), anyString(), any(), any());
        verify(automationRunService, never()).run(anyLong(), anyLong(), anyString(), anyString(), any(), any(),
                anyLong(), anyLong(), anyInt(), any(), any());
    }


    @Test
    @DisplayName("节点没产出制品：不算成功，run 记 PARTIAL（成功=有交付物）")
    void missingDeliverableIsNotSuccess() {
        AiRun run = run(RunStatus.PENDING, 0);
        AiRun claimed = run(RunStatus.RUNNING, 1);
        when(runService.createOrGet(any())).thenReturn(run);
        when(runService.claimForExecution(eq(9L), anyString(), any(), any())).thenReturn(new AiRunService.ClaimResult(claimed, true));
        stubNodeLookups();
        stubNodesLifecycle();
        when(factService.queryForNightUsable(eq(7L), eq(1L), any(), any(), anyInt())).thenReturn(List.of(fact()));
        when(automationRunService.run(anyLong(), anyLong(), anyString(), anyString(), any(), any(),
                anyLong(), anyLong(), anyInt(), any(), any()))
                .thenReturn(new AutomationRunService.RunResult("r1", 1L, "p", "m", "我没产出", null, 1));
        when(nodeMapper.selectById(anyLong())).thenReturn(node("draft", 2));
        // 制品表里没有新记录
        when(invocationMapper.selectList(any())).thenReturn(List.of());
        when(runService.finishRun(anyLong(), anyInt(), any(), anyString()))
                .thenReturn(run(RunStatus.PARTIAL, 1));

        service.run(7L, 1L, LocalDate.of(2026, 11, 22), "API");

        ArgumentCaptor<RunStatus> status = ArgumentCaptor.forClass(RunStatus.class);
        verify(runService).finishRun(eq(9L), eq(1), status.capture(), anyString());
        assertThat(status.getValue()).isEqualTo(RunStatus.PARTIAL);
    }


    @Test
    @DisplayName("开闸门：draft 产出后停在 WAITING_HUMAN，晨报节点不跑")
    void gateStopsBeforeBrief() {
        org.springframework.test.util.ReflectionTestUtils.setField(service, "gateEnabled", true);
        AiRun run = run(RunStatus.PENDING, 0);
        AiRun claimed = run(RunStatus.RUNNING, 1);
        when(runService.createOrGet(any())).thenReturn(run);
        when(runService.claimForExecution(eq(9L), anyString(), any(), any())).thenReturn(new AiRunService.ClaimResult(claimed, true));
        stubNodeLookups();
        stubNodesLifecycle();
        when(factService.queryForNightUsable(eq(7L), eq(1L), any(), any(), anyInt())).thenReturn(List.of(fact()));
        when(automationRunService.run(anyLong(), anyLong(), anyString(), anyString(), any(), any(),
                anyLong(), anyLong(), anyInt(), any(), any()))
                .thenReturn(new AutomationRunService.RunResult("r1", 1L, "p", "m", "方案已出", null, 1));
        Project project = new Project();
        project.setId(1L);
        project.setManagerId(9L);
        when(projectMapper.selectById(1L)).thenReturn(project);
        when(runService.require(9L)).thenReturn(run(RunStatus.WAITING_HUMAN, 1));

        service.run(7L, 1L, LocalDate.of(2026, 11, 22), "AUTOLOOP");

        // 只跑了 draft，晨报节点被闸门挡住；gate/node/run 暂停由同一事务服务完成。
        verify(automationRunService, times(1)).run(anyLong(), anyLong(), anyString(), anyString(),
                any(), any(), anyLong(), anyLong(), anyInt(), any(), any());
        verify(gateService).requestNightGateAndPause(eq(9L), anyLong(), eq(1), eq(1),
                eq(9L), anyString(), any(), anyString());
        verify(runService, never()).finishRun(eq(9L), eq(1),
                eq(RunStatus.WAITING_HUMAN), anyString());
    }

    @Test
    @DisplayName("闸门通过后续跑：只补跑未完成的晨报节点并收尾")
    void resumeAfterGateRunsRemainingNodes() {
        AiRun waiting = run(RunStatus.WAITING_HUMAN, 1);
        AiRun running = run(RunStatus.RUNNING, 2);
        when(runService.require(9L)).thenReturn(waiting, run(RunStatus.SUCCEEDED, 2));
        when(runService.claimForExecution(eq(9L), anyString(), any(), any())).thenReturn(new AiRunService.ClaimResult(running, true));
        AiRunNode facts = node("facts", 1);
        facts.setStatus(NodeStatus.SUCCEEDED.name());
        AiRunNode draft = node("draft", 2);
        draft.setStatus(NodeStatus.SUCCEEDED.name());
        AiRunNode brief = node("brief", 3);
        when(nodeMapper.selectOne(any())).thenReturn(facts, draft, brief, brief);
        AiRunNode started = node("brief", 3);
        started.setStartedAt(java.time.LocalDateTime.now());
        started.setAttempt(1);
        when(runService.startNode(anyLong(), anyInt(), any())).thenReturn(started);
        when(runService.finishNode(anyLong(), anyInt(), any(), any(), any(), any()))
                .thenReturn(brief);
        when(factService.queryForNightUsable(eq(7L), eq(1L), any(), any(), anyInt())).thenReturn(List.of(fact()));
        when(automationRunService.run(anyLong(), anyLong(), anyString(), anyString(), any(), any(),
                anyLong(), anyLong(), anyInt(), any(), any()))
                .thenReturn(new AutomationRunService.RunResult("r3", 3L, "p", "m", "晨报写好了", null, 1));
        when(briefMapper.selectOne(any())).thenReturn(null, brief());
        when(nodeMapper.update(any(AiRunNode.class), any())).thenReturn(1);
        when(runService.finishRun(anyLong(), anyInt(), any(), anyString()))
                .thenReturn(run(RunStatus.SUCCEEDED, 2));

        service.resumeAfterGate(9L);

        // 新 claim epoch=2 只被实际续跑的 brief 采纳；已完成/上游节点不重写。
        ArgumentCaptor<AiRunNode> epochPatch = ArgumentCaptor.forClass(AiRunNode.class);
        verify(nodeMapper).update(epochPatch.capture(), any());
        assertThat(epochPatch.getValue().getId()).isEqualTo(3L);
        assertThat(epochPatch.getValue().getEpoch()).isEqualTo(2);
        verify(runService).startNode(eq(3L), eq(2), any());
        // 只补了晨报一个节点
        verify(automationRunService, times(1)).run(anyLong(), anyLong(), anyString(), anyString(),
                any(), any(), anyLong(), anyLong(), anyInt(), any(), any());
        ArgumentCaptor<RunStatus> status = ArgumentCaptor.forClass(RunStatus.class);
        verify(runService).finishRun(eq(9L), eq(2), status.capture(), anyString());
        assertThat(status.getValue()).isEqualTo(RunStatus.SUCCEEDED);
    }


    @Test
    @DisplayName("直接审批回调也重新授权：组合撤销/令牌关闭时不领取、不读事实、不派模型")
    void directApprovalContinuationRejectsWhenCurrentAuthorizationDenied() {
        AiRun waiting = run(RunStatus.WAITING_HUMAN, 1);
        when(runService.require(9L)).thenReturn(waiting);
        when(authorizationService.denial(waiting))
                .thenReturn("恢复拒绝：原定时授权组合已撤销");

        assertThatThrownBy(() -> service.resumeAfterGate(9L))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("原定时授权组合已撤销");

        verify(runService, never()).claimForExecution(anyLong(), anyString(), any(), any());
        verify(factService, never()).queryForNightUsable(any(), any(), any(), any(), anyInt());
        verify(automationRunService, never()).run(anyLong(), anyLong(), anyString(), anyString(),
                any(), any(), anyLong(), anyLong(), anyInt(), any(), any());
    }

    @Test
    @DisplayName("审批续跑拒绝跳越前置：PENDING/FAILED/UNKNOWN 都不会派发后继晨报")
    void approvalContinuationRejectsIncompleteOrAbnormalPrefix() {
        AiRun waiting = run(RunStatus.WAITING_HUMAN, 1);
        when(runService.require(9L)).thenReturn(waiting);
        for (NodeStatus factsStatus : List.of(NodeStatus.PENDING, NodeStatus.FAILED,
                NodeStatus.UNKNOWN)) {
            AiRunNode facts = node("facts", 1);
            facts.setStatus(factsStatus.name());
            AiRunNode draft = node("draft", 2);
            draft.setStatus(NodeStatus.SUCCEEDED.name());
            AiRunNode brief = node("brief", 3);
            when(nodeMapper.selectOne(any())).thenReturn(facts, draft, brief);

            assertThatThrownBy(() -> service.resumeAfterGate(9L))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("前序节点未完成");
        }

        verify(runService, never()).claimForExecution(anyLong(), anyString(), any(), any());
        verify(factService, never()).queryForNightUsable(any(), any(), any(), any(), anyInt());
        verify(automationRunService, never()).run(anyLong(), anyLong(), anyString(), anyString(),
                any(), any(), anyLong(), anyLong(), anyInt(), any(), any());
    }

    @Test
    @DisplayName("开闸门但 draft 未决调用：先记 UNKNOWN，不建新闸也不派 next")
    void unknownDraftDoesNotCreateGate() {
        org.springframework.test.util.ReflectionTestUtils.setField(service, "gateEnabled", true);
        AiRun run = run(RunStatus.PENDING, 0);
        AiRun claimed = run(RunStatus.RUNNING, 1);
        when(runService.createOrGet(any())).thenReturn(run);
        when(runService.claimForExecution(eq(9L), anyString(), any(), any()))
                .thenReturn(new AiRunService.ClaimResult(claimed, true));
        stubNodeLookups();
        stubNodesLifecycle();
        when(factService.queryForNightUsable(eq(7L), eq(1L), any(), any(), anyInt()))
                .thenReturn(List.of(fact()));
        when(automationRunService.run(anyLong(), anyLong(), anyString(), anyString(), any(), any(),
                anyLong(), anyLong(), anyInt(), any(), any()))
                .thenReturn(new AutomationRunService.RunResult("r1", 1L, "p", "m", "方案已出", null, 1));
        // facts 启动前/收尾、draft 启动前均为 0；draft 模型返回后的未知检查为 1。
        when(invocationMapper.selectCount(any())).thenReturn(0L, 0L, 0L, 1L);
        when(nodeMapper.update(any(AiRunNode.class), any())).thenReturn(1);
        when(runService.finishRun(anyLong(), anyInt(), any(), anyString()))
                .thenReturn(run(RunStatus.PARTIAL, 1));

        service.run(7L, 1L, LocalDate.of(2026, 11, 22), "AUTOLOOP");

        verify(gateService, never()).requestNightGateAndPause(anyLong(), anyLong(), anyInt(),
                anyInt(), anyLong(), anyString(), any(), anyString());
        verify(automationRunService, times(1)).run(anyLong(), anyLong(), anyString(), anyString(),
                any(), any(), anyLong(), anyLong(), anyInt(), any(), any());
        ArgumentCaptor<RunStatus> status = ArgumentCaptor.forClass(RunStatus.class);
        verify(runService).finishRun(eq(9L), eq(1), status.capture(), anyString());
        assertThat(status.getValue()).isEqualTo(RunStatus.PARTIAL);
    }

    @Test
    @DisplayName("审批续跑遇到更高 epoch 的待执行节点：不启动也不写旧失败")
    void resumeDoesNotDowngradeHigherEpoch() {
        AiRun waiting = run(RunStatus.WAITING_HUMAN, 1);
        AiRun running = run(RunStatus.RUNNING, 2);
        when(runService.require(9L)).thenReturn(waiting, run(RunStatus.SUCCEEDED, 2));
        when(runService.claimForExecution(eq(9L), anyString(), any(), any())).thenReturn(new AiRunService.ClaimResult(running, true));
        AiRunNode facts = node("facts", 1);
        facts.setStatus(NodeStatus.SUCCEEDED.name());
        AiRunNode draft = node("draft", 2);
        draft.setStatus(NodeStatus.SUCCEEDED.name());
        AiRunNode brief = node("brief", 3);
        brief.setEpoch(3);
        when(nodeMapper.selectOne(any())).thenReturn(facts, draft, brief, brief);
        when(factService.queryForNightUsable(eq(7L), eq(1L), any(), any(), anyInt()))
                .thenReturn(List.of(fact()));

        service.resumeAfterGate(9L);

        verify(runService, never()).startNode(anyLong(), anyInt(), any());
        verify(nodeMapper, never()).update(any(AiRunNode.class), any());
        verify(automationRunService, never()).run(anyLong(), anyLong(), anyString(), anyString(),
                any(), any(), anyLong(), anyLong(), anyInt(), any(), any());
    }

    @Test
    @DisplayName("有结果未知的调用：节点记 UNKNOWN（不是成功），run 记 PARTIAL")
    void unknownInvocationMarksNodeUnknown() {
        AiRun run = run(RunStatus.PENDING, 0);
        AiRun claimed = run(RunStatus.RUNNING, 1);
        when(runService.createOrGet(any())).thenReturn(run);
        when(runService.claimForExecution(eq(9L), anyString(), any(), any())).thenReturn(new AiRunService.ClaimResult(claimed, true));
        stubNodeLookups();
        // 这个用例里 draft 直接转 UNKNOWN、brief 因缺晨报失败，所以只用到 startNode
        when(runService.startNode(anyLong(), anyInt(), any())).thenAnswer(inv -> {
            AiRunNode started = node("draft", 2);
            started.setAttempt(1);
            started.setStartedAt(java.time.LocalDateTime.now());
            return started;
        });
        when(factService.queryForNightUsable(eq(7L), eq(1L), any(), any(), anyInt())).thenReturn(List.of(fact()));
        when(automationRunService.run(anyLong(), anyLong(), anyString(), anyString(), any(), any(),
                anyLong(), anyLong(), anyInt(), any(), any()))
                .thenReturn(new AutomationRunService.RunResult("r1", 1L, "p", "m", "试过了", null, 1));
        // facts 启动前/收尾、draft 启动前均为 0；draft 模型返回后有一次调用停在 STARTED/UNKNOWN
        when(invocationMapper.selectCount(any())).thenReturn(0L, 0L, 0L, 1L);
        when(nodeMapper.update(any(AiRunNode.class), any())).thenReturn(1);
        when(runService.finishRun(anyLong(), anyInt(), any(), anyString()))
                .thenReturn(run(RunStatus.PARTIAL, 1));

        service.run(7L, 1L, LocalDate.of(2026, 11, 22), "API");

        ArgumentCaptor<AiRunNode> nodePatch = ArgumentCaptor.forClass(AiRunNode.class);
        verify(nodeMapper, org.mockito.Mockito.atLeastOnce()).update(nodePatch.capture(), any());
        assertThat(nodePatch.getAllValues()).anySatisfy(p ->
                assertThat(p.getStatus()).isEqualTo(NodeStatus.UNKNOWN.name()));
        ArgumentCaptor<RunStatus> status = ArgumentCaptor.forClass(RunStatus.class);
        verify(runService).finishRun(eq(9L), eq(1), status.capture(), anyString());
        assertThat(status.getValue()).isEqualTo(RunStatus.PARTIAL);
    }

    private String compactInvocation(String content, String hash) {
        return "{\"content\":\"" + content + "\",\"isError\":false,"
                + "\"contentSha256\":\"" + hash + "\"}";
    }

    private RunOutcome runWithInvocationResult(String resultJson) {
        return runWithInvocationResult(resultJson, null);
    }

    private RunOutcome runWithInvocationResult(String resultJson, AiInvocation replayedSource) {
        if (replayedSource != null) {
            AiInvocation alias = replayAlias(replayedSource, 2);
            return runWithWrites(List.of(draftAtAttempt(2), alias), 2);
        }
        AiInvocation brief = invocation(3L, 1, "save_daily_brief", BRIEF_ARGS, resultJson);
        return runWithWrites(List.of(draftInvocation(), brief), 1);
    }

    private RunOutcome runWithWrites(List<AiInvocation> writes, int attempt) {
        return runWithWrites(writes, attempt, 0);
    }

    private RunOutcome runWithWrites(List<AiInvocation> writes, int attempt, int rework) {
        AiRun run = run(RunStatus.PENDING, 0);
        AiRun claimed = run(RunStatus.RUNNING, 1);
        when(runService.createOrGet(any())).thenReturn(run);
        when(runService.claimForExecution(eq(9L), anyString(), any(), any()))
                .thenReturn(new AiRunService.ClaimResult(claimed, true));
        stubNodeLookups();
        stubNodesLifecycle(attempt, rework);
        when(factService.queryForNightUsable(eq(7L), eq(1L), any(), any(), anyInt()))
                .thenReturn(List.of(fact()));
        when(automationRunService.run(anyLong(), anyLong(), anyString(), anyString(), any(), any(),
                anyLong(), anyLong(), anyInt(), any(), any()))
                .thenReturn(new AutomationRunService.RunResult("r1", 1L, "p", "m", "写好了", null, 1));
        lenient().when(briefMapper.selectOne(any())).thenReturn(null, brief());
        when(invocationMapper.selectList(any())).thenReturn(writes);
        when(runService.finishRun(anyLong(), anyInt(), any(), anyString()))
                .thenReturn(run(RunStatus.SUCCEEDED, 1));

        service.run(7L, 1L, LocalDate.of(2026, 11, 22), "AUTOLOOP");

        ArgumentCaptor<String> outputs = ArgumentCaptor.forClass(String.class);
        verify(runService, org.mockito.Mockito.atLeastOnce()).finishNode(
                anyLong(), anyInt(), eq(NodeStatus.SUCCEEDED), outputs.capture(), isNull(), isNull());
        ArgumentCaptor<RunStatus> status = ArgumentCaptor.forClass(RunStatus.class);
        verify(runService).finishRun(eq(9L), eq(1), status.capture(), anyString());
        String briefOutput = outputs.getAllValues().stream()
                .filter(output -> output.contains("briefId"))
                .findFirst().orElse(null);
        return new RunOutcome(status.getValue(), briefOutput);
    }

    private record RunOutcome(RunStatus status, String briefOutput) {
    }

    private void stubNodeLookups() {
        when(nodeMapper.selectOne(any())).thenReturn(
                node("facts", 1), node("draft", 2), node("brief", 3),
                node("facts", 1), node("draft", 2), node("brief", 3));
    }

    private void stubNodesLifecycle() {
        stubNodesLifecycle(1, 0);
    }

    private void stubNodesLifecycle(int attempt, int rework) {
        when(runService.startNode(anyLong(), anyInt(), any())).thenAnswer(inv -> {
            long nodeId = inv.getArgument(0);
            AiRunNode started = node(NightBatchService.NODES.get((int) nodeId - 1).key(), (int) nodeId);
            started.setAttempt(attempt);
            started.setReworkCount(rework);
            started.setStartedAt(java.time.LocalDateTime.now());
            return started;
        });
        when(runService.finishNode(anyLong(), anyInt(), any(), any(), any(), any()))
                .thenAnswer(inv -> node("brief", 3));
    }

    private static AiRun run(RunStatus status, int epoch) {
        AiRun run = new AiRun();
        run.setId(9L);
        run.setProjectId(1L);
        run.setOwnerUserId(7L);
        run.setBizDate(LocalDate.of(2026, 11, 22));
        run.setStatus(status.name());
        run.setEpoch(epoch);
        return run;
    }

    private static AiRunNode node(String key, int seq) {
        AiRunNode node = new AiRunNode();
        node.setId((long) seq);
        node.setRunId(9L);
        node.setNodeKey(key);
        node.setSeq(seq);
        node.setStatus(NodeStatus.PENDING.name());
        node.setEpoch(1);
        node.setAttempt(0);
        node.setReworkCount(0);
        return node;
    }

    private AiInvocation draftInvocation() {
        return draftAtAttempt(1);
    }

    private AiInvocation draftAtAttempt(int attempt) {
        return invocation(2L, attempt, "save_artifact", DRAFT_ARGS, DRAFT_RESULT);
    }

    private AiInvocation invocation(long nodeId, int attempt, String tool, String args,
                                           String result) {
        AiInvocation row = new AiInvocation();
        row.setId(nodeId * 10 + attempt);
        row.setRunId(9L);
        row.setNodeId(nodeId);
        row.setAttempt(attempt);
        row.setCallId("source-" + nodeId);
        row.setToolName(tool);
        row.setArgsJson(args);
        row.setLogicalActionKey(invocationService.logicalActionKey(tool, args, attempt));
        row.setStatus("SUCCEEDED");
        row.setResultJson(result);
        return row;
    }

    private AiInvocation replayAlias(AiInvocation source, int attempt) {
        LocalDate approvedDate = LocalDate.of(2026, 11, 23);
        String businessIntent = invocationService.businessSlot(
                source.getToolName(), source.getArgsJson(), 1L, approvedDate);
        String retryArgs = source.getToolName().equals("save_daily_brief")
                ? "{\"projectId\":1,\"content\":\"重试改写的正文\"}" : DRAFT_ARGS;
        AiInvocationService.BeginCall call = new AiInvocationService.BeginCall(9L, source.getNodeId(),
                attempt, "alias-" + source.getNodeId(), source.getToolName(), retryArgs,
                7L, 1L, businessIntent, "none", true);
        source.setLogicalActionKey(invocationService.logicalActionKey(
                source.getToolName(), source.getArgsJson(), source.getAttempt()));
        ArgumentCaptor<AiInvocation> saved = ArgumentCaptor.forClass(AiInvocation.class);
        doAnswer(inv -> {
            AiInvocation row = inv.getArgument(0);
            row.setId(100L);
            return null;
        }).when(invocationStore).insert(saved.capture());
        assertThat(invocationService.recordReplayAlias(call, source, source)).isTrue();
        when(invocationStore.findById(source.getId())).thenReturn(source);
        return saved.getValue();
    }

    private static String legacyBriefArgs() {
        return new ObjectMapper().createObjectNode().put("projectId", 1)
                .put("content", BRIEF_CONTENT).toString();
    }

    private static String legacyBriefResult() {
        return "{\"content\":\"" + BRIEF_MESSAGE + "\",\"isError\":false}";
    }

    private static AiArtifact artifact() {
        AiArtifact artifact = new AiArtifact();
        artifact.setId(22L);
        artifact.setProjectId(1L);
        artifact.setOwnerUserId(7L);
        artifact.setKind("PLAN");
        artifact.setTitle("方案");
        artifact.setContent("正文");
        return artifact;
    }

    private static AiBrief brief() {
        AiBrief brief = new AiBrief();
        brief.setId(21L);
        brief.setUserId(7L);
        brief.setProjectId(1L);
        brief.setBriefDate(LocalDate.of(2026, 11, 23));
        brief.setContent(BRIEF_CONTENT);
        return brief;
    }

    private static ProjectFact fact() {
        ProjectFact fact = new ProjectFact();
        fact.setId(5L);
        fact.setProjectId(1L);
        return fact;
    }
}

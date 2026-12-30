package com.bu.management.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.bu.management.config.ProjectContextProperties;
import com.bu.management.entity.AiArtifact;
import com.bu.management.entity.AiGate;
import com.bu.management.entity.AiInvocation;
import com.bu.management.entity.AiRun;
import com.bu.management.entity.AiRunNode;
import com.bu.management.entity.User;
import com.bu.management.mapper.AiGateMapper;
import com.bu.management.mapper.AiInvocationMapper;
import com.bu.management.mapper.UserMapper;
import com.bu.management.orchestration.AiGateService;
import com.bu.management.orchestration.CodeTaskRunService;
import com.bu.management.orchestration.NightBatchService;
import com.bu.management.orchestration.NightRunTargetPolicy;
import com.bu.management.orchestration.NightRunTargetValidator;
import com.bu.management.orchestration.SyncCheckService;
import com.bu.management.service.AiArtifactService;
import com.bu.management.service.AiRunAccessService;
import com.bu.management.service.ProjectFactAccessGuard;
import com.bu.management.vo.Result;
import java.lang.reflect.RecordComponent;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.List;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

/**
 * 云端编码与闸门审批接口安全契约测试：
 * 1) 禁用/缺失账号返回 401；
 * 2) decideGate 缺失乐观锁快照返回 400；
 * 3) 无项目写权限返回 403；
 * 4) 跨 run 闸门返回 404。
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class AiRunControllerCodeTaskTest {

    private static final long ACTIVE_USER = 5L;
    private static final long DISABLED_USER = 6L;
    private static final long PROJECT_ID = 11L;
    private static final long RUN_ID = 100L;
    private static final long GATE_ID = 500L;

    @Mock private NightBatchService nightBatchService;
    @Mock private SyncCheckService syncCheckService;
    @Mock private AiRunAccessService runAccessService;
    @Mock private AiInvocationMapper invocationMapper;
    @Mock private ProjectContextProperties properties;
    @Mock private ProjectFactAccessGuard projectAccessGuard;
    @Mock private UserMapper userMapper;
    @Mock private NightRunTargetValidator targetValidator;
    @Mock private NightRunTargetPolicy targetPolicy;
    @Mock private CodeTaskRunService codeTaskRunService;
    @Mock private AiGateMapper gateMapper;
    @Mock private AiGateService gateService;
    @Mock private AiArtifactService artifactService;

    private AiRunController controller;

    @BeforeAll
    static void initTableInfo() {
        MapperBuilderAssistant assistant = new MapperBuilderAssistant(new MybatisConfiguration(), "");
        TableInfoHelper.initTableInfo(assistant, AiInvocation.class);
        TableInfoHelper.initTableInfo(assistant, AiGate.class);
    }

    @BeforeEach
    void setUp() {
        controller = new AiRunController(
                nightBatchService, syncCheckService, runAccessService, invocationMapper,
                properties, projectAccessGuard, userMapper, targetValidator, targetPolicy,
                codeTaskRunService, gateMapper, gateService, artifactService);

        User active = new User();
        active.setId(ACTIVE_USER);
        active.setStatus(1);
        User disabled = new User();
        disabled.setId(DISABLED_USER);
        disabled.setStatus(0);
        when(userMapper.selectById(ACTIVE_USER)).thenReturn(active);
        when(userMapper.selectById(DISABLED_USER)).thenReturn(disabled);
    }

    @Test
    @DisplayName("禁用账号访问列表、详情、发起编码与审批闸门均返回 401")
    void disabledAccountRejectedWith401() {
        assertThat(controller.list(DISABLED_USER, null, null, null, null).getCode()).isEqualTo(401);
        assertThat(controller.detail(DISABLED_USER, RUN_ID).getCode()).isEqualTo(401);
        assertThat(controller.createCodeTask(DISABLED_USER,
                new CodeTaskRunService.CreateCodeTaskRequest(PROJECT_ID, 21L, "t", "g", null, false))
                .getCode()).isEqualTo(401);
        assertThat(controller.decideGate(DISABLED_USER, RUN_ID, GATE_ID,
                new AiRunController.GateDecideRequest(true, null, null, 1, 0))
                .getCode()).isEqualTo(401);

        verifyNoInteractions(runAccessService, codeTaskRunService, gateService);
    }

    @Test
    @DisplayName("decideGate 缺失 expectedAttempt 或 expectedRework 时返回 400，禁止绕过乐观锁")
    void decideGateRequiresOptimisticLockSnapshot() {
        Result<AiGate> missingAttempt = controller.decideGate(ACTIVE_USER, RUN_ID, GATE_ID,
                new AiRunController.GateDecideRequest(true, "ok", null, null, 0));
        Result<AiGate> missingRework = controller.decideGate(ACTIVE_USER, RUN_ID, GATE_ID,
                new AiRunController.GateDecideRequest(true, "ok", null, 1, null));

        assertThat(missingAttempt.getCode()).isEqualTo(400);
        assertThat(missingAttempt.getMessage()).contains("expectedAttempt");
        assertThat(missingRework.getCode()).isEqualTo(400);
        verifyNoInteractions(gateService);
    }

    @Test
    @DisplayName("无项目写权限时拒绝发起编码与审批闸门（返回 403）")
    void rejectsWithoutProjectWritePermission() {
        when(projectAccessGuard.canWrite(ACTIVE_USER, PROJECT_ID)).thenReturn(false);
        AiRun run = codeTaskRun(RUN_ID, PROJECT_ID);
        when(runAccessService.findVisible(ACTIVE_USER, RUN_ID)).thenReturn(run);

        Result<AiRun> createRes = controller.createCodeTask(ACTIVE_USER,
                new CodeTaskRunService.CreateCodeTaskRequest(PROJECT_ID, 21L, "t", "g", List.of(1L), false));
        Result<AiGate> decideRes = controller.decideGate(ACTIVE_USER, RUN_ID, GATE_ID,
                new AiRunController.GateDecideRequest(true, null, null, 1, 0));

        assertThat(createRes.getCode()).isEqualTo(403);
        assertThat(decideRes.getCode()).isEqualTo(403);
        verifyNoInteractions(codeTaskRunService, gateService);
    }

    @Test
    @DisplayName("跨 run 的 gateId 返回 404，不触发审批")
    void rejectsGateFromOtherRun() {
        when(projectAccessGuard.canWrite(ACTIVE_USER, PROJECT_ID)).thenReturn(true);
        when(runAccessService.findVisible(ACTIVE_USER, RUN_ID)).thenReturn(codeTaskRun(RUN_ID, PROJECT_ID));
        AiGate otherGate = new AiGate();
        otherGate.setId(GATE_ID);
        otherGate.setRunId(999L);
        when(gateMapper.selectById(GATE_ID)).thenReturn(otherGate);

        Result<AiGate> res = controller.decideGate(ACTIVE_USER, RUN_ID, GATE_ID,
                new AiRunController.GateDecideRequest(true, null, null, 1, 0));

        assertThat(res.getCode()).isEqualTo(404);
        verifyNoInteractions(gateService);
    }

    @Test
    @DisplayName("合法审批通过后触发 CODE_TASK 异步续跑")
    void validApproveTriggersAsyncResume() {
        when(projectAccessGuard.canWrite(ACTIVE_USER, PROJECT_ID)).thenReturn(true);
        when(runAccessService.findVisible(ACTIVE_USER, RUN_ID)).thenReturn(codeTaskRun(RUN_ID, PROJECT_ID));
        AiGate existing = new AiGate();
        existing.setId(GATE_ID);
        existing.setRunId(RUN_ID);
        when(gateMapper.selectById(GATE_ID)).thenReturn(existing);
        AiGate approved = new AiGate();
        approved.setId(GATE_ID);
        approved.setStatus(AiGateService.STATUS_APPROVED);
        when(gateService.approve(GATE_ID, ACTIVE_USER, "同意", 1, 0)).thenReturn(approved);

        Result<AiGate> res = controller.decideGate(ACTIVE_USER, RUN_ID, GATE_ID,
                new AiRunController.GateDecideRequest(true, "同意", null, 1, 0));

        assertThat(res.getCode()).isEqualTo(200);
        verify(codeTaskRunService).resumeAfterGateApprovedAsync(RUN_ID);
    }

    @Test
    @DisplayName("cancel 接口鉴权：禁用账号 401、无权 403、终态 409、发起人或有写权限成员 200")
    void cancelAuthAndConflictContract() {
        assertThat(controller.cancel(DISABLED_USER, RUN_ID).getCode()).isEqualTo(401);

        AiRun run = codeTaskRun(RUN_ID, PROJECT_ID);
        run.setOwnerUserId(99L);
        when(runAccessService.findVisible(ACTIVE_USER, RUN_ID)).thenReturn(run);
        when(projectAccessGuard.canWrite(ACTIVE_USER, PROJECT_ID)).thenReturn(false);
        when(projectAccessGuard.isProjectManager(ACTIVE_USER, PROJECT_ID)).thenReturn(false);
        assertThat(controller.cancel(ACTIVE_USER, RUN_ID).getCode()).isEqualTo(403);

        // 发起人取消终态 run 返回 409
        run.setOwnerUserId(ACTIVE_USER);
        when(codeTaskRunService.cancelRun(RUN_ID, ACTIVE_USER))
                .thenThrow(new IllegalStateException("当前状态（SUCCEEDED）已终态，无法取消"));
        assertThat(controller.cancel(ACTIVE_USER, RUN_ID).getCode()).isEqualTo(409);

        // 正常取消返回完整 RunDetail
        AiRun cancelled = codeTaskRun(RUN_ID, PROJECT_ID);
        cancelled.setStatus("CANCELLED");
        cancelled.setSummary("任务已取消");
        org.mockito.Mockito.doReturn(cancelled).when(codeTaskRunService).cancelRun(RUN_ID, ACTIVE_USER);
        when(nightBatchService.nodes(RUN_ID)).thenReturn(List.of());
        when(invocationMapper.selectCount(any())).thenReturn(0L);
        Result<AiRunController.RunDetail> ok = controller.cancel(ACTIVE_USER, RUN_ID);
        assertThat(ok.getCode()).isEqualTo(200);
        assertThat(ok.getData().run().getStatus()).isEqualTo("CANCELLED");
    }

    @Test
    @DisplayName("reconcile 接口仅允许 CODE_TASK 且严格校验权限，返回完整 RunDetail")
    void reconcileAuthKindAndDetailContract() {
        assertThat(controller.reconcile(DISABLED_USER, RUN_ID).getCode()).isEqualTo(401);

        AiRun nightRun = new AiRun();
        nightRun.setId(RUN_ID);
        nightRun.setProjectId(PROJECT_ID);
        nightRun.setOwnerUserId(ACTIVE_USER);
        nightRun.setKind("NIGHT_BATCH");
        when(runAccessService.findVisible(ACTIVE_USER, RUN_ID)).thenReturn(nightRun);
        assertThat(controller.reconcile(ACTIVE_USER, RUN_ID).getCode()).isEqualTo(400);

        AiRun codeRun = codeTaskRun(RUN_ID, PROJECT_ID);
        codeRun.setOwnerUserId(99L);
        when(runAccessService.findVisible(ACTIVE_USER, RUN_ID)).thenReturn(codeRun);
        when(projectAccessGuard.canWrite(ACTIVE_USER, PROJECT_ID)).thenReturn(false);
        when(projectAccessGuard.isProjectManager(ACTIVE_USER, PROJECT_ID)).thenReturn(false);
        assertThat(controller.reconcile(ACTIVE_USER, RUN_ID).getCode()).isEqualTo(403);

        when(projectAccessGuard.canWrite(ACTIVE_USER, PROJECT_ID)).thenReturn(true);
        codeRun.setStatus("SUCCEEDED");
        when(codeTaskRunService.reconcileRun(RUN_ID)).thenReturn(codeRun);
        when(nightBatchService.nodes(RUN_ID)).thenReturn(List.of());
        when(invocationMapper.selectCount(any())).thenReturn(0L);
        Result<AiRunController.RunDetail> ok = controller.reconcile(ACTIVE_USER, RUN_ID);
        assertThat(ok.getCode()).isEqualTo(200);
        assertThat(ok.getData().run().getStatus()).isEqualTo("SUCCEEDED");
    }

    @Test
    @DisplayName("detail 返回节点 errorMessage 自动脱敏 Bearer / apiKey 并截断")
    void detailSanitizesAndTruncatesNodeErrorMessage() {
        AiRun run = codeTaskRun(RUN_ID, PROJECT_ID);
        when(runAccessService.findVisible(ACTIVE_USER, RUN_ID)).thenReturn(run);
        AiRunNode node = new AiRunNode();
        node.setId(1L);
        node.setRunId(RUN_ID);
        node.setNodeKey(CodeTaskRunService.NODE_CODE_EXEC);
        node.setErrorMessage("fail Authorization: Bearer secret-tok.123 apiKey=my-key-999 " + "x".repeat(600));
        when(nightBatchService.nodes(RUN_ID)).thenReturn(List.of(node));
        when(invocationMapper.selectCount(any())).thenReturn(0L);

        Result<AiRunController.RunDetail> res = controller.detail(ACTIVE_USER, RUN_ID);

        assertThat(res.getCode()).isEqualTo(200);
        String msg = res.getData().nodes().get(0).getErrorMessage();
        assertThat(msg).doesNotContain("secret-tok.123").doesNotContain("my-key-999");
        assertThat(msg).contains("Bearer ***").contains("apiKey=***");
        assertThat(msg.length()).isLessThanOrEqualTo(501);
        // 原始节点对象未被就地篡改
        assertThat(node.getErrorMessage()).contains("secret-tok.123");
    }

    @Test
    @DisplayName("diagnostics 鉴权：禁用账号 401、不可见 404 且不查子表")
    void diagnosticsAuthGuards() {
        assertThat(controller.diagnostics(DISABLED_USER, RUN_ID).getCode()).isEqualTo(401);

        when(runAccessService.findVisible(ACTIVE_USER, RUN_ID)).thenReturn(null);
        Result<AiRunController.RunDiagnostics> missing = controller.diagnostics(ACTIVE_USER, RUN_ID);
        assertThat(missing.getCode()).isEqualTo(404);
        assertThat(missing.getMessage()).isEqualTo("run 不存在");

        verifyNoInteractions(nightBatchService, invocationMapper, gateMapper, artifactService);
    }

    @Test
    @DisplayName("diagnostics 脱敏截断并仅导出制品元数据（不含 content 正文）")
    void diagnosticsSanitizesTruncatesAndExcludesArtifactBody() {
        LocalDateTime t0 = LocalDateTime.of(2026, 12, 30, 10, 0, 0);
        LocalDateTime t1 = t0.plusSeconds(12);
        AiRun run = codeTaskRun(RUN_ID, PROJECT_ID);
        run.setRunNo("CT-20261230-001");
        run.setSopCode("code-delivery");
        run.setSopVersion(1);
        run.setOwnerUserId(ACTIVE_USER);
        run.setBizDate(LocalDate.of(2026, 12, 30));
        run.setTriggerSource("API");
        run.setStatus("FAILED");
        run.setAttempt(1);
        run.setSummary("失败 authorization: raw-run-secret token=abc123");
        run.setStartedAt(t0);
        run.setFinishedAt(t1);
        when(runAccessService.findVisible(ACTIVE_USER, RUN_ID)).thenReturn(run);

        AiRunNode node = new AiRunNode();
        node.setNodeKey(CodeTaskRunService.NODE_CODE_EXEC);
        node.setStatus("FAILED");
        node.setAttempt(1);
        node.setMaxAttempt(2);
        node.setReworkCount(0);
        node.setErrorCode("REMOTE_FAILED");
        node.setErrorMessage("Authorization: Bearer tok.xyz password=pw-99 " + "e".repeat(600));
        node.setOutputJson("{\"authorization\":\"Bearer out.jwt\",\"secret\":\"s1\",\"pad\":\""
                + "o".repeat(2200) + "\"}");
        node.setStartedAt(t0);
        node.setFinishedAt(t0.plusSeconds(8));
        when(nightBatchService.nodes(RUN_ID)).thenReturn(List.of(node));

        AiInvocation inv = new AiInvocation();
        inv.setId(301L);
        inv.setNodeId(901L);
        inv.setAttempt(1);
        inv.setToolName("loopforge_dispatch");
        inv.setStatus("UNKNOWN");
        inv.setErrorCode("TIMEOUT");
        inv.setArgsJson("{\"apiKey\":\"k-args-1\",\"pad\":\"" + "a".repeat(1200) + "\"}");
        inv.setResultJson("{\"token\":\"t-res-2\",\"pad\":\"" + "r".repeat(1800) + "\"}");
        inv.setStartedAt(t0);
        inv.setFinishedAt(t0.plusSeconds(5));
        when(invocationMapper.selectList(any())).thenReturn(List.of(inv));

        AiGate gate = new AiGate();
        gate.setId(GATE_ID);
        gate.setNodeId(900L);
        gate.setStatus("APPROVED");
        gate.setDecidedBy(ACTIVE_USER);
        gate.setDecidedAt(t0);
        gate.setDecision("同意放行 api_key=gate-secret");
        when(gateMapper.selectList(any())).thenReturn(List.of(gate));

        AiArtifact artifact = new AiArtifact();
        artifact.setId(701L);
        artifact.setKind("PATCH");
        artifact.setTitle("[代码] 测试补丁");
        artifact.setStatus("IN_REVIEW");
        artifact.setBranch("ai/CT-20261230-001");
        artifact.setCommitSha("deadbeef");
        artifact.setMrUrl("https://git.example.com/org/repo/pull/1");
        artifact.setTestSummary("PASS token=test-tok");
        artifact.setContent("TOP_SECRET_FULL_BODY_DO_NOT_EXPORT");
        when(artifactService.listByRun(RUN_ID)).thenReturn(List.of(artifact));

        Result<AiRunController.RunDiagnostics> res = controller.diagnostics(ACTIVE_USER, RUN_ID);

        assertThat(res.getCode()).isEqualTo(200);
        AiRunController.RunDiagnostics diag = res.getData();
        assertThat(diag.generatedAt()).isNotBlank();
        assertThat(diag.run().durationMs()).isEqualTo(12_000L);
        assertThat(diag.run().summary())
                .doesNotContain("raw-run-secret")
                .doesNotContain("abc123")
                .contains("authorization: ***")
                .contains("token=***");

        AiRunController.DiagnosticNode dn = diag.nodes().get(0);
        assertThat(dn.durationMs()).isEqualTo(8_000L);
        assertThat(dn.errorMessage())
                .doesNotContain("tok.xyz")
                .doesNotContain("pw-99")
                .contains("Bearer ***")
                .contains("password=***");
        assertThat(dn.errorMessage().length()).isLessThanOrEqualTo(501);
        assertThat(dn.outputSummary())
                .doesNotContain("out.jwt")
                .doesNotContain("s1")
                .contains("Bearer ***");
        assertThat(dn.outputSummary().length()).isLessThanOrEqualTo(2001);

        AiRunController.DiagnosticInvocation di = diag.invocations().get(0);
        assertThat(di.durationMs()).isEqualTo(5_000L);
        assertThat(di.argsSummary()).doesNotContain("k-args-1").contains("\"***\"");
        assertThat(di.argsSummary().length()).isLessThanOrEqualTo(1001);
        assertThat(di.resultSummary()).doesNotContain("t-res-2").contains("\"***\"");
        assertThat(di.resultSummary().length()).isLessThanOrEqualTo(1501);

        AiRunController.DiagnosticGate dg = diag.gates().get(0);
        assertThat(dg.comment()).doesNotContain("gate-secret").contains("api_key=***");

        AiRunController.DiagnosticArtifact da = diag.artifacts().get(0);
        assertThat(da.id()).isEqualTo(701L);
        assertThat(da.branch()).isEqualTo("ai/CT-20261230-001");
        assertThat(da.commitSha()).isEqualTo("deadbeef");
        assertThat(da.testSummary()).doesNotContain("test-tok").contains("token=***");
        List<String> artifactFields = Arrays.stream(AiRunController.DiagnosticArtifact.class.getRecordComponents())
                .map(RecordComponent::getName)
                .toList();
        assertThat(artifactFields).doesNotContain("content");
    }

    @Test
    @DisplayName("metrics 校验禁用账号 401，启用账号委托范围聚合服务返回指标")
    void metricsAuthAndDelegation() {
        assertThat(controller.metrics(DISABLED_USER, 7, PROJECT_ID).getCode()).isEqualTo(401);
        verifyNoInteractions(runAccessService);

        AiRunAccessService.RunMetrics expected = new AiRunAccessService.RunMetrics(
                7, 4, 2, 1, 1, 0, 0, 0, 1, 0.75, 1500L, 6, 1);
        when(runAccessService.aggregateMetrics(ACTIVE_USER, PROJECT_ID, 7)).thenReturn(expected);

        Result<AiRunAccessService.RunMetrics> res = controller.metrics(ACTIVE_USER, 7, PROJECT_ID);

        assertThat(res.getCode()).isEqualTo(200);
        assertThat(res.getData()).isEqualTo(expected);
        verify(runAccessService).aggregateMetrics(ACTIVE_USER, PROJECT_ID, 7);
    }

    private static AiRun codeTaskRun(Long id, Long projectId) {
        AiRun run = new AiRun();
        run.setId(id);
        run.setProjectId(projectId);
        run.setKind(CodeTaskRunService.KIND_CODE_TASK);
        return run;
    }
}

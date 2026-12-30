package com.bu.management.orchestration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.bu.management.config.PiRunnerProperties;
import com.bu.management.config.YunxiaoRuntimeConfig;
import com.bu.management.entity.AiArtifact;
import com.bu.management.entity.AiGate;
import com.bu.management.entity.AiInvocation;
import com.bu.management.entity.AiRun;
import com.bu.management.entity.AiRunNode;
import com.bu.management.entity.Project;
import com.bu.management.entity.ProjectGitRepo;
import com.bu.management.executor.AgentExecutor;
import com.bu.management.executor.ExecutorRegistry;
import com.bu.management.executor.LoopForgeExecutor;
import com.bu.management.executor.PiRunnerExecutor;
import com.bu.management.integration.LoopForgeClient;
import com.bu.management.integration.PiRunnerClient;
import com.bu.management.mapper.AiGateMapper;
import com.bu.management.mapper.AiInvocationMapper;
import com.bu.management.mapper.AiRunMapper;
import com.bu.management.mapper.AiRunNodeMapper;
import com.bu.management.mapper.ProjectGitRepoMapper;
import com.bu.management.mapper.ProjectMapper;
import com.bu.management.service.AiArtifactService;
import com.bu.management.service.AiModelConfigService;
import com.bu.management.service.ProjectFactAccessGuard;
import com.bu.management.service.YunxiaoConfigService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.dao.DuplicateKeyException;

/**
 * 云端编码编排服务单测：
 * 1) 两段式默认流程（方案过 Gate 暂停 WAITING_HUMAN -> 批准后自动执行 code_exec 产出 PATCH 制品）；
 * 2) 空事实先校验，不向 ai_run 写入脏记录；
 * 3) 磁盘不足 (<30G) 熔断拒绝（审批续跑时不永久标 FAILED）；
 * 4) 活跃 code_exec 并发超限 (>=1 RUNNING) 拒绝；
 * 5) 并发/重复 resume 幂等与 ai_invocation 幂等/DuplicateKey/FAILED 冲突处理；
 * 6) 驳回收敛：plan_gate / code_exec / ai_run 统一为 CANCELLED；
 * 7) 跨项目 repoId 越权拒绝。
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class CodeTaskRunServiceTest {

    private static final long GIB = 1024L * 1024L * 1024L;

    @Mock private AiRunMapper runMapper;
    @Mock private AiRunNodeMapper nodeMapper;
    @Mock private AiInvocationMapper invocationMapper;
    @Mock private ProjectGitRepoMapper gitRepoMapper;
    @Mock private ProjectFactAccessGuard accessGuard;
    @Mock private ProjectContextPackager contextPackager;
    @Mock private AiArtifactService artifactService;
    @Mock private AiGateService gateService;
    @Mock private ExecutorRegistry executorRegistry;
    @Mock private AgentExecutor sidecarExecutor;
    @Mock private AgentExecutor piRunnerExecutor;
    @Mock private PiRunnerClient piRunnerClient;
    @Mock private LoopForgeClient loopForgeClient;
    @Mock private AiGateMapper gateMapper;
    @Mock private ProjectMapper projectMapper;
    @Mock private AiModelConfigService aiModelConfigService;
    @Mock private YunxiaoConfigService yunxiaoConfigService;

    private PiRunnerProperties properties;
    private ObjectMapper objectMapper;
    private Map<String, String> fakeEnv;
    private long mockFreeDiskBytes;
    private CodeTaskRunService service;

    @BeforeAll
    static void initTableInfo() {
        MapperBuilderAssistant assistant = new MapperBuilderAssistant(new MybatisConfiguration(), "");
        TableInfoHelper.initTableInfo(assistant, AiRun.class);
        TableInfoHelper.initTableInfo(assistant, AiRunNode.class);
        TableInfoHelper.initTableInfo(assistant, AiInvocation.class);
        TableInfoHelper.initTableInfo(assistant, AiGate.class);
    }

    @BeforeEach
    void setUp() {
        properties = new PiRunnerProperties();
        properties.setEnabled(true);
        properties.setApiToken("pr-token");
        properties.setGithubToken("ghp-default");
        properties.setMinFreeDiskGib(30L);
        properties.setMaxConcurrent(1);
        properties.setTimeoutSeconds(60L);
        objectMapper = new ObjectMapper();
        fakeEnv = new HashMap<>();
        mockFreeDiskBytes = 100L * GIB;

        when(aiModelConfigService.defaultModel()).thenReturn(Optional.of(
                new AiModelConfigService.ModelOption("glm", "glm-4.6", "GLM 4.6")));
        when(aiModelConfigService.resolveModelConfig("glm", "glm-4.6")).thenReturn(
                new AiModelConfigService.ModelConfig(
                        "https://open.bigmodel.cn/api/paas/v4", "glm-4.6", "sk-test", null));

        service = new CodeTaskRunService(
                runMapper, nodeMapper, invocationMapper, gitRepoMapper,
                accessGuard, contextPackager, artifactService, gateService,
                executorRegistry, properties, objectMapper, path -> mockFreeDiskBytes,
                piRunnerClient, loopForgeClient, gateMapper, projectMapper,
                aiModelConfigService, yunxiaoConfigService, fakeEnv::get);

        when(accessGuard.canWrite(5L, 11L)).thenReturn(true);
        when(nodeMapper.selectCount(any())).thenReturn(0L);
        when(nodeMapper.update(any(), any())).thenReturn(1);
        when(executorRegistry.supports("sidecar")).thenReturn(true);
        when(executorRegistry.require("sidecar")).thenReturn(sidecarExecutor);
        when(executorRegistry.supports(PiRunnerExecutor.KIND)).thenReturn(true);
        when(executorRegistry.require(PiRunnerExecutor.KIND)).thenReturn(piRunnerExecutor);
        when(sidecarExecutor.start(any(), any())).thenAnswer(inv -> {
            AgentExecutor.ExecSink sink = inv.getArgument(1);
            sink.onText("## 技术实现方案\n- 基于 [fact:1] 新增导出按钮与接口\n- 验证：运行单测与回归");
            sink.onFinish(AgentExecutor.ExecOutcome.OK, "ok");
            AgentExecutor.ExecHandle handle = mock(AgentExecutor.ExecHandle.class);
            when(handle.await(any(Duration.class))).thenReturn(AgentExecutor.ExecOutcome.OK);
            return handle;
        });

        AtomicLong idGen = new AtomicLong(100L);
        when(runMapper.insert(any(AiRun.class))).thenAnswer(inv -> {
            AiRun r = inv.getArgument(0);
            if (r.getId() == null) {
                r.setId(idGen.incrementAndGet());
            }
            return 1;
        });
        when(nodeMapper.insert(any(AiRunNode.class))).thenAnswer(inv -> {
            AiRunNode n = inv.getArgument(0);
            if (n.getId() == null) {
                n.setId(idGen.incrementAndGet());
            }
            return 1;
        });
        when(artifactService.create(anyLong(), anyLong(), any())).thenAnswer(inv -> {
            AiArtifactService.ArtifactCreateRequest req = inv.getArgument(2);
            AiArtifact a = new AiArtifact();
            a.setId(idGen.incrementAndGet());
            a.setKind(req.kind());
            a.setTitle(req.title());
            a.setContent(req.content());
            a.setBranch(req.branch());
            a.setMrUrl(req.mrUrl());
            a.setCommitSha(req.commitSha());
            a.setTestSummary(req.testSummary());
            a.setStatus(AiArtifactService.STATUS_DRAFT);
            return a;
        });
        when(artifactService.submit(anyLong(), anyLong())).thenAnswer(inv -> {
            AiArtifact a = new AiArtifact();
            a.setId(inv.getArgument(1));
            a.setStatus(AiArtifactService.STATUS_IN_REVIEW);
            return a;
        });
    }

    @AfterEach
    void tearDown() {
        service.shutdown();
    }

    @Test
    @DisplayName("两段式默认流程：先产出 PLAN 并挂 Gate 停在 WAITING_HUMAN，审批通过后自动编码产出 PATCH")
    void twoStageFlowPausesAtGateThenExecutesCode() throws Exception {
        ProjectGitRepo repo = enabledRepo(21L, 11L);
        when(gitRepoMapper.selectById(21L)).thenReturn(repo);
        when(contextPackager.pack(eq(5L), eq(11L), any(), any()))
                .thenReturn(new ProjectContextPackager.ContextBundle(
                        "## context [fact:1]", List.of(1L, 2L), 2, 1, "已打包 2 条事实"));
        AiGate createdGate = new AiGate();
        createdGate.setId(501L);
        when(gateService.request(anyLong(), anyLong(), eq(5L), any(), any())).thenReturn(createdGate);

        List<AiRunNode> capturedNodes = new ArrayList<>();
        when(nodeMapper.insert(any(AiRunNode.class))).thenAnswer(inv -> {
            AiRunNode n = inv.getArgument(0);
            n.setId((long) (200 + capturedNodes.size()));
            capturedNodes.add(n);
            return 1;
        });

        AiRun run = service.startCodeTask(5L, new CodeTaskRunService.CreateCodeTaskRequest(
                11L, 21L, "支持导出 CSV", "在列表页新增导出按钮", List.of(1L, 2L), false));

        assertThat(run.getKind()).isEqualTo(CodeTaskRunService.KIND_CODE_TASK);
        assertThat(run.getStatus()).isEqualTo(RunStatus.WAITING_HUMAN.name());
        AiRunNode execNode = capturedNodes.stream()
                .filter(n -> CodeTaskRunService.NODE_CODE_EXEC.equals(n.getNodeKey()))
                .findFirst().orElseThrow();
        assertThat(execNode.getExecutorKind()).isEqualTo(PiRunnerExecutor.KIND);
        verify(gateService, times(1)).request(eq(run.getId()), anyLong(), eq(5L), any(), any());
        verify(piRunnerExecutor, never()).start(any(), any());

        // 模拟人工审批通过 plan_gate
        AiRunNode gateNode = capturedNodes.stream()
                .filter(n -> CodeTaskRunService.NODE_PLAN_GATE.equals(n.getNodeKey()))
                .findFirst().orElseThrow();
        gateNode.setStatus(NodeStatus.SUCCEEDED.name());

        when(runMapper.selectById(run.getId())).thenReturn(run);
        when(nodeMapper.selectList(any())).thenReturn(capturedNodes);
        when(invocationMapper.selectOne(any())).thenReturn(null);
        when(piRunnerExecutor.start(any(), any())).thenAnswer(inv -> {
            AgentExecutor.ExecSink sink = inv.getArgument(1);
            sink.onSession("pr-run-88");
            sink.onText("{\"runnerRunId\":\"pr-run-88\",\"branch\":\"ai/" + run.getRunNo()
                    + "\",\"mrUrl\":\"https://github.com/org/repo/pull/88\","
                    + "\"commitSha\":\"deadbeef\",\"testSummary\":\"all 15 tests passed\","
                    + "\"diffSummary\":\"3 files changed\",\"logsTail\":\"ok token=secret-log\"}");
            sink.onFinish(AgentExecutor.ExecOutcome.OK, "done");
            AgentExecutor.ExecHandle handle = mock(AgentExecutor.ExecHandle.class);
            when(handle.await(any(Duration.class))).thenReturn(AgentExecutor.ExecOutcome.OK);
            return handle;
        });

        AiRun resumed = service.resumeAfterGateApproved(run.getId());

        assertThat(resumed.getStatus()).isEqualTo(RunStatus.SUCCEEDED.name());
        ArgumentCaptor<AiInvocation> invCaptor = ArgumentCaptor.forClass(AiInvocation.class);
        verify(invocationMapper).insert(invCaptor.capture());
        assertThat(invCaptor.getValue().getToolName()).isEqualTo(CodeTaskRunService.TOOL_PI_RUNNER_DISPATCH);
        assertThat(invCaptor.getValue().getResultJson()).doesNotContain("secret-log").contains("token=***");

        ArgumentCaptor<AiArtifactService.ArtifactCreateRequest> artifactCaptor =
                ArgumentCaptor.forClass(AiArtifactService.ArtifactCreateRequest.class);
        verify(artifactService, times(2)).create(eq(5L), eq(11L), artifactCaptor.capture());
        AiArtifactService.ArtifactCreateRequest patchReq = artifactCaptor.getAllValues().get(1);
        assertThat(patchReq.kind()).isEqualTo(AiArtifactService.KIND_PATCH);
        assertThat(patchReq.mrUrl()).isEqualTo("https://github.com/org/repo/pull/88");
        assertThat(patchReq.commitSha()).isEqualTo("deadbeef");
        assertThat(patchReq.testSummary()).isEqualTo("all 15 tests passed");
        assertThat(patchReq.content()).contains("3 files changed").doesNotContain("secret-log");
        assertThat(patchReq.branch()).startsWith("ai/");
    }

    @Test
    @DisplayName("空事实时直接拒绝，不向 ai_run 写入失败脏记录")
    void emptyFactsRejectedBeforeInsertingRun() {
        when(gitRepoMapper.selectById(21L)).thenReturn(enabledRepo(21L, 11L));
        when(contextPackager.pack(eq(5L), eq(11L), any(), any()))
                .thenReturn(new ProjectContextPackager.ContextBundle("", List.of(), 0, 0, "空"));

        assertThatThrownBy(() -> service.startCodeTask(5L,
                new CodeTaskRunService.CreateCodeTaskRequest(11L, 21L, "标题", "目标", null, false)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("补充至少一条业务事实");

        verify(runMapper, never()).insert(any(AiRun.class));
    }

    @Test
    @DisplayName("宿主机可用磁盘低于 30 GiB 时触发熔断拒绝，审批续跑不永久标 FAILED")
    void rejectsWhenFreeDiskBelowThreshold() {
        mockFreeDiskBytes = 12L * GIB;

        assertThatThrownBy(() -> service.checkExecutionGuardrails(null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("磁盘不足")
                .hasMessageContaining("12 GiB < 30 GiB");

        AiRun run = sampleWaitingRun(301L);
        stubResumableNodes(run, NodeStatus.PENDING);
        assertThatThrownBy(() -> service.resumeAfterGateApproved(301L))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("磁盘不足");
        assertThat(run.getStatus()).isEqualTo(RunStatus.WAITING_HUMAN.name());
    }

    @Test
    @DisplayName("已有 1 个 RUNNING 的 code_exec 节点时触发并发拒绝")
    void rejectsWhenConcurrencyLimitReached() {
        when(nodeMapper.selectCount(any())).thenReturn(1L);

        assertThatThrownBy(() -> service.checkExecutionGuardrails(null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("已有云端编码任务正在执行");
    }

    @Test
    @DisplayName("并发重入 resumeAfterGateApproved 时 CAS 失败幂等返回，不重复派发")
    void concurrentResumeIsIdempotent() {
        AiRun run = sampleWaitingRun(302L);
        stubResumableNodes(run, NodeStatus.PENDING);
        when(nodeMapper.update(any(), any())).thenReturn(0);

        AiRun result = service.resumeAfterGateApproved(302L);

        assertThat(result).isSameAs(run);
        verify(piRunnerExecutor, never()).start(any(), any());
    }

    @Test
    @DisplayName("重复触发命中 ai_invocation 幂等记录（含 DuplicateKeyException 与 FAILED 冲突）不重复派发")
    void idempotentInvocationHandlesSucceededDuplicateKeyAndFailed() {
        AiRun run = sampleWaitingRun(300L);
        stubResumableNodes(run, NodeStatus.PENDING);

        // 1) insert 发生 DuplicateKeyException 时回读已有 SUCCEEDED 记录走幂等
        AiInvocation prev = new AiInvocation();
        prev.setId(901L);
        prev.setStatus("SUCCEEDED");
        prev.setResultJson("{\"mrUrl\":\"https://git.example.com/pr/1\"}");
        when(invocationMapper.selectOne(any())).thenReturn(null, prev);
        when(invocationMapper.insert(any(AiInvocation.class)))
                .thenThrow(new DuplicateKeyException("uk_inv_action"));

        AiRun result = service.resumeAfterGateApproved(300L);
        assertThat(result.getStatus()).isEqualTo(RunStatus.SUCCEEDED.name());
        verify(piRunnerExecutor, never()).start(any(), any());

        // 2) 历史记录为 FAILED 时给出清晰冲突失败，不重复碰撞唯一键
        AiRun run2 = sampleWaitingRun(303L);
        stubResumableNodes(run2, NodeStatus.PENDING);
        AiInvocation failedInv = new AiInvocation();
        failedInv.setId(902L);
        failedInv.setStatus("FAILED");
        when(invocationMapper.selectOne(any())).thenReturn(failedInv);

        AiRun result2 = service.resumeAfterGateApproved(303L);
        assertThat(result2.getStatus()).isEqualTo(RunStatus.FAILED.name());
        assertThat(result2.getSummary()).contains("此前执行失败");
    }

    @Test
    @DisplayName("方案驳回收敛：同步将 plan_gate、code_exec 与 ai_run 统一为 CANCELLED")
    void handleGateRejectedConvergesNodesAndRunToCancelled() {
        AiRun run = sampleWaitingRun(304L);
        String meta = "{\"repoId\":21}";
        AiRunNode gateNode = node(3L, 304L, CodeTaskRunService.NODE_PLAN_GATE, 3, NodeStatus.WAITING_GATE, meta, "{}");
        AiRunNode execNode = node(4L, 304L, CodeTaskRunService.NODE_CODE_EXEC, 4, NodeStatus.PENDING, meta, null);
        when(runMapper.selectById(304L)).thenReturn(run);
        when(nodeMapper.selectList(any())).thenReturn(List.of(gateNode, execNode));

        service.handleGateRejected(304L, "方案范围过大");

        assertThat(run.getStatus()).isEqualTo(RunStatus.CANCELLED.name());
        assertThat(gateNode.getStatus()).isEqualTo(NodeStatus.CANCELLED.name());
        assertThat(execNode.getStatus()).isEqualTo(NodeStatus.CANCELLED.name());
    }

    @Test
    @DisplayName("sidecar 不可用/超时/空回复时明确失败，不静默降级为静态方案草稿")
    void sidecarFailureMarksPlanFailedWithoutTemplateFallback() throws Exception {
        when(gitRepoMapper.selectById(21L)).thenReturn(enabledRepo(21L, 11L));
        when(contextPackager.pack(eq(5L), eq(11L), any(), any()))
                .thenReturn(new ProjectContextPackager.ContextBundle(
                        "## context [fact:1]", List.of(1L), 1, List.of(), 0, "已打包 1 条事实"));

        List<AiRunNode> capturedNodes = new ArrayList<>();
        when(nodeMapper.insert(any(AiRunNode.class))).thenAnswer(inv -> {
            AiRunNode n = inv.getArgument(0);
            n.setId((long) (300 + capturedNodes.size()));
            capturedNodes.add(n);
            return 1;
        });

        // 1) sidecar 未注册
        when(executorRegistry.supports("sidecar")).thenReturn(false);
        assertThatThrownBy(() -> service.startCodeTask(5L,
                new CodeTaskRunService.CreateCodeTaskRequest(11L, 21L, "标题", "目标", List.of(1L), false)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("sidecar");
        AiRunNode planNode1 = capturedNodes.stream()
                .filter(n -> CodeTaskRunService.NODE_PLAN.equals(n.getNodeKey()))
                .findFirst().orElseThrow();
        assertThat(planNode1.getStatus()).isEqualTo(NodeStatus.FAILED.name());
        verify(artifactService, never()).create(anyLong(), anyLong(), any());

        // 2) sidecar 超时（UNKNOWN）取消句柄并明确失败
        capturedNodes.clear();
        when(executorRegistry.supports("sidecar")).thenReturn(true);
        AgentExecutor.ExecHandle timeoutHandle = mock(AgentExecutor.ExecHandle.class);
        when(timeoutHandle.await(any(Duration.class))).thenReturn(AgentExecutor.ExecOutcome.UNKNOWN);
        doReturn(timeoutHandle).when(sidecarExecutor).start(any(), any());
        assertThatThrownBy(() -> service.startCodeTask(5L,
                new CodeTaskRunService.CreateCodeTaskRequest(11L, 21L, "标题", "目标", List.of(1L), false)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("不可用或超时");
        verify(timeoutHandle).cancel();
        verify(artifactService, never()).create(anyLong(), anyLong(), any());

        // 3) sidecar 返回空文本明确失败
        doAnswer(inv -> {
            AgentExecutor.ExecSink sink = inv.getArgument(1);
            sink.onText("   ");
            sink.onFinish(AgentExecutor.ExecOutcome.OK, "ok");
            AgentExecutor.ExecHandle h = mock(AgentExecutor.ExecHandle.class);
            when(h.await(any(Duration.class))).thenReturn(AgentExecutor.ExecOutcome.OK);
            return h;
        }).when(sidecarExecutor).start(any(), any());
        assertThatThrownBy(() -> service.startCodeTask(5L,
                new CodeTaskRunService.CreateCodeTaskRequest(11L, 21L, "标题", "目标", List.of(1L), false)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("空内容");
        verify(artifactService, never()).create(anyLong(), anyLong(), any());
    }

    @Test
    @DisplayName("prepareApprovedCodeRun 记录真实 fileCount/fileIds 且不把 >500 字方案截断成 500 字")
    void prepareApprovedCodeRunRecordsRealFileCountAndFullPlanSummary() throws Exception {
        ProjectGitRepo repo = enabledRepo(21L, 11L);
        when(gitRepoMapper.selectById(21L)).thenReturn(repo);
        when(contextPackager.pack(eq(5L), eq(11L), eq("完成方案"), eq(List.of(1L, 2L))))
                .thenReturn(new ProjectContextPackager.ContextBundle(
                        "## context", List.of(1L, 2L), 2, List.of(71L, 72L), 2,
                        "已打包 2 条项目事实、2 份项目文件（共 10 字符）"));

        List<AiRunNode> capturedNodes = new ArrayList<>();
        when(nodeMapper.insert(any(AiRunNode.class))).thenAnswer(inv -> {
            AiRunNode n = inv.getArgument(0);
            n.setId((long) (400 + capturedNodes.size()));
            capturedNodes.add(n);
            return 1;
        });

        String longPlanBody = "A".repeat(1200) + "-END-MARKER";
        AiRun run = service.prepareApprovedCodeRun(
                5L,
                new CodeTaskRunService.CreateCodeTaskRequest(11L, 21L, "长方案任务", "完成方案", List.of(1L, 2L), true),
                0L,
                longPlanBody);

        AiRunNode contextNode = capturedNodes.stream()
                .filter(n -> CodeTaskRunService.NODE_CONTEXT_PACK.equals(n.getNodeKey()))
                .findFirst().orElseThrow();
        JsonNode contextOut = objectMapper.readTree(contextNode.getOutputJson());
        assertThat(contextOut.path("fileCount").asInt()).isEqualTo(2);
        assertThat(contextOut.path("fileIds")).hasSize(2);
        assertThat(contextOut.path("fileIds").get(0).asLong()).isEqualTo(71L);
        assertThat(contextOut.path("fileIds").get(1).asLong()).isEqualTo(72L);

        AiRunNode planNode = capturedNodes.stream()
                .filter(n -> CodeTaskRunService.NODE_PLAN.equals(n.getNodeKey()))
                .findFirst().orElseThrow();
        JsonNode planOut = objectMapper.readTree(planNode.getOutputJson());
        assertThat(planOut.path("planSummary").asText()).isEqualTo(longPlanBody);

        // 当 planArtifactId=0 时，resumeAfterGateApproved 回退使用完整 planSummary 传给 pi-runner
        when(runMapper.selectById(run.getId())).thenReturn(run);
        when(nodeMapper.selectList(any())).thenReturn(capturedNodes);
        when(invocationMapper.selectOne(any())).thenReturn(null);
        AtomicReference<AgentExecutor.ExecRequest> capturedExecReq = new AtomicReference<>();
        when(piRunnerExecutor.start(any(), any())).thenAnswer(inv -> {
            capturedExecReq.set(inv.getArgument(0));
            AgentExecutor.ExecSink sink = inv.getArgument(1);
            sink.onText("{\"branch\":\"ai/" + run.getRunNo() + "\"}");
            sink.onFinish(AgentExecutor.ExecOutcome.OK, "done");
            AgentExecutor.ExecHandle h = mock(AgentExecutor.ExecHandle.class);
            when(h.await(any(Duration.class))).thenReturn(AgentExecutor.ExecOutcome.OK);
            return h;
        });

        service.resumeAfterGateApproved(run.getId());
        assertThat(capturedExecReq.get().prompt()).contains("-END-MARKER");
        assertThat(capturedExecReq.get().env().get("repoUrl")).isEqualTo("https://github.com/bu/superWork.git");
        assertThat(capturedExecReq.get().env().get("testCommand")).isEqualTo("mvn test -q");
    }

    @Test
    @DisplayName("跨项目 repoId 越权发起时直接拒绝")
    void rejectsCrossProjectRepoId() {
        ProjectGitRepo otherProjectRepo = enabledRepo(99L, 999L);
        when(gitRepoMapper.selectById(99L)).thenReturn(otherProjectRepo);

        assertThatThrownBy(() -> service.startCodeTask(5L,
                new CodeTaskRunService.CreateCodeTaskRequest(11L, 99L, "标题", "目标", null, false)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("不属于该项目");
    }

    @Test
    @DisplayName("startCodeTask 默认将 plan_gate 指派给不同的项目 managerId，否则回落发起人")
    void startCodeTaskAssignsGateToProjectManagerWhenDifferent() {
        ProjectGitRepo repo = enabledRepo(21L, 11L);
        when(gitRepoMapper.selectById(21L)).thenReturn(repo);
        when(contextPackager.pack(eq(5L), eq(11L), any(), any()))
                .thenReturn(new ProjectContextPackager.ContextBundle(
                        "## context [fact:1]", List.of(1L), 1, 0, "1 条事实"));
        AiGate createdGate = new AiGate();
        createdGate.setId(601L);
        when(gateService.request(anyLong(), anyLong(), anyLong(), any(), any())).thenReturn(createdGate);

        Project project = new Project();
        project.setId(11L);
        project.setManagerId(88L);
        when(projectMapper.selectById(11L)).thenReturn(project);

        service.startCodeTask(5L, new CodeTaskRunService.CreateCodeTaskRequest(
                11L, 21L, "指派经理审批", "目标", List.of(1L), false));
        verify(gateService).request(anyLong(), anyLong(), eq(88L), any(), any());

        project.setManagerId(5L);
        service.startCodeTask(5L, new CodeTaskRunService.CreateCodeTaskRequest(
                11L, 21L, "经理即本人", "目标", List.of(1L), false));
        verify(gateService).request(anyLong(), anyLong(), eq(5L), any(), any());
    }

    @Test
    @DisplayName("validateCodeRunnerConfig：无需 loopforgeProjectId，校验模型管理与对应 Git 平台凭据")
    void validateCodeRunnerConfigChecksModelAndGitPlatformWithoutLoopforgeIds() {
        ProjectGitRepo githubRepo = enabledRepo(21L, 11L);
        githubRepo.setLoopforgeProjectId(null);
        githubRepo.setLoopforgeRepositoryId(null);
        assertThat(service.validateCodeRunnerConfig(githubRepo)).isNull();

        properties.setGithubToken("");
        assertThat(service.validateCodeRunnerConfig(githubRepo))
                .contains("GitHub 访问令牌未配置")
                .contains("AI_PI_RUNNER_GITHUB_TOKEN");

        githubRepo.setCredentialRef("github:superwork");
        fakeEnv.put("GIT_TOKEN_GITHUB_SUPERWORK", "ghp-scoped");
        assertThat(service.validateCodeRunnerConfig(githubRepo)).isNull();

        ProjectGitRepo yxRepo = enabledRepo(22L, 11L);
        yxRepo.setRepoUrl("https://codeup.aliyun.com/org/superWork.git");
        when(yunxiaoConfigService.getRuntimeConfig()).thenReturn(new YunxiaoRuntimeConfig(
                false, "center", "https://openapi-rdc.aliyuncs.com", "", "", "NONE", null, null, null));
        assertThat(service.validateCodeRunnerConfig(yxRepo)).contains("云效连接器");

        when(yunxiaoConfigService.getRuntimeConfig()).thenReturn(new YunxiaoRuntimeConfig(
                true, "center", "https://openapi-rdc.aliyuncs.com", "org-1", "yx-tok", "PAGE", null, "OK", "ok"));
        assertThat(service.validateCodeRunnerConfig(yxRepo)).isNull();

        when(aiModelConfigService.defaultModel()).thenReturn(Optional.empty());
        when(aiModelConfigService.listAvailableModels()).thenReturn(List.of());
        assertThat(service.validateCodeRunnerConfig(yxRepo)).contains("模型管理");
    }

    @Test
    @DisplayName("cancelRun：新 pi-runner 走 PiRunnerClient，历史 loopforge 记录兼容走 LoopForgeClient")
    void cancelRunCleansNodesGatesAndRoutesLegacyAndPiRunner() {
        // 1) pi-runner
        AiRun run = sampleWaitingRun(401L);
        run.setStatus(RunStatus.RUNNING.name());
        run.setLeaseOwner("code-task");
        AiRunNode nGate = node(11L, 401L, CodeTaskRunService.NODE_PLAN_GATE, 3, NodeStatus.WAITING_GATE, "{}", "{}");
        AiRunNode nExec = node(12L, 401L, CodeTaskRunService.NODE_CODE_EXEC, 4, NodeStatus.RUNNING, "{}",
                "{\"runnerRunId\":\"pr-remote-1\"}");
        nExec.setExecutorKind(PiRunnerExecutor.KIND);
        AiGate pendingGate = new AiGate();
        pendingGate.setId(701L);
        pendingGate.setRunId(401L);
        pendingGate.setStatus(AiGateService.STATUS_PENDING);

        when(runMapper.selectById(401L)).thenReturn(run);
        when(runMapper.update(any(), any())).thenReturn(1);
        when(nodeMapper.selectList(any())).thenReturn(List.of(nGate, nExec));
        when(gateMapper.selectList(any())).thenReturn(List.of(pendingGate));
        when(piRunnerClient.cancelRun("pr-remote-1")).thenReturn(false);

        AiRun cancelled = service.cancelRun(401L, 5L);

        assertThat(cancelled.getStatus()).isEqualTo(RunStatus.CANCELLED.name());
        assertThat(cancelled.getLeaseOwner()).isNull();
        assertThat(cancelled.getSummary()).contains("远端取消未确认，请人工复核");
        assertThat(nGate.getStatus()).isEqualTo(NodeStatus.CANCELLED.name());
        assertThat(nExec.getStatus()).isEqualTo(NodeStatus.CANCELLED.name());
        verify(gateService).expire(701L);
        verify(piRunnerClient).cancelRun("pr-remote-1");

        // 2) 历史 loopforge_dispatch 兼容走 LoopForgeClient
        AiRun legacyRun = sampleWaitingRun(402L);
        legacyRun.setStatus(RunStatus.RUNNING.name());
        AiRunNode legacyExec = node(13L, 402L, CodeTaskRunService.NODE_CODE_EXEC, 4, NodeStatus.RUNNING, "{}",
                "{\"loopforgeRunId\":\"lf-remote-1\"}");
        legacyExec.setExecutorKind(LoopForgeExecutor.KIND);
        AiInvocation legacyInv = new AiInvocation();
        legacyInv.setToolName(CodeTaskRunService.TOOL_LOOPFORGE_DISPATCH);
        when(runMapper.selectById(402L)).thenReturn(legacyRun);
        when(nodeMapper.selectList(any())).thenReturn(List.of(legacyExec));
        when(invocationMapper.selectOne(any())).thenReturn(legacyInv);
        when(gateMapper.selectList(any())).thenReturn(List.of());
        when(loopForgeClient.cancelRun("lf-remote-1")).thenReturn(true);

        AiRun legacyCancelled = service.cancelRun(402L, 5L);
        assertThat(legacyCancelled.getStatus()).isEqualTo(RunStatus.CANCELLED.name());
        verify(loopForgeClient).cancelRun("lf-remote-1");

        // 终态 run 禁止再次取消
        assertThatThrownBy(() -> service.cancelRun(401L, 5L))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("终态");
    }

    @Test
    @DisplayName("reconcileRun：pi-runner 与历史 LoopForge 均能正确同步并补建唯一 PATCH，绝不重派")
    void reconcileRunSucceededSyncsBothPiRunnerAndLegacyLoopForge() {
        // 1) pi-runner succeeded
        AiRun run = sampleWaitingRun(501L);
        run.setStatus(RunStatus.PARTIAL.name());
        AiRunNode nCtx = node(1L, 501L, CodeTaskRunService.NODE_CONTEXT_PACK, 1, NodeStatus.SUCCEEDED,
                "{}", "{\"factIds\":[1,2]}");
        AiRunNode nExec = node(4L, 501L, CodeTaskRunService.NODE_CODE_EXEC, 4, NodeStatus.UNKNOWN,
                "{\"repoId\":21,\"title\":\"核对任务\",\"workBranch\":\"ai/CT-501\"}",
                "{\"runnerRunId\":\"pr-501\"}");
        nExec.setExecutorKind(PiRunnerExecutor.KIND);
        AiInvocation inv = new AiInvocation();
        inv.setId(801L);
        inv.setRunId(501L);
        inv.setToolName(CodeTaskRunService.TOOL_PI_RUNNER_DISPATCH);
        inv.setStatus("UNKNOWN");

        when(runMapper.selectById(501L)).thenReturn(run);
        when(nodeMapper.selectList(any())).thenReturn(List.of(nCtx, nExec));
        when(invocationMapper.selectOne(any())).thenReturn(inv);
        when(artifactService.listByRun(501L)).thenReturn(List.of());
        when(piRunnerClient.getRun("pr-501")).thenReturn(new PiRunnerClient.RunStatusResult(
                "pr-501", "501", "succeeded", "ai/CT-501", "main", "cafebabe",
                "https://github.com/org/repo/pull/501", "1 file changed", "20 passed",
                "done token=reconcile-secret", null, 1234L, null, null));

        AiRun reconciled = service.reconcileRun(501L);

        assertThat(reconciled.getStatus()).isEqualTo(RunStatus.SUCCEEDED.name());
        assertThat(inv.getStatus()).isEqualTo("SUCCEEDED");
        assertThat(inv.getResultJson()).doesNotContain("reconcile-secret").contains("token=***");
        assertThat(nExec.getStatus()).isEqualTo(NodeStatus.SUCCEEDED.name());
        verify(artifactService, times(1)).create(eq(5L), eq(11L), any());
        verify(piRunnerExecutor, never()).start(any(), any());

        // 2) 历史 loopforge_dispatch 兼容核对（已有 PATCH 制品则复用不重复创建）
        AiRun run2 = sampleWaitingRun(502L);
        run2.setStatus(RunStatus.PARTIAL.name());
        AiRunNode nExec2 = node(4L, 502L, CodeTaskRunService.NODE_CODE_EXEC, 4, NodeStatus.UNKNOWN,
                "{\"repoId\":21,\"title\":\"重复核对\",\"workBranch\":\"ai/CT-502\"}",
                "{\"loopforgeRunId\":\"lf-502\"}");
        nExec2.setExecutorKind(LoopForgeExecutor.KIND);
        AiInvocation legacyInv = new AiInvocation();
        legacyInv.setId(802L);
        legacyInv.setRunId(502L);
        legacyInv.setToolName(CodeTaskRunService.TOOL_LOOPFORGE_DISPATCH);
        legacyInv.setStatus("UNKNOWN");
        AiArtifact existingPatch = new AiArtifact();
        existingPatch.setId(999L);
        existingPatch.setKind(AiArtifactService.KIND_PATCH);
        when(runMapper.selectById(502L)).thenReturn(run2);
        when(nodeMapper.selectList(any())).thenReturn(List.of(nCtx, nExec2));
        when(invocationMapper.selectOne(any())).thenReturn(legacyInv);
        when(artifactService.listByRun(502L)).thenReturn(List.of(existingPatch));
        when(loopForgeClient.getRun("lf-502")).thenReturn(new LoopForgeClient.RunStatusResult(
                "lf-502", "completed", "ai/CT-502", null, null, null, null, null));

        AiRun reconciled2 = service.reconcileRun(502L);
        assertThat(reconciled2.getStatus()).isEqualTo(RunStatus.SUCCEEDED.name());
        verify(loopForgeClient).getRun("lf-502");
        verify(artifactService, times(1)).create(eq(5L), eq(11L), any());
    }

    @Test
    @DisplayName("reconcileRun：无 remoteRunId / 不可达 / running / failed / cancelled 均诚实收敛且不重派")
    void reconcileRunHonestStatesWithoutRedispatch() {
        AiRun runNoId = sampleWaitingRun(601L);
        runNoId.setStatus(RunStatus.PARTIAL.name());
        AiRunNode nExec1 = node(4L, 601L, CodeTaskRunService.NODE_CODE_EXEC, 4, NodeStatus.RUNNING, "{}", null);
        when(runMapper.selectById(601L)).thenReturn(runNoId);
        when(nodeMapper.selectList(any())).thenReturn(List.of(nExec1));
        when(invocationMapper.selectOne(any())).thenReturn(null);

        assertThat(service.reconcileRun(601L).getStatus()).isEqualTo(RunStatus.PARTIAL.name());
        assertThat(nExec1.getStatus()).isEqualTo(NodeStatus.UNKNOWN.name());

        // 远端仍在运行保持 RUNNING
        AiRun runRunning = sampleWaitingRun(602L);
        runRunning.setStatus(RunStatus.RUNNING.name());
        AiRunNode nExec2 = node(4L, 602L, CodeTaskRunService.NODE_CODE_EXEC, 4, NodeStatus.RUNNING, "{}",
                "{\"runnerRunId\":\"pr-602\"}");
        nExec2.setExecutorKind(PiRunnerExecutor.KIND);
        when(runMapper.selectById(602L)).thenReturn(runRunning);
        when(nodeMapper.selectList(any())).thenReturn(List.of(nExec2));
        when(piRunnerClient.getRun("pr-602")).thenReturn(new PiRunnerClient.RunStatusResult(
                "pr-602", "602", "running", "ai/CT-602", "main", null, null, null, null, null, null, null, null, null));
        assertThat(service.reconcileRun(602L).getStatus()).isEqualTo(RunStatus.RUNNING.name());

        // 远端失败收敛 FAILED
        when(piRunnerClient.getRun("pr-602")).thenReturn(new PiRunnerClient.RunStatusResult(
                "pr-602", "602", "failed", "ai/CT-602", "main", null, null, null, null, null,
                "Bearer tok-abc boom", null, null, null));
        AiRun failed = service.reconcileRun(602L);
        assertThat(failed.getStatus()).isEqualTo(RunStatus.FAILED.name());
        assertThat(failed.getSummary()).doesNotContain("tok-abc").contains("Bearer ***");

        // 远端取消收敛 CANCELLED
        AiRun runCancel = sampleWaitingRun(603L);
        runCancel.setStatus(RunStatus.PARTIAL.name());
        AiRunNode nExec3 = node(4L, 603L, CodeTaskRunService.NODE_CODE_EXEC, 4, NodeStatus.UNKNOWN, "{}",
                "{\"runnerRunId\":\"pr-603\"}");
        nExec3.setExecutorKind(PiRunnerExecutor.KIND);
        when(runMapper.selectById(603L)).thenReturn(runCancel);
        when(nodeMapper.selectList(any())).thenReturn(List.of(nExec3));
        when(piRunnerClient.getRun("pr-603")).thenReturn(new PiRunnerClient.RunStatusResult(
                "pr-603", "603", "cancelled", "ai/CT-603", "main", null, null, null, null, null, null, null, null, null));
        assertThat(service.reconcileRun(603L).getStatus()).isEqualTo(RunStatus.CANCELLED.name());

        // 远端不可达保持 PARTIAL + UNKNOWN
        AiRun runDown = sampleWaitingRun(604L);
        runDown.setStatus(RunStatus.PARTIAL.name());
        AiRunNode nExec4 = node(4L, 604L, CodeTaskRunService.NODE_CODE_EXEC, 4, NodeStatus.UNKNOWN, "{}",
                "{\"runnerRunId\":\"pr-604\"}");
        nExec4.setExecutorKind(PiRunnerExecutor.KIND);
        when(runMapper.selectById(604L)).thenReturn(runDown);
        when(nodeMapper.selectList(any())).thenReturn(List.of(nExec4));
        when(piRunnerClient.getRun("pr-604"))
                .thenThrow(new PiRunnerClient.TransientPiRunnerException("timeout apiKey=secret123"));
        AiRun unreachable = service.reconcileRun(604L);
        assertThat(unreachable.getStatus()).isEqualTo(RunStatus.PARTIAL.name());
        assertThat(unreachable.getSummary()).doesNotContain("secret123").contains("apiKey=***");

        verify(piRunnerExecutor, never()).start(any(), any());
    }

    private AiRun sampleWaitingRun(Long runId) {
        AiRun run = new AiRun();
        run.setId(runId);
        run.setRunNo("CT-20261230-" + runId);
        run.setKind(CodeTaskRunService.KIND_CODE_TASK);
        run.setProjectId(11L);
        run.setOwnerUserId(5L);
        run.setStatus(RunStatus.WAITING_HUMAN.name());
        return run;
    }

    private void stubResumableNodes(AiRun run, NodeStatus execStatus) {
        ProjectGitRepo repo = enabledRepo(21L, 11L);
        when(gitRepoMapper.selectById(21L)).thenReturn(repo);
        when(runMapper.selectById(run.getId())).thenReturn(run);

        String meta = "{\"repoId\":21,\"title\":\"T\",\"goal\":\"G\",\"workBranch\":\"ai/" + run.getRunNo() + "\"}";
        AiRunNode n1 = node(1L, run.getId(), CodeTaskRunService.NODE_CONTEXT_PACK, 1, NodeStatus.SUCCEEDED, meta, "{\"factIds\":[1]}");
        AiRunNode n2 = node(2L, run.getId(), CodeTaskRunService.NODE_PLAN, 2, NodeStatus.SUCCEEDED, meta, "{\"planArtifactId\":0}");
        AiRunNode n3 = node(3L, run.getId(), CodeTaskRunService.NODE_PLAN_GATE, 3, NodeStatus.SUCCEEDED, meta, "{}");
        AiRunNode n4 = node(4L, run.getId(), CodeTaskRunService.NODE_CODE_EXEC, 4, execStatus, meta, null);
        when(nodeMapper.selectList(any())).thenReturn(List.of(n1, n2, n3, n4));
    }

    private static ProjectGitRepo enabledRepo(Long id, Long projectId) {
        ProjectGitRepo repo = new ProjectGitRepo();
        repo.setId(id);
        repo.setProjectId(projectId);
        repo.setName("superWork");
        repo.setRepoUrl("https://github.com/bu/superWork.git");
        repo.setDefaultBranch("master");
        repo.setWorkDir("backend");
        repo.setTestCommand("mvn test -q");
        repo.setAgent("pi-runner");
        repo.setEnabled(1);
        return repo;
    }

    private static AiRunNode node(Long id, Long runId, String key, int seq, NodeStatus status,
                                  String inputJson, String outputJson) {
        AiRunNode n = new AiRunNode();
        n.setId(id);
        n.setRunId(runId);
        n.setNodeKey(key);
        n.setSeq(seq);
        n.setStatus(status.name());
        n.setAttempt(1);
        n.setInputJson(inputJson);
        n.setOutputJson(outputJson);
        return n;
    }
}

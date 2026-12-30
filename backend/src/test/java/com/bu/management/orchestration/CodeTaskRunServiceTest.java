package com.bu.management.orchestration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.bu.management.config.LoopForgeProperties;
import com.bu.management.entity.AiArtifact;
import com.bu.management.entity.AiGate;
import com.bu.management.entity.AiInvocation;
import com.bu.management.entity.AiRun;
import com.bu.management.entity.AiRunNode;
import com.bu.management.entity.ProjectGitRepo;
import com.bu.management.executor.AgentExecutor;
import com.bu.management.executor.ExecutorRegistry;
import com.bu.management.executor.LoopForgeExecutor;
import com.bu.management.mapper.AiInvocationMapper;
import com.bu.management.mapper.AiRunMapper;
import com.bu.management.mapper.AiRunNodeMapper;
import com.bu.management.mapper.ProjectGitRepoMapper;
import com.bu.management.service.AiArtifactService;
import com.bu.management.service.ProjectFactAccessGuard;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

/**
 * 云端编码编排服务单测：
 * 1) 两段式默认流程（方案过 Gate 暂停 WAITING_HUMAN -> 批准后自动执行 code_exec 产出 PATCH 制品）；
 * 2) 磁盘不足 (<30G) 熔断拒绝；
 * 3) 并发超限 (>=1 RUNNING) 拒绝；
 * 4) 命中 ai_invocation 幂等不重复派发 LoopForge；
 * 5) 跨项目 repoId 越权拒绝。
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
    @Mock private AgentExecutor loopForgeExecutor;

    private LoopForgeProperties properties;
    private ObjectMapper objectMapper;
    private long mockFreeDiskBytes;
    private CodeTaskRunService service;

    @BeforeEach
    void setUp() {
        properties = new LoopForgeProperties();
        properties.setEnabled(true);
        properties.setApiToken("lf-token");
        properties.setMinFreeDiskGib(30L);
        properties.setMaxConcurrent(1);
        properties.setTimeoutSeconds(60L);
        objectMapper = new ObjectMapper();
        mockFreeDiskBytes = 100L * GIB;

        service = new CodeTaskRunService(
                runMapper, nodeMapper, invocationMapper, gitRepoMapper,
                accessGuard, contextPackager, artifactService, gateService,
                executorRegistry, properties, objectMapper, path -> mockFreeDiskBytes);

        when(accessGuard.canWrite(5L, 11L)).thenReturn(true);
        when(runMapper.selectCount(any())).thenReturn(0L);
        when(executorRegistry.supports("sidecar")).thenReturn(false);
        when(executorRegistry.supports(LoopForgeExecutor.KIND)).thenReturn(true);
        when(executorRegistry.require(LoopForgeExecutor.KIND)).thenReturn(loopForgeExecutor);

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
        verify(gateService, times(1)).request(eq(run.getId()), anyLong(), eq(5L), any(), any());
        verify(loopForgeExecutor, never()).start(any(), any());

        // 模拟人工审批通过 plan_gate
        AiRunNode gateNode = capturedNodes.stream()
                .filter(n -> CodeTaskRunService.NODE_PLAN_GATE.equals(n.getNodeKey()))
                .findFirst().orElseThrow();
        gateNode.setStatus(NodeStatus.SUCCEEDED.name());

        when(runMapper.selectById(run.getId())).thenReturn(run);
        when(nodeMapper.selectList(any())).thenReturn(capturedNodes);
        when(invocationMapper.selectOne(any())).thenReturn(null);
        when(loopForgeExecutor.start(any(), any())).thenAnswer(inv -> {
            AgentExecutor.ExecSink sink = inv.getArgument(1);
            sink.onSession("lf-run-88");
            sink.onText("{\"branch\":\"ai/" + run.getRunNo()
                    + "\",\"mrUrl\":\"https://git.example.com/pr/88\","
                    + "\"commitSha\":\"deadbeef\",\"testSummary\":\"all 15 tests passed\"}");
            sink.onFinish(AgentExecutor.ExecOutcome.OK, "done");
            AgentExecutor.ExecHandle handle = mock(AgentExecutor.ExecHandle.class);
            when(handle.await(any(Duration.class))).thenReturn(AgentExecutor.ExecOutcome.OK);
            return handle;
        });

        AiRun resumed = service.resumeAfterGateApproved(run.getId());

        assertThat(resumed.getStatus()).isEqualTo(RunStatus.SUCCEEDED.name());
        ArgumentCaptor<AiArtifactService.ArtifactCreateRequest> artifactCaptor =
                ArgumentCaptor.forClass(AiArtifactService.ArtifactCreateRequest.class);
        verify(artifactService, times(2)).create(eq(5L), eq(11L), artifactCaptor.capture());
        AiArtifactService.ArtifactCreateRequest patchReq = artifactCaptor.getAllValues().get(1);
        assertThat(patchReq.kind()).isEqualTo(AiArtifactService.KIND_PATCH);
        assertThat(patchReq.mrUrl()).isEqualTo("https://git.example.com/pr/88");
        assertThat(patchReq.commitSha()).isEqualTo("deadbeef");
        assertThat(patchReq.testSummary()).isEqualTo("all 15 tests passed");
        assertThat(patchReq.branch()).startsWith("ai/");
    }

    @Test
    @DisplayName("宿主机可用磁盘低于 30 GiB 时触发熔断拒绝")
    void rejectsWhenFreeDiskBelowThreshold() {
        mockFreeDiskBytes = 12L * GIB;

        assertThatThrownBy(() -> service.checkExecutionGuardrails(null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("磁盘不足")
                .hasMessageContaining("12 GiB < 30 GiB");
    }

    @Test
    @DisplayName("已有 1 个 RUNNING 的 CODE_TASK 时触发并发拒绝")
    void rejectsWhenConcurrencyLimitReached() {
        when(runMapper.selectCount(any())).thenReturn(1L);

        assertThatThrownBy(() -> service.checkExecutionGuardrails(null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("已有云端编码任务正在执行");
    }

    @Test
    @DisplayName("重复触发命中 ai_invocation 幂等记录时不重复派发 LoopForge")
    void idempotentInvocationSkipsDuplicateDispatch() {
        AiRun run = new AiRun();
        run.setId(300L);
        run.setRunNo("CT-20261230-001");
        run.setKind(CodeTaskRunService.KIND_CODE_TASK);
        run.setProjectId(11L);
        run.setOwnerUserId(5L);
        run.setStatus(RunStatus.WAITING_HUMAN.name());

        ProjectGitRepo repo = enabledRepo(21L, 11L);
        when(gitRepoMapper.selectById(21L)).thenReturn(repo);
        when(runMapper.selectById(300L)).thenReturn(run);

        String meta = "{\"repoId\":21,\"title\":\"T\",\"goal\":\"G\",\"workBranch\":\"ai/CT-20261230-001\"}";
        AiRunNode n1 = node(1L, 300L, CodeTaskRunService.NODE_CONTEXT_PACK, 1, NodeStatus.SUCCEEDED, meta, "{\"factIds\":[1]}");
        AiRunNode n2 = node(2L, 300L, CodeTaskRunService.NODE_PLAN, 2, NodeStatus.SUCCEEDED, meta, "{\"planArtifactId\":0}");
        AiRunNode n3 = node(3L, 300L, CodeTaskRunService.NODE_PLAN_GATE, 3, NodeStatus.SUCCEEDED, meta, "{}");
        AiRunNode n4 = node(4L, 300L, CodeTaskRunService.NODE_CODE_EXEC, 4, NodeStatus.PENDING, meta, null);
        when(nodeMapper.selectList(any())).thenReturn(List.of(n1, n2, n3, n4));

        AiInvocation prev = new AiInvocation();
        prev.setId(901L);
        prev.setStatus("SUCCEEDED");
        prev.setResultJson("{\"mrUrl\":\"https://git.example.com/pr/1\"}");
        when(invocationMapper.selectOne(any())).thenReturn(prev);

        AiRun result = service.resumeAfterGateApproved(300L);

        assertThat(result.getStatus()).isEqualTo(RunStatus.SUCCEEDED.name());
        verify(loopForgeExecutor, never()).start(any(), any());
        verify(invocationMapper, never()).insert(any(AiInvocation.class));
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

    private static ProjectGitRepo enabledRepo(Long id, Long projectId) {
        ProjectGitRepo repo = new ProjectGitRepo();
        repo.setId(id);
        repo.setProjectId(projectId);
        repo.setName("superWork");
        repo.setRepoUrl("https://git.example.com/bu/superWork.git");
        repo.setDefaultBranch("master");
        repo.setAgent("loopforge");
        repo.setLoopforgeProjectId("lf-proj-1");
        repo.setLoopforgeRepositoryId("lf-repo-1");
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

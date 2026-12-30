package com.bu.management.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.bu.management.config.PiRunnerProperties;
import com.bu.management.entity.AiArtifact;
import com.bu.management.entity.AiDeliveryItem;
import com.bu.management.entity.AiInvocation;
import com.bu.management.entity.AiRun;
import com.bu.management.entity.AiRunNode;
import com.bu.management.entity.Project;
import com.bu.management.entity.ProjectFact;
import com.bu.management.entity.ProjectGitRepo;
import com.bu.management.entity.ProjectMember;
import com.bu.management.entity.User;
import com.bu.management.executor.AgentExecutor;
import com.bu.management.executor.ExecutorRegistry;
import com.bu.management.mapper.AiArtifactMapper;
import com.bu.management.mapper.AiDeliveryItemMapper;
import com.bu.management.mapper.AiGateMapper;
import com.bu.management.mapper.AiInvocationMapper;
import com.bu.management.mapper.AiRunMapper;
import com.bu.management.mapper.AiRunNodeMapper;
import com.bu.management.mapper.ProjectFactMapper;
import com.bu.management.mapper.ProjectGitRepoMapper;
import com.bu.management.mapper.ProjectMapper;
import com.bu.management.mapper.ProjectMemberMapper;
import com.bu.management.mapper.UserMapper;
import com.bu.management.orchestration.CodeTaskRunService;
import com.bu.management.orchestration.ProjectContextPackager;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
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
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * DeliveryWorkbenchService 全生命周期、权限、隐私事实拦截、乐观锁与 UNKNOWN 对账单测。
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class DeliveryWorkbenchServiceTest {

    private static final Long PROJECT_ID = 10L;
    private static final Long MEMBER_ID = 100L;
    private static final Long APPROVER_ID = 200L;
    private static final Long STRANGER_ID = 999L;
    private static final Long DISABLED_USER_ID = 300L;

    @Mock private AiDeliveryItemMapper deliveryMapper;
    @Mock private ProjectMapper projectMapper;
    @Mock private ProjectMemberMapper projectMemberMapper;
    @Mock private ProjectFactMapper factMapper;
    @Mock private ProjectGitRepoMapper gitRepoMapper;
    @Mock private UserMapper userMapper;
    @Mock private AiRunMapper runMapper;
    @Mock private AiRunNodeMapper runNodeMapper;
    @Mock private AiGateMapper gateMapper;
    @Mock private AiArtifactMapper artifactMapper;
    @Mock private AiInvocationMapper invocationMapper;
    @Mock private ProjectFactAccessGuard accessGuard;
    @Mock private ProjectFactPolicy factPolicy;
    @Mock private ProjectFactService factService;
    @Mock private ProjectMemberService projectMemberService;
    @Mock private ProjectContextPackager contextPackager;
    @Mock private AiArtifactService artifactService;
    @Mock private CodeTaskRunService codeTaskRunService;
    @Mock private SysRoleService sysRoleService;
    @Mock private ExecutorRegistry executorRegistry;
    @Mock private AgentExecutor sidecarExecutor;

    private PiRunnerProperties piRunnerProperties;
    private ObjectMapper objectMapper;
    private RecordingTransactionManager txManager;
    private TransactionTemplate transactionTemplate;
    private DeliveryWorkbenchService service;

    private final AtomicReference<AiDeliveryItem> storedItem = new AtomicReference<>();
    private final AtomicLong artifactSeq = new AtomicLong(500L);

    private static final String VALID_PLAN_JSON = "{"
            + "\"summary\":\"基于 [fact:11] 制定的导出方案摘要\","
            + "\"changes\":[{\"target\":\"ExportService\",\"action\":\"按客户口径生成 CSV\",\"reason\":\"对齐 [fact:11]\"}],"
            + "\"impacts\":[{\"area\":\"导出模块\",\"risk\":\"大文件内存压力\",\"rollback\":\"关闭导出入口\"}],"
            + "\"tests\":\"执行导出字段单测与空值边界测试\"}";

    private static final class RecordingTransactionManager implements PlatformTransactionManager {
        final AtomicBoolean active = new AtomicBoolean(false);
        final AtomicInteger commitCount = new AtomicInteger(0);
        final AtomicInteger rollbackCount = new AtomicInteger(0);

        @Override
        public TransactionStatus getTransaction(TransactionDefinition definition) {
            active.set(true);
            return new SimpleTransactionStatus();
        }

        @Override
        public void commit(TransactionStatus status) {
            active.set(false);
            commitCount.incrementAndGet();
        }

        @Override
        public void rollback(TransactionStatus status) {
            active.set(false);
            rollbackCount.incrementAndGet();
        }
    }

    @BeforeAll
    static void initTableInfo() {
        TableInfoHelper.initTableInfo(
                new MapperBuilderAssistant(new MybatisConfiguration(), ""), AiDeliveryItem.class);
    }

    @BeforeEach
    void setUp() {
        piRunnerProperties = new PiRunnerProperties();
        piRunnerProperties.setEnabled(false);
        objectMapper = new ObjectMapper();
        txManager = new RecordingTransactionManager();
        transactionTemplate = new TransactionTemplate(txManager);
        service = new DeliveryWorkbenchService(
                deliveryMapper, projectMapper, projectMemberMapper, factMapper, gitRepoMapper,
                userMapper, runMapper, runNodeMapper, gateMapper, artifactMapper, invocationMapper,
                accessGuard, factPolicy, factService, projectMemberService, contextPackager,
                artifactService, codeTaskRunService, piRunnerProperties, sysRoleService,
                executorRegistry, transactionTemplate, objectMapper);

        lenient().when(executorRegistry.supports("sidecar")).thenReturn(true);
        lenient().when(executorRegistry.require("sidecar")).thenReturn(sidecarExecutor);
        lenient().when(sidecarExecutor.start(any(), any())).thenAnswer(inv -> {
            AgentExecutor.ExecRequest req = inv.getArgument(0);
            AgentExecutor.ExecSink sink = inv.getArgument(1);
            String reply = req.systemPrompt() != null && req.systemPrompt().contains("JSON")
                    ? VALID_PLAN_JSON
                    : "已确认 [fact:11] 客户导出字段口径，建议补充空值与权限边界。";
            sink.onText(reply);
            sink.onFinish(AgentExecutor.ExecOutcome.OK, "ok");
            AgentExecutor.ExecHandle handle = mock(AgentExecutor.ExecHandle.class);
            lenient().when(handle.await(any(Duration.class))).thenReturn(AgentExecutor.ExecOutcome.OK);
            return handle;
        });

        Project project = new Project();
        project.setId(PROJECT_ID);
        project.setName("合拍项目");
        project.setManagerId(APPROVER_ID);
        lenient().when(projectMapper.selectById(PROJECT_ID)).thenReturn(project);
        lenient().when(gitRepoMapper.selectList(any())).thenReturn(List.of());
        lenient().when(projectMemberService.listByProject(PROJECT_ID)).thenReturn(List.of());
        lenient().when(factMapper.selectList(any())).thenReturn(List.of());
        lenient().when(invocationMapper.selectList(any())).thenReturn(List.of());

        User member = new User();
        member.setId(MEMBER_ID);
        member.setRealName("张研发");
        member.setStatus(1);
        User approver = new User();
        approver.setId(APPROVER_ID);
        approver.setRealName("李负责");
        approver.setStatus(1);
        User stranger = new User();
        stranger.setId(STRANGER_ID);
        stranger.setRealName("外部人员");
        stranger.setStatus(1);
        User disabledUser = new User();
        disabledUser.setId(DISABLED_USER_ID);
        disabledUser.setRealName("禁用账号");
        disabledUser.setStatus(0);
        lenient().when(userMapper.selectById(MEMBER_ID)).thenReturn(member);
        lenient().when(userMapper.selectById(APPROVER_ID)).thenReturn(approver);
        lenient().when(userMapper.selectById(STRANGER_ID)).thenReturn(stranger);
        lenient().when(userMapper.selectById(DISABLED_USER_ID)).thenReturn(disabledUser);

        lenient().when(accessGuard.canRead(MEMBER_ID, PROJECT_ID)).thenReturn(true);
        lenient().when(accessGuard.canWrite(MEMBER_ID, PROJECT_ID)).thenReturn(true);
        lenient().when(accessGuard.isProjectManager(MEMBER_ID, PROJECT_ID)).thenReturn(false);

        lenient().when(accessGuard.canRead(APPROVER_ID, PROJECT_ID)).thenReturn(true);
        lenient().when(accessGuard.canWrite(APPROVER_ID, PROJECT_ID)).thenReturn(true);
        lenient().when(accessGuard.isProjectManager(APPROVER_ID, PROJECT_ID)).thenReturn(true);

        lenient().when(accessGuard.canRead(STRANGER_ID, PROJECT_ID)).thenReturn(false);
        lenient().when(accessGuard.canWrite(STRANGER_ID, PROJECT_ID)).thenReturn(false);

        lenient().when(deliveryMapper.selectMaxId()).thenReturn(0L);
        lenient().when(deliveryMapper.insert(any(AiDeliveryItem.class))).thenAnswer(inv -> {
            AiDeliveryItem it = inv.getArgument(0);
            it.setId(1L);
            storedItem.set(it);
            return 1;
        });
        lenient().when(deliveryMapper.selectById(1L)).thenAnswer(inv -> storedItem.get());
        lenient().when(deliveryMapper.update(any(), any())).thenReturn(1);

        lenient().when(artifactService.create(any(), eq(PROJECT_ID), any())).thenAnswer(inv -> {
            AiArtifact art = new AiArtifact();
            art.setId(artifactSeq.incrementAndGet());
            art.setStatus(AiArtifactService.STATUS_DRAFT);
            return art;
        });
        lenient().when(artifactService.submit(any(), any())).thenAnswer(inv -> {
            AiArtifact art = new AiArtifact();
            art.setId(inv.getArgument(1));
            art.setStatus(AiArtifactService.STATUS_IN_REVIEW);
            return art;
        });
        lenient().when(contextPackager.pack(any(), eq(PROJECT_ID), any(), anyList()))
                .thenReturn(new ProjectContextPackager.ContextBundle("ctx", List.of(11L), 1, 0, "1 条共享事实"));
    }

    @Test
    @DisplayName("完整 7 阶段主链路：草稿无仓无事实 → 拦截无事实方案 → 澄清 → 方案 → 打回保留谱系 → 批准 → Checklist 校验 → 终验收回写")
    void fullSevenStageLifecycleAndWriteback() {
        ProjectFact sharedFact = new ProjectFact();
        sharedFact.setId(11L);
        sharedFact.setProjectId(PROJECT_ID);
        sharedFact.setSourceType(ProjectFactService.SOURCE_NOTE);
        sharedFact.setTitle("客户确认导出字段口径");
        sharedFact.setVisibility(ProjectFactService.VISIBILITY_PROJECT);
        when(factMapper.selectById(11L)).thenReturn(sharedFact);

        // 1. 建单（不强绑仓、不强求已有事实）
        DeliveryWorkbenchService.DeliveryDetailVO created = service.create(MEMBER_ID,
                new DeliveryWorkbenchService.CreateDeliveryRequest(
                        PROJECT_ID, "实现交付工作台导出", "支持按项目导出结论",
                        DeliveryWorkbenchService.TEMPLATE_DOC_PLAN, null, APPROVER_ID, List.of()));
        assertThat(created.itemNo()).isEqualTo("DEL-0001");
        assertThat(created.stage()).isEqualTo(DeliveryWorkbenchService.STAGE_DRAFT);
        assertThat(created.version()).isEqualTo(0);

        // 2. 无事实直接生成方案必须返回 400
        assertThatThrownBy(() -> service.generatePlan(MEMBER_ID, 1L,
                new DeliveryWorkbenchService.GeneratePlanRequest(0, null)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("PROJECT");

        // 3. 绑定共享事实与验收标准 Checklist
        DeliveryWorkbenchService.DeliverySpec specWithCriteria = new DeliveryWorkbenchService.DeliverySpec(
                "完成导出方案文档",
                List.of("导出接口字段定义"),
                List.of("不改旧需求表"),
                List.of(
                        new DeliveryWorkbenchService.SpecCriterion("c-1", "字段与客户口径一致", false),
                        new DeliveryWorkbenchService.SpecCriterion("c-2", "无私有事实泄露", false)),
                false);
        DeliveryWorkbenchService.DeliveryDetailVO patched = service.patch(MEMBER_ID, 1L,
                new DeliveryWorkbenchService.PatchDeliveryRequest(
                        0, null, null, null, null, null, null, null, List.of(11L), specWithCriteria));
        assertThat(patched.boundFactIds()).containsExactly(11L);
        assertThat(patched.version()).isEqualTo(1);

        // 4. 对话澄清自动进入 CLARIFYING
        DeliveryWorkbenchService.DeliveryDetailVO clarified = service.clarify(MEMBER_ID, 1L,
                new DeliveryWorkbenchService.ClarifyRequest(1, "请基于 fact 11 整理边界", List.of(11L)));
        assertThat(clarified.stage()).isEqualTo(DeliveryWorkbenchService.STAGE_CLARIFYING);
        assertThat(clarified.clarifyMessages()).hasSize(2);
        assertThat(clarified.version()).isEqualTo(2);

        // 5. 冻结规格并生成方案 v1，进入 WAITING_APPROVAL
        DeliveryWorkbenchService.DeliveryDetailVO plannedV1 = service.generatePlan(MEMBER_ID, 1L,
                new DeliveryWorkbenchService.GeneratePlanRequest(2, null));
        assertThat(plannedV1.stage()).isEqualTo(DeliveryWorkbenchService.STAGE_WAITING_APPROVAL);
        assertThat(plannedV1.spec().frozen()).isTrue();
        assertThat(plannedV1.planVersions()).hasSize(1);
        assertThat(plannedV1.version()).isEqualTo(3);

        // 6. 非审批人拍板被拒（403）
        assertThatThrownBy(() -> service.gate(MEMBER_ID, 1L,
                new DeliveryWorkbenchService.GateDecisionRequest(3, DeliveryWorkbenchService.GATE_APPROVE, "自审")))
                .isInstanceOf(DeliveryWorkbenchService.DeliveryForbiddenException.class);

        // 7. 审批人打回退回澄清，解冻规格并保留第 1 轮谱系
        DeliveryWorkbenchService.DeliveryDetailVO rejectedToClarify = service.gate(APPROVER_ID, 1L,
                new DeliveryWorkbenchService.GateDecisionRequest(
                        3, DeliveryWorkbenchService.GATE_REJECT_TO_CLARIFY, "请补充异常字段处理"));
        assertThat(rejectedToClarify.stage()).isEqualTo(DeliveryWorkbenchService.STAGE_CLARIFYING);
        assertThat(rejectedToClarify.spec().frozen()).isFalse();
        assertThat(rejectedToClarify.currentRound()).isEqualTo(2);
        assertThat(rejectedToClarify.rounds()).hasSize(2);
        assertThat(rejectedToClarify.version()).isEqualTo(4);

        // 8. 生成方案 v2，再批准执行（DOC_PLAN 生成结构化交付稿进入 IN_ACCEPTANCE）
        DeliveryWorkbenchService.DeliveryDetailVO plannedV2 = service.generatePlan(MEMBER_ID, 1L,
                new DeliveryWorkbenchService.GeneratePlanRequest(4, "补充空值处理"));
        assertThat(plannedV2.planVersions()).hasSize(2);
        assertThat(plannedV2.version()).isEqualTo(5);

        DeliveryWorkbenchService.DeliveryDetailVO approved = service.gate(APPROVER_ID, 1L,
                new DeliveryWorkbenchService.GateDecisionRequest(
                        5, DeliveryWorkbenchService.GATE_APPROVE, "方案清晰，同意执行"));
        assertThat(approved.stage()).isEqualTo(DeliveryWorkbenchService.STAGE_IN_ACCEPTANCE);
        assertThat(approved.docDelivery()).isNotNull();
        assertThat(approved.version()).isEqualTo(6);

        // 9. 未勾全验收 Checklist 拒绝终验收（400）
        assertThatThrownBy(() -> service.accept(MEMBER_ID, 1L,
                new DeliveryWorkbenchService.AcceptDeliveryRequest(
                        6, DeliveryWorkbenchService.ACCEPT_CONFIRM, null, false, null, null, "PROJECT")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("验收标准");

        // 10. 全部勾选 Checklist 后终验收并自动回写 project_fact
        DeliveryWorkbenchService.DeliverySpec checkedSpec = new DeliveryWorkbenchService.DeliverySpec(
                approved.spec().goal(),
                approved.spec().inScope(),
                approved.spec().outScope(),
                List.of(
                        new DeliveryWorkbenchService.SpecCriterion("c-1", "字段与客户口径一致", true),
                        new DeliveryWorkbenchService.SpecCriterion("c-2", "无私有事实泄露", true)),
                true);
        service.patch(MEMBER_ID, 1L, new DeliveryWorkbenchService.PatchDeliveryRequest(
                6, null, null, null, null, null, null, null, null, checkedSpec));

        ProjectFact written = new ProjectFact();
        written.setId(888L);
        when(factService.find(ProjectFactService.SOURCE_ARTIFACT, "delivery:DEL-0001")).thenReturn(written);

        DeliveryWorkbenchService.DeliveryDetailVO closed = service.accept(MEMBER_ID, 1L,
                new DeliveryWorkbenchService.AcceptDeliveryRequest(
                        7, DeliveryWorkbenchService.ACCEPT_CONFIRM, null, true,
                        "导出方案已定稿", "字段口径与异常处理已全部验收通过", "PROJECT"));

        assertThat(closed.stage()).isEqualTo(DeliveryWorkbenchService.STAGE_CLOSED);
        assertThat(closed.writtenFactId()).isEqualTo(888L);
        assertThat(closed.prMergedConfirmed()).isTrue();
        verify(factService).appendManual(
                eq(PROJECT_ID),
                eq(ProjectFactService.SOURCE_ARTIFACT),
                eq("delivery:DEL-0001"),
                eq(MEMBER_ID),
                any(LocalDateTime.class),
                eq("导出方案已定稿"),
                eq("字段口径与异常处理已全部验收通过"),
                eq("PROJECT"));
    }

    @Test
    @DisplayName("非项目成员建单与查看返回 403，绑定 OWNER/PRIVATE_COMPANY 事实返回 400")
    void blocksNonMemberAndPrivateFactBinding() {
        assertThatThrownBy(() -> service.create(STRANGER_ID,
                new DeliveryWorkbenchService.CreateDeliveryRequest(
                        PROJECT_ID, "越权建单", "", DeliveryWorkbenchService.TEMPLATE_BUGFIX, null, null, List.of())))
                .isInstanceOf(DeliveryWorkbenchService.DeliveryForbiddenException.class);

        ProjectFact ownerFact = new ProjectFact();
        ownerFact.setId(21L);
        ownerFact.setProjectId(PROJECT_ID);
        ownerFact.setVisibility(ProjectFactService.VISIBILITY_OWNER);
        when(factMapper.selectById(21L)).thenReturn(ownerFact);

        assertThatThrownBy(() -> service.create(MEMBER_ID,
                new DeliveryWorkbenchService.CreateDeliveryRequest(
                        PROJECT_ID, "绑定私有事实", "", DeliveryWorkbenchService.TEMPLATE_BUGFIX,
                        null, null, List.of(21L))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("PROJECT");

        ProjectFact companyFact = new ProjectFact();
        companyFact.setId(22L);
        companyFact.setProjectId(PROJECT_ID);
        companyFact.setVisibility(ProjectFactService.VISIBILITY_COMPANY);
        when(factMapper.selectById(22L)).thenReturn(companyFact);

        assertThatThrownBy(() -> service.create(MEMBER_ID,
                new DeliveryWorkbenchService.CreateDeliveryRequest(
                        PROJECT_ID, "绑定机密事实", "", DeliveryWorkbenchService.TEMPLATE_BUGFIX,
                        null, null, List.of(22L))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("PROJECT");
    }

    @Test
    @DisplayName("并发乐观锁版本不匹配返回 409，reconcile 遇 UNKNOWN 诚实暴露不盲目推进")
    void optimisticLockConflictAndHonestUnknownReconcile() {
        AiDeliveryItem item = new AiDeliveryItem();
        item.setId(1L);
        item.setItemNo("DEL-0001");
        item.setProjectId(PROJECT_ID);
        item.setTitle("沙箱编码任务");
        item.setTemplateCode(DeliveryWorkbenchService.TEMPLATE_CODE_BACKEND);
        item.setStage(DeliveryWorkbenchService.STAGE_EXECUTING);
        item.setOwnerUserId(MEMBER_ID);
        item.setCurrentRunId(77L);
        item.setVersion(3);
        storedItem.set(item);

        // 乐观锁冲突
        assertThatThrownBy(() -> service.patch(MEMBER_ID, 1L,
                new DeliveryWorkbenchService.PatchDeliveryRequest(
                        2, "过期版本修改", null, null, null, null, null, null, null, null)))
                .isInstanceOf(DeliveryWorkbenchService.DeliveryConflictException.class);

        // UNKNOWN 节点诚实暴露
        AiRun run = new AiRun();
        run.setId(77L);
        run.setRunNo("RUN-77");
        run.setStatus("RUNNING");
        AiRunNode unknownNode = new AiRunNode();
        unknownNode.setId(771L);
        unknownNode.setRunId(77L);
        unknownNode.setNodeKey("code_exec");
        unknownNode.setStatus("UNKNOWN");
        unknownNode.setErrorMessage("轮询超时，远端状态未知");
        when(runMapper.selectById(77L)).thenReturn(run);
        when(runNodeMapper.selectList(any())).thenReturn(List.of(unknownNode));
        when(gateMapper.selectList(any())).thenReturn(List.of());
        when(artifactMapper.selectList(any())).thenReturn(List.of());

        DeliveryWorkbenchService.ReconcileResultVO res = service.reconcile(MEMBER_ID, 1L);
        assertThat(res.hasUnknown()).isTrue();
        assertThat(res.advancedToAcceptance()).isFalse();
        assertThat(res.detail().stage()).isEqualTo(DeliveryWorkbenchService.STAGE_EXECUTING);
    }

    @Test
    @DisplayName("代码交付 gate(APPROVE) 走短事务 prepareApprovedCodeRun + 异步派发，且 reconcile 不误推 RUNNING/FAILED 含 PLAN 制品")
    void asyncCodeGateAndStrictReconcile() {
        piRunnerProperties.setEnabled(true);
        ProjectGitRepo repo = new ProjectGitRepo();
        repo.setId(55L);
        repo.setProjectId(PROJECT_ID);
        repo.setName("superWork");
        repo.setEnabled(1);
        when(gitRepoMapper.selectById(55L)).thenReturn(repo);

        ProjectFact sharedFact = new ProjectFact();
        sharedFact.setId(11L);
        sharedFact.setProjectId(PROJECT_ID);
        sharedFact.setVisibility(ProjectFactService.VISIBILITY_PROJECT);
        when(factMapper.selectById(11L)).thenReturn(sharedFact);

        AiArtifact planArt = new AiArtifact();
        planArt.setId(501L);
        planArt.setStatus(AiArtifactService.STATUS_IN_REVIEW);
        when(artifactMapper.selectById(501L)).thenReturn(planArt);

        service.create(MEMBER_ID, new DeliveryWorkbenchService.CreateDeliveryRequest(
                PROJECT_ID, "异步沙箱编码", "目标", DeliveryWorkbenchService.TEMPLATE_CODE_BACKEND,
                55L, APPROVER_ID, List.of(11L)));
        service.generatePlan(MEMBER_ID, 1L, new DeliveryWorkbenchService.GeneratePlanRequest(0, null));

        AiRun preparedRun = new AiRun();
        preparedRun.setId(900L);
        preparedRun.setRunNo("RUN-900");
        preparedRun.setStatus("RUNNING");
        when(codeTaskRunService.prepareApprovedCodeRun(eq(APPROVER_ID), any(), eq(501L), any()))
                .thenReturn(preparedRun);

        DeliveryWorkbenchService.DeliveryDetailVO executing = service.gate(APPROVER_ID, 1L,
                new DeliveryWorkbenchService.GateDecisionRequest(1, DeliveryWorkbenchService.GATE_APPROVE, "放行"));
        assertThat(executing.stage()).isEqualTo(DeliveryWorkbenchService.STAGE_EXECUTING);
        assertThat(executing.currentRunId()).isEqualTo(900L);
        assertThat(planArt.getStatus()).isEqualTo(AiArtifactService.STATUS_APPROVED);
        verify(codeTaskRunService).prepareApprovedCodeRun(eq(APPROVER_ID), any(), eq(501L), any());
        verify(codeTaskRunService).resumeAfterGateApprovedAsync(900L);
        verify(codeTaskRunService, never()).startCodeTask(any(), any());

        // RUNNING 且仅有 PLAN 制品时绝不误推进至 IN_ACCEPTANCE
        AiRunNode execNode = new AiRunNode();
        execNode.setId(901L);
        execNode.setRunId(900L);
        execNode.setNodeKey(CodeTaskRunService.NODE_CODE_EXEC);
        execNode.setStatus("RUNNING");
        AiArtifact planOnly = new AiArtifact();
        planOnly.setId(501L);
        planOnly.setKind(AiArtifactService.KIND_PLAN);
        planOnly.setBranch("ai/RUN-900");
        when(runMapper.selectById(900L)).thenReturn(preparedRun);
        when(runNodeMapper.selectList(any())).thenReturn(List.of(execNode));
        when(gateMapper.selectList(any())).thenReturn(List.of());
        when(artifactMapper.selectList(any())).thenReturn(List.of(planOnly));
        when(invocationMapper.selectList(any())).thenReturn(List.of());

        DeliveryWorkbenchService.ReconcileResultVO runningRes = service.reconcile(MEMBER_ID, 1L);
        assertThat(runningRes.advancedToAcceptance()).isFalse();
        assertThat(runningRes.detail().stage()).isEqualTo(DeliveryWorkbenchService.STAGE_EXECUTING);

        // ai_invocation（pi_runner_dispatch 与历史 loopforge_dispatch）处于 STARTED 时诚实暴露 hasUnknown=true
        AiInvocation startedInv = new AiInvocation();
        startedInv.setRunId(900L);
        startedInv.setToolName(CodeTaskRunService.TOOL_PI_RUNNER_DISPATCH);
        startedInv.setStatus("STARTED");
        when(invocationMapper.selectList(any())).thenReturn(List.of(startedInv));
        DeliveryWorkbenchService.ReconcileResultVO invUnknownRes = service.reconcile(MEMBER_ID, 1L);
        assertThat(invUnknownRes.hasUnknown()).isTrue();
        assertThat(invUnknownRes.advancedToAcceptance()).isFalse();

        AiInvocation legacyInv = new AiInvocation();
        legacyInv.setRunId(900L);
        legacyInv.setToolName(CodeTaskRunService.TOOL_LOOPFORGE_DISPATCH);
        legacyInv.setStatus("UNKNOWN");
        when(invocationMapper.selectList(any())).thenReturn(List.of(legacyInv));
        DeliveryWorkbenchService.ReconcileResultVO legacyUnknownRes = service.reconcile(MEMBER_ID, 1L);
        assertThat(legacyUnknownRes.hasUnknown()).isTrue();
        assertThat(legacyUnknownRes.advancedToAcceptance()).isFalse();
    }

    @Test
    @DisplayName("禁用账号 401、非成员审批人 400、受限 FILE_UPLOAD 事实 400、冻结规格防篡改与危险 URL 拦截")
    void guardsDisabledAccountApproverFileFactFrozenSpecAndMrUrl() {
        // 禁用账号被拒（401）
        assertThatThrownBy(() -> service.create(DISABLED_USER_ID,
                new DeliveryWorkbenchService.CreateDeliveryRequest(
                        PROJECT_ID, "禁用账号建单", "", DeliveryWorkbenchService.TEMPLATE_DOC_PLAN, null, null, List.of())))
                .isInstanceOf(DeliveryWorkbenchService.DeliveryUnauthorizedException.class);

        // 指定无写权限的外部人员为审批人被拒（400）
        assertThatThrownBy(() -> service.create(MEMBER_ID,
                new DeliveryWorkbenchService.CreateDeliveryRequest(
                        PROJECT_ID, "非法审批人", "", DeliveryWorkbenchService.TEMPLATE_DOC_PLAN,
                        null, STRANGER_ID, List.of())))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("审批人");

        // 关联受限/已删 ai_file 的 FILE_UPLOAD 事实被拦截（400）
        ProjectFact fileFact = new ProjectFact();
        fileFact.setId(33L);
        fileFact.setProjectId(PROJECT_ID);
        fileFact.setSourceType(ProjectFactService.SOURCE_FILE_UPLOAD);
        fileFact.setVisibility(ProjectFactService.VISIBILITY_PROJECT);
        when(factMapper.selectById(33L)).thenReturn(fileFact);
        when(factPolicy.visibleProjectShareableFiles(eq(PROJECT_ID), anyList())).thenReturn(List.of());
        assertThatThrownBy(() -> service.create(MEMBER_ID,
                new DeliveryWorkbenchService.CreateDeliveryRequest(
                        PROJECT_ID, "受限文件事实", "", DeliveryWorkbenchService.TEMPLATE_DOC_PLAN,
                        null, null, List.of(33L))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("受限");

        // 冻结规格后在 IN_ACCEPTANCE 禁止清空/删改 Checklist
        AiDeliveryItem inAccept = new AiDeliveryItem();
        inAccept.setId(1L);
        inAccept.setItemNo("DEL-0001");
        inAccept.setProjectId(PROJECT_ID);
        inAccept.setTitle("已冻结事项");
        inAccept.setTemplateCode(DeliveryWorkbenchService.TEMPLATE_DOC_PLAN);
        inAccept.setStage(DeliveryWorkbenchService.STAGE_IN_ACCEPTANCE);
        inAccept.setOwnerUserId(MEMBER_ID);
        inAccept.setVersion(5);
        inAccept.setSpecJson("{\"goal\":\"目标\",\"inScope\":[],\"outScope\":[],\"criteria\":[{\"id\":\"c-1\",\"text\":\"必检项\",\"checked\":false}],\"frozen\":true}");
        storedItem.set(inAccept);

        DeliveryWorkbenchService.DeliverySpec clearedSpec = new DeliveryWorkbenchService.DeliverySpec(
                "目标", List.of(), List.of(), List.of(), true);
        assertThatThrownBy(() -> service.patch(MEMBER_ID, 1L,
                new DeliveryWorkbenchService.PatchDeliveryRequest(
                        5, null, null, null, null, null, null, null, null, clearedSpec)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("增删验收标准");

        // 危险 URL 必须被 sanitizeHttpUrl 拒绝
        assertThat(DeliveryWorkbenchService.sanitizeHttpUrl("https:alert(1)")).isNull();
        assertThat(DeliveryWorkbenchService.sanitizeHttpUrl("javascript:alert(1)")).isNull();
        assertThat(DeliveryWorkbenchService.sanitizeHttpUrl("https://git.example.com/org/repo/pull/1"))
                .isEqualTo("https://git.example.com/org/repo/pull/1");
    }

    @Test
    @DisplayName("澄清与方案生成在事务外调用 sidecar，方案支持解析 Markdown fenced JSON 并提交 PLAN 制品")
    void clarifyAndGeneratePlanCallSidecarOutsideTransactionAndParseFencedJson() {
        ProjectFact sharedFact = new ProjectFact();
        sharedFact.setId(11L);
        sharedFact.setProjectId(PROJECT_ID);
        sharedFact.setTitle("客户导出字段口径");
        sharedFact.setVisibility(ProjectFactService.VISIBILITY_PROJECT);
        when(factMapper.selectById(11L)).thenReturn(sharedFact);

        service.create(MEMBER_ID, new DeliveryWorkbenchService.CreateDeliveryRequest(
                PROJECT_ID, "接通真实模型", "目标说明", DeliveryWorkbenchService.TEMPLATE_CODE_BACKEND,
                null, APPROVER_ID, List.of(11L)));

        AtomicBoolean txActiveDuringClarify = new AtomicBoolean(true);
        doAnswer(inv -> {
            txActiveDuringClarify.set(txManager.active.get());
            AgentExecutor.ExecSink sink = inv.getArgument(1);
            sink.onText("### 已确认信息\n- [fact:11] 字段口径已确认\n### 待补充问题\n- 是否支持异步下载？");
            sink.onFinish(AgentExecutor.ExecOutcome.OK, "ok");
            AgentExecutor.ExecHandle h = mock(AgentExecutor.ExecHandle.class);
            when(h.await(any(Duration.class))).thenReturn(AgentExecutor.ExecOutcome.OK);
            return h;
        }).when(sidecarExecutor).start(any(), any());

        int commitsBeforeClarify = txManager.commitCount.get();
        DeliveryWorkbenchService.DeliveryDetailVO clarified = service.clarify(MEMBER_ID, 1L,
                new DeliveryWorkbenchService.ClarifyRequest(0, "帮我整理待确认边界", List.of(11L)));
        assertThat(txActiveDuringClarify.get()).isFalse();
        assertThat(txManager.commitCount.get()).isEqualTo(commitsBeforeClarify + 1);
        assertThat(clarified.clarifyMessages().get(1).content()).contains("是否支持异步下载");

        AtomicBoolean txActiveDuringPlan = new AtomicBoolean(true);
        String fencedJson = "```json\n" + VALID_PLAN_JSON + "\n```";
        doAnswer(inv -> {
            txActiveDuringPlan.set(txManager.active.get());
            AgentExecutor.ExecSink sink = inv.getArgument(1);
            sink.onText(fencedJson);
            sink.onFinish(AgentExecutor.ExecOutcome.OK, "ok");
            AgentExecutor.ExecHandle h = mock(AgentExecutor.ExecHandle.class);
            when(h.await(any(Duration.class))).thenReturn(AgentExecutor.ExecOutcome.OK);
            return h;
        }).when(sidecarExecutor).start(any(), any());

        int commitsBeforePlan = txManager.commitCount.get();
        DeliveryWorkbenchService.DeliveryDetailVO planned = service.generatePlan(MEMBER_ID, 1L,
                new DeliveryWorkbenchService.GeneratePlanRequest(1, "补齐回退策略"));
        assertThat(txActiveDuringPlan.get()).isFalse();
        assertThat(txManager.commitCount.get()).isEqualTo(commitsBeforePlan + 1);
        assertThat(planned.stage()).isEqualTo(DeliveryWorkbenchService.STAGE_WAITING_APPROVAL);
        assertThat(planned.planVersions()).hasSize(1);
        DeliveryWorkbenchService.PlanVersion plan = planned.planVersions().get(0);
        assertThat(plan.summary()).contains("[fact:11]");
        assertThat(plan.changes()).hasSize(1);
        assertThat(plan.changes().get(0).target()).isEqualTo("ExportService");
        assertThat(plan.impacts()).hasSize(1);
        assertThat(plan.tests()).contains("空值边界测试");
        assertThat(plan.artifactId()).isNotNull();
        verify(artifactService).submit(MEMBER_ID, plan.artifactId());
    }

    @Test
    @DisplayName("sidecar 不可用/超时/非法 JSON/空 changes 时明确抛错且不落假消息或假制品")
    void sidecarErrorsAndInvalidJsonFailWithoutPersistingFakeData() throws Exception {
        ProjectFact sharedFact = new ProjectFact();
        sharedFact.setId(11L);
        sharedFact.setProjectId(PROJECT_ID);
        sharedFact.setTitle("共享事实");
        sharedFact.setVisibility(ProjectFactService.VISIBILITY_PROJECT);
        when(factMapper.selectById(11L)).thenReturn(sharedFact);

        service.create(MEMBER_ID, new DeliveryWorkbenchService.CreateDeliveryRequest(
                PROJECT_ID, "异常路径校验", "目标", DeliveryWorkbenchService.TEMPLATE_DOC_PLAN,
                null, APPROVER_ID, List.of(11L)));

        // 1) sidecar 未注册
        when(executorRegistry.supports("sidecar")).thenReturn(false);
        assertThatThrownBy(() -> service.clarify(MEMBER_ID, 1L,
                new DeliveryWorkbenchService.ClarifyRequest(0, "澄清", List.of(11L))))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("sidecar");
        verify(deliveryMapper, never()).update(any(), any());

        // 2) sidecar 超时（UNKNOWN）取消句柄
        when(executorRegistry.supports("sidecar")).thenReturn(true);
        AgentExecutor.ExecHandle timeoutHandle = mock(AgentExecutor.ExecHandle.class);
        when(timeoutHandle.await(any(Duration.class))).thenReturn(AgentExecutor.ExecOutcome.UNKNOWN);
        doReturn(timeoutHandle).when(sidecarExecutor).start(any(), any());
        assertThatThrownBy(() -> service.clarify(MEMBER_ID, 1L,
                new DeliveryWorkbenchService.ClarifyRequest(0, "澄清", List.of(11L))))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("不可用或超时");
        verify(timeoutHandle).cancel();
        verify(deliveryMapper, never()).update(any(), any());

        // 3) 非法 JSON
        doAnswer(inv -> {
            AgentExecutor.ExecSink sink = inv.getArgument(1);
            sink.onText("这不是合法 JSON");
            sink.onFinish(AgentExecutor.ExecOutcome.OK, "ok");
            AgentExecutor.ExecHandle h = mock(AgentExecutor.ExecHandle.class);
            when(h.await(any(Duration.class))).thenReturn(AgentExecutor.ExecOutcome.OK);
            return h;
        }).when(sidecarExecutor).start(any(), any());
        assertThatThrownBy(() -> service.generatePlan(MEMBER_ID, 1L,
                new DeliveryWorkbenchService.GeneratePlanRequest(0, null)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("非法 JSON");
        verify(artifactService, never()).create(any(), any(), any());
        verify(deliveryMapper, never()).update(any(), any());

        // 4) changes 为空数组
        doAnswer(inv -> {
            AgentExecutor.ExecSink sink = inv.getArgument(1);
            sink.onText("{\"summary\":\"摘要\",\"changes\":[],\"impacts\":[],\"tests\":\"单测\"}");
            sink.onFinish(AgentExecutor.ExecOutcome.OK, "ok");
            AgentExecutor.ExecHandle h = mock(AgentExecutor.ExecHandle.class);
            when(h.await(any(Duration.class))).thenReturn(AgentExecutor.ExecOutcome.OK);
            return h;
        }).when(sidecarExecutor).start(any(), any());
        assertThatThrownBy(() -> service.generatePlan(MEMBER_ID, 1L,
                new DeliveryWorkbenchService.GeneratePlanRequest(0, null)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("changes");
        verify(artifactService, never()).create(any(), any(), any());
        verify(deliveryMapper, never()).update(any(), any());
    }

    @Test
    @DisplayName("代码交付自审防线：多人项目禁止发起人自审，单人项目及 DOC_PLAN 保持允许")
    void codeDeliverySelfApprovalBlockedOnlyInMultiActiveMemberProjects() {
        ProjectFact sharedFact = new ProjectFact();
        sharedFact.setId(11L);
        sharedFact.setProjectId(PROJECT_ID);
        sharedFact.setVisibility(ProjectFactService.VISIBILITY_PROJECT);
        when(factMapper.selectById(11L)).thenReturn(sharedFact);

        // 发起人为 MEMBER_ID，且拥有项目经理权限以隔离测试「禁止自审」防线
        when(accessGuard.isProjectManager(MEMBER_ID, PROJECT_ID)).thenReturn(true);

        service.create(MEMBER_ID, new DeliveryWorkbenchService.CreateDeliveryRequest(
                PROJECT_ID, "代码交付防自审", "目标", DeliveryWorkbenchService.TEMPLATE_CODE_BACKEND,
                null, MEMBER_ID, List.of(11L)));
        service.generatePlan(MEMBER_ID, 1L, new DeliveryWorkbenchService.GeneratePlanRequest(0, null));

        // 1) 多人项目（2 个启用成员）：禁止发起人自审
        ProjectMember m1 = new ProjectMember();
        m1.setProjectId(PROJECT_ID);
        m1.setUserId(MEMBER_ID);
        ProjectMember m2 = new ProjectMember();
        m2.setProjectId(PROJECT_ID);
        m2.setUserId(APPROVER_ID);
        when(projectMemberMapper.selectList(any())).thenReturn(List.of(m1, m2));

        assertThat(service.getDetail(MEMBER_ID, 1L).capabilities().canApprove()).isFalse();
        assertThatThrownBy(() -> service.gate(MEMBER_ID, 1L,
                new DeliveryWorkbenchService.GateDecisionRequest(1, DeliveryWorkbenchService.GATE_APPROVE, "自审")))
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("代码交付方案禁止发起人自审");

        // 2) 多人记录但另 1 人已禁用（仅 1 个启用成员）：允许，避免死锁
        ProjectMember mDisabled = new ProjectMember();
        mDisabled.setProjectId(PROJECT_ID);
        mDisabled.setUserId(DISABLED_USER_ID);
        when(projectMemberMapper.selectList(any())).thenReturn(List.of(m1, mDisabled));
        assertThat(service.getDetail(MEMBER_ID, 1L).capabilities().canApprove()).isTrue();

        // 3) 单人项目（仅 1 个启用成员）：允许自审
        when(projectMemberMapper.selectList(any())).thenReturn(List.of(m1));
        assertThat(service.getDetail(MEMBER_ID, 1L).capabilities().canApprove()).isTrue();
        DeliveryWorkbenchService.DeliveryDetailVO approved = service.gate(MEMBER_ID, 1L,
                new DeliveryWorkbenchService.GateDecisionRequest(1, DeliveryWorkbenchService.GATE_APPROVE, "单人项目放行"));
        assertThat(approved.stage()).isEqualTo(DeliveryWorkbenchService.STAGE_IN_ACCEPTANCE);

        // 4) DOC_PLAN 在多人项目仍保持原规则（允许）
        when(projectMemberMapper.selectList(any())).thenReturn(List.of(m1, m2));
        storedItem.get().setTemplateCode(DeliveryWorkbenchService.TEMPLATE_DOC_PLAN);
        storedItem.get().setStage(DeliveryWorkbenchService.STAGE_WAITING_APPROVAL);
        assertThat(service.getDetail(MEMBER_ID, 1L).capabilities().canApprove()).isTrue();
    }

    @Test
    @DisplayName("updatePlan 行内微调复用 formatPlanMarkdown，完整保留 changes、impacts 与来源事实锚点")
    void updatePlanPreservesChangesImpactsAndFactAnchorsInArtifact() {
        ProjectFact sharedFact = new ProjectFact();
        sharedFact.setId(11L);
        sharedFact.setProjectId(PROJECT_ID);
        sharedFact.setTitle("客户导出字段口径");
        sharedFact.setVisibility(ProjectFactService.VISIBILITY_PROJECT);
        when(factMapper.selectById(11L)).thenReturn(sharedFact);

        AiArtifact planArt = new AiArtifact();
        planArt.setId(501L);
        planArt.setStatus(AiArtifactService.STATUS_IN_REVIEW);
        when(artifactMapper.selectById(501L)).thenReturn(planArt);

        service.create(MEMBER_ID, new DeliveryWorkbenchService.CreateDeliveryRequest(
                PROJECT_ID, "微调保留方案明细", "目标", DeliveryWorkbenchService.TEMPLATE_DOC_PLAN,
                null, APPROVER_ID, List.of(11L)));
        DeliveryWorkbenchService.DeliveryDetailVO planned = service.generatePlan(MEMBER_ID, 1L,
                new DeliveryWorkbenchService.GeneratePlanRequest(0, null));
        assertThat(planned.version()).isEqualTo(1);

        // 仅微调摘要与验证计划（changes/impacts 传 null），原有 changes/impacts/facts 必须完整保留
        service.updatePlan(MEMBER_ID, 1L, new DeliveryWorkbenchService.UpdatePlanRequest(
                1, "微调后的摘要", null, null, "补充回归测试"));

        assertThat(planArt.getContent())
                .contains("# DEL-0001 实施方案 v1")
                .contains("微调后的摘要")
                .contains("## 实施清单")
                .contains("ExportService")
                .contains("按客户口径生成 CSV")
                .contains("## 影响面与回退")
                .contains("大文件内存压力")
                .contains("关闭导出入口")
                .contains("## 验证计划")
                .contains("补充回归测试")
                .contains("## 来源事实锚点")
                .contains("[fact:11] 客户导出字段口径");

        // 显式更新 changes/impacts，且关联事实被删（selectById 返回 null）时仍不抛错并保留锚点 ID
        doReturn(null).when(factMapper).selectById(11L);
        service.updatePlan(MEMBER_ID, 1L, new DeliveryWorkbenchService.UpdatePlanRequest(
                2,
                null,
                List.of(new DeliveryWorkbenchService.PlanChangeItem("CsvWriter", "流式写入", "降内存")),
                List.of(new DeliveryWorkbenchService.PlanImpactItem("导出接口", "响应头变化", "切回旧实现")),
                null));

        assertThat(planArt.getContent())
                .contains("微调后的摘要")
                .contains("CsvWriter")
                .contains("流式写入")
                .contains("导出接口")
                .contains("切回旧实现")
                .contains("补充回归测试")
                .contains("[fact:11]");
    }
}

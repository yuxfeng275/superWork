package com.bu.management.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.bu.management.capability.CapabilityDescriptor;
import com.bu.management.capability.CapabilityGateway;
import com.bu.management.capability.CapabilityHandler;
import com.bu.management.capability.CapabilityKind;
import com.bu.management.capability.CapabilityRegistry;
import com.bu.management.capability.CapabilityResult;
import com.bu.management.capability.CapabilityRisk;
import com.bu.management.constant.PositionRoles;
import com.bu.management.entity.AiInvocation;
import com.bu.management.entity.AiRun;
import com.bu.management.entity.AiRunNode;
import com.bu.management.entity.Project;
import com.bu.management.entity.SysRole;
import com.bu.management.entity.User;
import com.bu.management.mapper.AiCapabilityCallMapper;
import com.bu.management.mapper.AiRunMapper;
import com.bu.management.mapper.AiRunNodeMapper;
import com.bu.management.mapper.IssueMapper;
import com.bu.management.mapper.ProjectMapper;
import com.bu.management.mapper.RequirementMapper;
import com.bu.management.mapper.TaskMapper;
import com.bu.management.mapper.UserMapper;
import com.bu.management.mapper.WorkLogMapper;
import com.bu.management.orchestration.AiInvocationService;
import com.bu.management.orchestration.NightBriefDateStore;
import com.bu.management.orchestration.NightRunTargetValidator;
import com.bu.management.orchestration.AiGateService;
import com.bu.management.orchestration.NightToolGuard;
import com.bu.management.vo.AiAgentToolResult;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.mock.env.MockEnvironment;

/** 夜间批写边界：服务端 OrchestrationRef + 身份 + 节点 + 项目 + 网关 Jev 双条件。 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class NightWriteBoundaryTest {

    private static final String RUN_ID = "synthetic-agent-run";
    private static final long AI_RUN_ID = 10L;
    private static final long NODE_ID = 20L;
    private static final long OWNER = 5L;
    private static final long PROJECT = 11L;
    private static final int ATTEMPT = 1;

    @Mock private TaskMapper taskMapper;
    @Mock private RequirementMapper requirementMapper;
    @Mock private WorkLogMapper workLogMapper;
    @Mock private IssueMapper issueMapper;
    @Mock private ConnectorToolService connectorToolService;
    @Mock private GenericConnectorToolService genericConnectorToolService;
    @Mock private EmailActionToolService emailActionToolService;
    @Mock private WeComCliToolService weComCliToolService;
    @Mock private WeeklyReportService weeklyReportService;
    @Mock private JevDecisionService jevDecisionService;
    @Mock private ProjectFactService projectFactService;
    @Mock private ProjectBriefService projectBriefService;
    @Mock private AiArtifactService aiArtifactService;
    @Mock private ProjectFactAccessGuard projectFactAccessGuard;
    @Mock private OpportunityFollowUpService opportunityFollowUpService;
    @Mock private AiInvocationService invocationService;
    @Mock private CapabilityRegistry capabilityRegistry;
    @Mock private AiCapabilityCallMapper callMapper;
    @Mock private AiRunMapper runMapper;
    @Mock private AiRunNodeMapper nodeMapper;
    @Mock private ProjectMapper projectMapper;
    @Mock private UserMapper userMapper;
    @Mock private SysRoleService sysRoleService;
    @Mock private DataPermissionService dataPermissionService;
    @Mock private NightBriefDateStore nightBriefDateStore;
    @Mock private AiGateService gateService;

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final AtomicInteger handlerCalls = new AtomicInteger();
    private NightRunTargetValidator targetValidator;
    private NightToolGuard guard;
    private CapabilityGateway gateway;
    private AiAgentToolService service;
    private AiRun run;
    private AiRunNode node;
    private User owner;

    @BeforeEach
    void setUp() {
        targetValidator = new NightRunTargetValidator(projectMapper, userMapper,
                sysRoleService, dataPermissionService);
        guard = new NightToolGuard(runMapper, nodeMapper, targetValidator,
                nightBriefDateStore, gateService);
        gateway = new CapabilityGateway(capabilityRegistry, jevDecisionService, guard, callMapper,
                new MockEnvironment(), "");
        service = new AiAgentToolService(taskMapper, requirementMapper, workLogMapper, issueMapper,
                objectMapper, connectorToolService, genericConnectorToolService,
                emailActionToolService, weComCliToolService, weeklyReportService,
                jevDecisionService, projectFactService, projectBriefService, aiArtifactService,
                projectFactAccessGuard, opportunityFollowUpService, invocationService, gateway,
                capabilityRegistry, guard);

        run = new AiRun();
        run.setId(AI_RUN_ID);
        run.setKind("NIGHT_BATCH");
        run.setStatus("RUNNING");
        run.setProjectId(PROJECT);
        run.setOwnerUserId(OWNER);
        run.setBizDate(LocalDate.of(2026, 12, 1));
        run.setEpoch(1);
        run.setLeaseExpiresAt(LocalDateTime.now().plusMinutes(30));
        node = new AiRunNode();
        node.setId(NODE_ID);
        node.setRunId(AI_RUN_ID);
        node.setNodeKey("draft");
        node.setStatus("RUNNING");
        node.setAttempt(ATTEMPT);
        node.setEpoch(1);
        owner = user(OWNER, PositionRoles.FULL_STACK_ENGINEER, 1);
        Project project = new Project();
        project.setId(PROJECT);
        project.setManagerId(3L);

        when(runMapper.selectById(AI_RUN_ID)).thenReturn(run);
        when(nodeMapper.selectById(NODE_ID)).thenReturn(node);
        when(projectMapper.selectById(PROJECT)).thenReturn(project);
        when(userMapper.selectById(OWNER)).thenReturn(owner);
        when(sysRoleService.getRolesByUserId(OWNER))
                .thenReturn(List.of(role(PositionRoles.FULL_STACK_ENGINEER)));
        when(dataPermissionService.isProjectMember(OWNER, PROJECT)).thenReturn(true);
        when(nightBriefDateStore.require(AI_RUN_ID)).thenReturn(LocalDate.of(2026, 12, 2));
        when(gateService.approvedRetrySnapshot(anyLong(), anyLong(), anyInt(), anyInt()))
                .thenReturn(new AiGateService.RetrySnapshot("none", null, null));
        when(invocationService.begin(any())).thenReturn(new AiInvocationService.BeginResult(
                invocation(1L), false, false));
        when(invocationService.succeed(anyLong(), anyString())).thenReturn(invocation(1L));
        when(invocationService.fail(anyLong(), anyString(), anyString())).thenReturn(invocation(1L));
        when(jevDecisionService.gateWrite(anyString(), any(), anyString()))
                .thenReturn(new JevDecisionService.WriteGate(true, true, "execute", "放行"));
        when(jevDecisionService.gateNightWrite(anyString(), anyString(), anyString()))
                .thenReturn(new JevDecisionService.WriteGate(true, true, "execute", "放行"));
        when(jevDecisionService.isWriteTool(anyString())).thenAnswer(inv -> Set.of(
                "save_artifact", "save_daily_brief", "weekly_report_input",
                "save_opportunity_followup").contains(inv.getArgument(0)));
    }

    @Test
    @DisplayName("合法 draft 节点：save_artifact 一次 ready+allow，进入 handler 一次")
    void draftArtifactRunsOnceWithMinimalGateContext() {
        registerNightRun();
        stubWrite("save_artifact");
        String args = "{\"projectId\":11,\"title\":\"t\",\"kind\":\"PLAN\","
                + "\"content\":\"SYNTHETIC_BRAND_BODY\",\"evidence\":\"[1]\"}";

        AiAgentToolResult result = service.execute(RUN_ID, "save_artifact", args);

        assertThat(result.isError()).isFalse();
        assertThat(handlerCalls).hasValue(1);
        verify(jevDecisionService, times(1))
                .gateNightWrite("NIGHT_BATCH", "draft", "save_artifact");
        verify(jevDecisionService, never()).gateWrite(anyString(), any(), anyString());
    }

    @Test
    @DisplayName("合法 brief 节点：save_daily_brief 一次 ready+allow，进入 handler 一次")
    void briefDailyBriefRunsOnce() {
        node.setNodeKey("brief");
        registerNightRun();
        stubWrite("save_daily_brief");

        AiAgentToolResult result = service.execute(RUN_ID, "save_daily_brief",
                "{\"projectId\":11,\"briefDate\":\"2026-12-02\",\"content\":\"SYNTHETIC_BRIEF\"}");

        assertThat(result.isError()).isFalse();
        assertThat(handlerCalls).hasValue(1);
        verify(jevDecisionService, times(1))
                .gateNightWrite("NIGHT_BATCH", "brief", "save_daily_brief");
        verify(jevDecisionService, never()).gateWrite(anyString(), any(), anyString());
        verify(nightBriefDateStore, org.mockito.Mockito.atLeastOnce()).require(AI_RUN_ID);
    }

    @Test
    @DisplayName("project_facts 只允许本 run 项目，跨项目零调用")
    void projectFactsIsScopedToRunProject() {
        registerNightRun();
        stubRead("project_facts");

        AiAgentToolResult ok = service.execute(RUN_ID, "project_facts", "{\"projectId\":11}");
        AiAgentToolResult denied = service.execute(RUN_ID, "project_facts", "{\"projectId\":12}");

        assertThat(ok.isError()).isFalse();
        assertThat(denied.isError()).isTrue();
        assertThat(denied.content()).contains("跨项目");
        assertThat(handlerCalls).hasValue(1);
        verify(capabilityRegistry, times(1)).lookup("project_facts");
    }

    @Test
    @DisplayName("错节点写、错项目写和其他写工具零 handler")
    void wrongNodeOrProjectOrWriteToolIsDenied() {
        registerNightRun();
        stubWrite("save_artifact");
        stubWrite("save_daily_brief");
        node.setNodeKey("brief");
        AiAgentToolResult wrongNode = service.execute(RUN_ID, "save_artifact",
                "{\"projectId\":11,\"title\":\"t\",\"kind\":\"PLAN\",\"content\":\"x\",\"evidence\":\"[1]\"}");
        node.setNodeKey("draft");
        AiAgentToolResult wrongBriefNode = service.execute(RUN_ID, "save_daily_brief",
                "{\"projectId\":11,\"briefDate\":\"2026-12-02\",\"content\":\"x\"}");
        AiAgentToolResult wrongProject = service.execute(RUN_ID, "save_artifact",
                "{\"projectId\":12,\"title\":\"t\",\"kind\":\"PLAN\",\"content\":\"x\",\"evidence\":\"[1]\"}");
        AiAgentToolResult otherWrite = service.execute(RUN_ID, "save_opportunity_followup",
                "{\"opportunityId\":1,\"content\":\"x\"}");
        AiAgentToolResult legacyRead = service.execute(RUN_ID, "pending_delivery",
                "{\"month\":\"2026-11\"}");

        assertThat(wrongNode.isError()).isTrue();
        assertThat(wrongNode.content()).contains("写操作");
        assertThat(wrongBriefNode.isError()).isTrue();
        assertThat(wrongBriefNode.content()).contains("写操作");
        assertThat(wrongProject.isError()).isTrue();
        assertThat(wrongProject.content()).contains("跨项目");
        assertThat(otherWrite.isError()).isTrue();
        assertThat(otherWrite.content()).contains("不允许该工具");
        assertThat(legacyRead.isError()).isTrue();
        assertThat(legacyRead.content()).contains("不允许该工具");
        assertThat(handlerCalls).hasValue(0);
        verify(capabilityRegistry, never()).lookup(anyString());
        verify(jevDecisionService, never()).gateWrite(anyString(), anyString(), anyString());
    }

    @Test
    @DisplayName("失效 run/node/attempt/当前身份/项目归属都在 handler 前拒绝")
    void invalidServerContextNeverInvokesHandler() {
        registerNightRun();
        stubWrite("save_artifact");
        String args = "{\"projectId\":11,\"title\":\"t\",\"kind\":\"PLAN\",\"content\":\"x\",\"evidence\":\"[1]\"}";

        run.setStatus("SUCCEEDED");
        assertThat(service.execute(RUN_ID, "save_artifact", args).content()).contains("夜间批调用已拒绝");
        run.setStatus("RUNNING");
        run.setOwnerUserId(999L);
        assertThat(service.execute(RUN_ID, "save_artifact", args).isError()).isTrue();
        run.setOwnerUserId(OWNER);
        run.setLeaseExpiresAt(null);
        assertThat(service.execute(RUN_ID, "save_artifact", args).isError()).isTrue();
        run.setLeaseExpiresAt(LocalDateTime.now().minusSeconds(1));
        assertThat(service.execute(RUN_ID, "save_artifact", args).isError()).isTrue();
        run.setLeaseExpiresAt(LocalDateTime.now().plusMinutes(30));
        node.setAttempt(2);
        assertThat(service.execute(RUN_ID, "save_artifact", args).isError()).isTrue();
        node.setAttempt(ATTEMPT);
        node.setStatus("SUCCEEDED");
        assertThat(service.execute(RUN_ID, "save_artifact", args).isError()).isTrue();
        node.setStatus("RUNNING");
        owner.setStatus(0);
        assertThat(service.execute(RUN_ID, "save_artifact", args).isError()).isTrue();
        owner.setStatus(1);
        when(sysRoleService.getRolesByUserId(OWNER))
                .thenReturn(List.of(role(PositionRoles.DIRECTOR)));
        assertThat(service.execute(RUN_ID, "save_artifact", args).isError()).isTrue();
        when(sysRoleService.getRolesByUserId(OWNER))
                .thenReturn(List.of(role(PositionRoles.FULL_STACK_ENGINEER)));
        when(dataPermissionService.isProjectMember(OWNER, PROJECT)).thenReturn(false);
        assertThat(service.execute(RUN_ID, "save_artifact", args).isError()).isTrue();

        assertThat(handlerCalls).hasValue(0);
        verifyNoInteractions(invocationService);
        verify(capabilityRegistry, never()).lookup("save_artifact");
    }

    @Test
    @DisplayName("夜间 run 缺业务日：工具入口直接拒绝，零 Jev、零能力、零 handler")
    void missingBizDateFailsClosedBeforeJevAndCapability() {
        registerNightRun();
        stubWrite("save_daily_brief");
        node.setNodeKey("brief");
        run.setBizDate(null);

        AiAgentToolResult result = service.execute(RUN_ID, "save_daily_brief",
                "{\"projectId\":11,\"briefDate\":\"2026-12-02\",\"content\":\"x\"}");

        assertThat(result.isError()).isTrue();
        assertThat(result.content()).contains("夜间批调用已拒绝");
        assertThat(handlerCalls).hasValue(0);
        verify(jevDecisionService, never())
                .gateNightWrite(anyString(), anyString(), anyString());
        verify(capabilityRegistry, never()).lookup(anyString());
    }

    @Test
    @DisplayName("业务日已存在但晨报日期未核准：guard 纯读失败，零 Jev/零能力/零写")
    void missingApprovedBriefDateFailsClosed() {
        registerNightRun();
        stubWrite("save_daily_brief");
        node.setNodeKey("brief");
        when(nightBriefDateStore.require(AI_RUN_ID))
                .thenThrow(new IllegalStateException("夜间晨报日期未核准"));

        AiAgentToolResult result = service.execute(RUN_ID, "save_daily_brief",
                "{\"projectId\":11,\"briefDate\":\"2026-12-02\",\"content\":\"x\"}");

        assertThat(result.isError()).isTrue();
        assertThat(result.content()).contains("夜间批调用已拒绝");
        assertThat(handlerCalls).hasValue(0);
        verify(nightBriefDateStore).require(AI_RUN_ID);
        verify(jevDecisionService, never())
                .gateNightWrite(anyString(), anyString(), anyString());
        verify(capabilityRegistry, never()).lookup(anyString());
    }

    @Test
    @DisplayName("Jev 放行后租约失效：网关终验拒绝，零 handler")
    void contextExpiryAfterJevAllowPreventsHandler() {
        registerNightRun();
        stubWrite("save_artifact");
        when(jevDecisionService.gateNightWrite(anyString(), anyString(), anyString()))
                .thenAnswer(inv -> {
                    run.setLeaseExpiresAt(LocalDateTime.now().minusSeconds(1));
                    return new JevDecisionService.WriteGate(true, true, "execute", "放行");
                });

        AiAgentToolResult result = service.execute(RUN_ID, "save_artifact",
                "{\"projectId\":11,\"title\":\"t\",\"kind\":\"PLAN\","
                        + "\"content\":\"x\",\"evidence\":\"[1]\"}");

        assertThat(result.isError()).isTrue();
        assertThat(result.content()).contains("夜间批调用已拒绝");
        assertThat(handlerCalls).hasValue(0);
        verify(jevDecisionService, times(1))
                .gateNightWrite("NIGHT_BATCH", "draft", "save_artifact");
    }

    @Test
    @DisplayName("Jev 放行后终验异常：稳定失败且零 handler")
    void contextRecheckExceptionAfterJevAllowPreventsHandler() {
        registerNightRun();
        stubWrite("save_artifact");
        when(nodeMapper.selectById(NODE_ID))
                .thenReturn(node)
                .thenThrow(new IllegalStateException("synthetic-recheck-failure"));

        AiAgentToolResult result = service.execute(RUN_ID, "save_artifact",
                "{\"projectId\":11,\"title\":\"t\",\"kind\":\"PLAN\","
                        + "\"content\":\"x\",\"evidence\":\"[1]\"}");

        assertThat(result.isError()).isTrue();
        assertThat(result.content()).contains("夜间批调用已拒绝");
        assertThat(result.content()).doesNotContain("synthetic-recheck-failure");
        assertThat(handlerCalls).hasValue(0);
    }

    @Test
    @DisplayName("夜间写：Jev 空/未就绪/拒绝/异常都稳定失败且零 handler")
    void nightWriteRequiresReadyAndAllow() {
        registerNightRun();
        stubWrite("save_artifact");
        String args = "{\"projectId\":11,\"title\":\"t\",\"kind\":\"PLAN\",\"content\":\"x\",\"evidence\":\"[1]\"}";

        for (JevDecisionService.WriteGate gate : Arrays.asList(
                null,
                new JevDecisionService.WriteGate(false, true, "skip", ""),
                new JevDecisionService.WriteGate(true, false, "recap", "未放行"))) {
            reset(jevDecisionService);
            when(jevDecisionService.gateNightWrite(anyString(), anyString(), anyString()))
                    .thenReturn(gate);
            handlerCalls.set(0);

            AiAgentToolResult result = service.execute(RUN_ID, "save_artifact", args);

            assertThat(result.isError()).isTrue();
            assertThat(result.content()).contains("待人工处理");
            assertThat(handlerCalls).hasValue(0);
            verify(jevDecisionService, times(1))
                    .gateNightWrite("NIGHT_BATCH", "draft", "save_artifact");
            verify(jevDecisionService, never()).gateWrite(anyString(), any(), anyString());
        }

        reset(jevDecisionService);
        when(jevDecisionService.gateNightWrite(anyString(), anyString(), anyString()))
                .thenThrow(new IllegalStateException("synthetic jev failure"));
        handlerCalls.set(0);
        AiAgentToolResult result = service.execute(RUN_ID, "save_artifact", args);
        assertThat(result.isError()).isTrue();
        assertThat(result.content()).contains("待人工处理");
        assertThat(handlerCalls).hasValue(0);
    }

    @Test
    @DisplayName("允许的两个写工具被注册表误标为读/远端时，网关拒绝且不跳过 Jev")
    void misregisteredNightWriterIsRejected() {
        registerNightRun();
        for (CapabilityKind kind : List.of(CapabilityKind.TOOL, CapabilityKind.REMOTE)) {
            CapabilityDescriptor wrong = new CapabilityDescriptor("save_artifact", kind,
                    CapabilityRisk.READ, "save_artifact", "", objectMapper.createObjectNode(),
                    5000, true, "testBean");
            when(capabilityRegistry.find("save_artifact")).thenReturn(Optional.of(wrong));
            when(capabilityRegistry.lookup("save_artifact")).thenReturn(Optional.of(
                    new CapabilityRegistry.Registered(wrong, (input, ctx) -> {
                        handlerCalls.incrementAndGet();
                        return CapabilityResult.ok("\"written\"");
                    })));

            AiAgentToolResult result = service.execute(RUN_ID, "save_artifact",
                    "{\"projectId\":11,\"title\":\"t\",\"kind\":\"PLAN\","
                            + "\"content\":\"x\",\"evidence\":\"[1]\"}");

            assertThat(result.isError()).isTrue();
            assertThat(result.content()).contains("待人工处理");
            assertThat(handlerCalls).hasValue(0);
            verify(jevDecisionService, never())
                    .gateNightWrite(anyString(), anyString(), anyString());
        }
    }

    @Test
    @DisplayName("写回放前先校验本次项目，旧回放不能绕过")
    void writeReplayCannotBypassCurrentProjectCheck() {
        registerNightRun();
        stubWrite("save_artifact");
        when(invocationService.begin(any())).thenReturn(new AiInvocationService.BeginResult(
                invocation(99L), true, false));

        AiAgentToolResult result = service.execute(RUN_ID, "save_artifact",
                "{\"projectId\":12,\"title\":\"t\",\"kind\":\"PLAN\","
                        + "\"content\":\"x\",\"evidence\":\"[1]\"}");

        assertThat(result.isError()).isTrue();
        assertThat(result.content()).contains("跨项目");
        assertThat(handlerCalls).hasValue(0);
        verifyNoInteractions(invocationService);
    }

    @Test
    @DisplayName("project_facts 跳过旧回放，沿网关新鲜读并做能力审计")
    void projectFactsSkipsReplayAndReadsFresh() {
        registerNightRun();
        stubRead("project_facts");
        when(invocationService.begin(any())).thenReturn(new AiInvocationService.BeginResult(
                invocation(99L), true, false));

        AiAgentToolResult result = service.execute(RUN_ID, "project_facts",
                "{\"projectId\":11}");

        assertThat(result.isError()).isFalse();
        assertThat(handlerCalls).hasValue(1);
        verifyNoInteractions(invocationService);
        verify(capabilityRegistry, times(1)).lookup("project_facts");
    }

    @Test
    @DisplayName("真实编排夜班只下发本项目事实与两个可回退产出")
    void orchestratedDefinitionsAreNarrow() {
        when(jevDecisionService.filterTools(any(), any()))
                .thenAnswer(inv -> inv.getArgument(1));
        when(connectorToolService.definitions()).thenReturn(List.of());
        when(genericConnectorToolService.definitions()).thenReturn(List.of());
        when(emailActionToolService.definitions()).thenReturn(List.of());
        when(weComCliToolService.definitions()).thenReturn(List.of());

        assertThat(service.orchestratedDefinitions())
                .extracting(tool -> tool.name())
                .containsExactlyInAnyOrder("project_facts", "save_artifact", "save_daily_brief");
    }

    @Test
    @DisplayName("夜间 run 结束后回调：零 Jev、零 handler、零旧路径")
    void completedNightRunDoesNotFallBackToLegacyPath() {
        registerNightRun();
        stubWrite("save_artifact");
        service.completeRun(RUN_ID);

        AiAgentToolResult result = service.execute(RUN_ID, "save_artifact",
                "{\"projectId\":11,\"title\":\"t\",\"kind\":\"PLAN\","
                        + "\"content\":\"x\",\"evidence\":\"[1]\"}");

        assertThat(result.isError()).isTrue();
        assertThat(result.content()).contains("无效或已过期");
        assertThat(handlerCalls).hasValue(0);
        verifyNoInteractions(invocationService, capabilityRegistry, connectorToolService,
                emailActionToolService, weComCliToolService, genericConnectorToolService);
        verify(jevDecisionService, never()).gateWrite(anyString(), any(), anyString());
        verify(jevDecisionService, never())
                .gateNightWrite(anyString(), anyString(), anyString());
    }

    @Test
    @DisplayName("仅旧无人值守注册：仍走既有无人值守路径，不套用夜间编排规则")
    void legacyUnattendedRegistrationStillUsesLegacyPath() {
        service.registerRun(RUN_ID, OWNER, "legacy prompt", true);
        stubWrite("save_artifact");

        AiAgentToolResult result = service.execute(RUN_ID, "save_artifact",
                "{\"projectId\":12,\"title\":\"t\",\"kind\":\"PLAN\","
                        + "\"content\":\"x\",\"evidence\":\"[1]\"}");

        assertThat(result.isError()).isFalse();
        assertThat(handlerCalls).hasValue(1);
        verify(jevDecisionService, times(2)).gateWrite(eq("save_artifact"), any(), anyString());
        verify(jevDecisionService, never())
                .gateNightWrite(anyString(), anyString(), anyString());
    }

    @Test
    @DisplayName("日间无 OrchestrationRef：原门禁与分派行为保留")
    void daytimeBehaviorUnchanged() {
        service.registerRun(RUN_ID, OWNER);
        stubWrite("save_artifact");

        AiAgentToolResult result = service.execute(RUN_ID, "save_artifact",
                "{\"projectId\":12,\"title\":\"t\",\"kind\":\"PLAN\",\"content\":\"x\",\"evidence\":\"[1]\"}");

        assertThat(result.isError()).isFalse();
        assertThat(handlerCalls).hasValue(1);
        verify(jevDecisionService, times(2)).gateWrite(eq("save_artifact"), any(), anyString());
        verify(jevDecisionService, never())
                .gateNightWrite(anyString(), anyString(), anyString());
    }

    private void registerNightRun() {
        service.registerRun(RUN_ID, OWNER, null, true, AI_RUN_ID, NODE_ID, ATTEMPT);
    }

    private void stubWrite(String id) {
        stubCapability(id, CapabilityRisk.WRITE, (input, ctx) -> {
            handlerCalls.incrementAndGet();
            return CapabilityResult.ok("\"written\"");
        });
    }

    private void stubRead(String id) {
        stubCapability(id, CapabilityRisk.READ, (input, ctx) -> {
            handlerCalls.incrementAndGet();
            return CapabilityResult.ok("{\"facts\":[]}");
        });
    }

    private void stubCapability(String id, CapabilityRisk risk, CapabilityHandler handler) {
        CapabilityDescriptor descriptor = new CapabilityDescriptor(id, CapabilityKind.TOOL, risk,
                id, "", objectMapper.createObjectNode(), 5000, true, "testBean");
        when(capabilityRegistry.find(id)).thenReturn(Optional.of(descriptor));
        when(capabilityRegistry.lookup(id)).thenReturn(Optional.of(
                new CapabilityRegistry.Registered(descriptor, handler)));
    }

    private AiInvocation invocation(long id) {
        AiInvocation invocation = new AiInvocation();
        invocation.setId(id);
        return invocation;
    }

    private User user(long id, String role, int status) {
        User user = new User();
        user.setId(id);
        user.setRole(role);
        user.setStatus(status);
        return user;
    }

    private SysRole role(String code) {
        SysRole role = new SysRole();
        role.setCode(code);
        return role;
    }
}

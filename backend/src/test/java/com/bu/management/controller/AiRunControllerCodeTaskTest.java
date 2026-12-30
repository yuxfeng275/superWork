package com.bu.management.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.bu.management.config.ProjectContextProperties;
import com.bu.management.entity.AiGate;
import com.bu.management.entity.AiRun;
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
import java.util.List;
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

    private static AiRun codeTaskRun(Long id, Long projectId) {
        AiRun run = new AiRun();
        run.setId(id);
        run.setProjectId(projectId);
        run.setKind(CodeTaskRunService.KIND_CODE_TASK);
        return run;
    }
}

package com.bu.management.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.bu.management.config.ProjectContextProperties;
import com.bu.management.constant.PositionRoles;
import com.bu.management.entity.AiRun;
import com.bu.management.entity.Project;
import com.bu.management.entity.SysRole;
import com.bu.management.entity.User;
import com.bu.management.mapper.AiInvocationMapper;
import com.bu.management.mapper.ProjectMapper;
import com.bu.management.mapper.UserMapper;
import com.bu.management.orchestration.NightBatchService;
import com.bu.management.orchestration.NightRunTargetPolicy;
import com.bu.management.orchestration.NightRunTargetValidator;
import com.bu.management.orchestration.SyncCheckService;
import com.bu.management.service.AiRunAccessService;
import com.bu.management.service.DataPermissionService;
import com.bu.management.service.ProjectFactAccessGuard;
import com.bu.management.service.SysRoleService;
import com.bu.management.vo.Result;
import java.time.LocalDate;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;

/** 定时夜间批入口：令牌、显式目标组合和现行执行身份三层校验。 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class AiRunScheduledTriggerTest {

    private static final String TOKEN = "synthetic-night-batch-token";
    private static final long PROJECT = 11L;
    private static final long OTHER_PROJECT = 12L;
    private static final long MEMBER = 5L;
    private static final long ADMIN_TARGET = 7L;
    private static final LocalDate BIZ_DATE = LocalDate.of(2026, 12, 1);

    @Mock private NightBatchService nightBatchService;
    @Mock private SyncCheckService syncCheckService;
    @Mock private AiRunAccessService runAccessService;
    @Mock private AiInvocationMapper invocationMapper;
    @Mock private ProjectFactAccessGuard projectAccessGuard;
    @Mock private ProjectMapper projectMapper;
    @Mock private UserMapper userMapper;
    @Mock private DataPermissionService dataPermissionService;
    @Mock private SysRoleService sysRoleService;

    private ProjectContextProperties properties;
    private AiRunController controller;
    private NightRunTargetValidator targetValidator;
    private AiRun run;

    @BeforeEach
    void setUp() {
        properties = new ProjectContextProperties();
        properties.setToken(TOKEN);
        properties.setNightRunTargets(PROJECT + ":" + MEMBER);
        targetValidator = new NightRunTargetValidator(projectMapper, userMapper,
                sysRoleService, dataPermissionService);
        NightRunTargetPolicy targetPolicy = new NightRunTargetPolicy(properties);
        controller = new AiRunController(nightBatchService, syncCheckService, runAccessService,
                invocationMapper, properties, projectAccessGuard, userMapper, targetValidator,
                targetPolicy);

        Project project = new Project();
        project.setId(PROJECT);
        project.setManagerId(3L);
        when(projectMapper.selectById(PROJECT)).thenReturn(project);
        when(userMapper.selectById(MEMBER))
                .thenReturn(user(MEMBER, PositionRoles.FULL_STACK_ENGINEER, 1));
        when(sysRoleService.getRolesByUserId(MEMBER))
                .thenReturn(List.of(role(PositionRoles.FULL_STACK_ENGINEER)));
        when(dataPermissionService.isProjectMember(MEMBER, PROJECT)).thenReturn(true);

        run = new AiRun();
        run.setId(66L);
        when(nightBatchService.run(MEMBER, PROJECT, BIZ_DATE, "AUTOLOOP")).thenReturn(run);
    }

    @Test
    @DisplayName("有效令牌 + 已授权现行成员：调用一次 AUTOLOOP run")
    void validTokenAndAuthorizedMemberRunsOnce() {
        ResponseEntity<?> response = controller.triggerByToken(body(MEMBER, PROJECT), request(TOKEN));

        assertThat(response.getStatusCode().value()).isEqualTo(200);
        assertThat(((Result<?>) response.getBody()).getData()).isSameAs(run);
        verify(nightBatchService, times(1)).run(MEMBER, PROJECT, BIZ_DATE, "AUTOLOOP");
    }

    @Test
    @DisplayName("18:30 sync-check：令牌+授权组合+现行成员通过后调用一次确定性服务")
    void syncCheckUsesSameAuthorizationAndCallsOnce() {
        when(syncCheckService.run(MEMBER, PROJECT, BIZ_DATE)).thenReturn(run);

        ResponseEntity<?> response = controller.syncCheckByToken(body(MEMBER, PROJECT), request(TOKEN));

        assertThat(response.getStatusCode().value()).isEqualTo(200);
        verify(syncCheckService, times(1)).run(MEMBER, PROJECT, BIZ_DATE);
        verify(nightBatchService, never()).run(any(), any(), any(), any());
    }

    @Test
    @DisplayName("18:30 sync-check：休息日返回 skipped 正常回执")
    void syncCheckRestDayReturnsSkipped() {
        when(syncCheckService.run(MEMBER, PROJECT, BIZ_DATE))
                .thenThrow(new com.bu.management.orchestration.SyncCheckService.NoWorkException(
                        "业务日 2026-12-05 不是工作日，未发起同步巡检"));

        ResponseEntity<?> response = controller.syncCheckByToken(body(MEMBER, PROJECT), request(TOKEN));

        assertThat(response.getStatusCode().value()).isEqualTo(200);
        AiRunController.TriggerSkipped skipped =
                (AiRunController.TriggerSkipped) ((Result<?>) response.getBody()).getData();
        assertThat(skipped.skipped()).isTrue();
        assertThat(skipped.message()).contains("不是工作日");
    }

    @Test
    @DisplayName("18:30 sync-check：未授权组合/错误令牌不调用服务")
    void syncCheckUnauthorizedDoesNotCallService() {
        assertThat(controller.syncCheckByToken(body(MEMBER, OTHER_PROJECT), request(TOKEN))
                .getStatusCode().value()).isEqualTo(403);
        assertThat(controller.syncCheckByToken(body(MEMBER, PROJECT), request("wrong-token"))
                .getStatusCode().value()).isEqualTo(401);
        verify(syncCheckService, never()).run(any(), any(), any());
    }

    @Test
    @DisplayName("定时无 bizDate：原样交给服务端夜间窗口推导，授权校验不变")
    void scheduledWithoutBizDateLeavesDateToService() {
        when(nightBatchService.run(MEMBER, PROJECT, null, "AUTOLOOP")).thenReturn(run);

        ResponseEntity<?> response = controller.triggerByToken(
                new AiRunController.TriggerRequest(MEMBER, PROJECT, null), request(TOKEN));

        assertThat(response.getStatusCode().value()).isEqualTo(200);
        verify(nightBatchService, times(1)).run(MEMBER, PROJECT, null, "AUTOLOOP");
    }

    @Test
    @DisplayName("普通周末/休假：正常返回 skipped 回执，不按失败报警")
    void noWorkDayReturnsSkippedReceipt() {
        when(nightBatchService.run(MEMBER, PROJECT, BIZ_DATE, "AUTOLOOP"))
                .thenThrow(new NightBatchService.NoWorkException(
                        "业务日 2026-12-05 不是工作日，未发起夜间批"));

        ResponseEntity<?> response = controller.triggerByToken(body(MEMBER, PROJECT), request(TOKEN));

        assertThat(response.getStatusCode().value()).isEqualTo(200);
        Result<?> payload = (Result<?>) response.getBody();
        assertThat(payload.getCode()).isEqualTo(200);
        AiRunController.TriggerSkipped skipped =
                (AiRunController.TriggerSkipped) payload.getData();
        assertThat(skipped.skipped()).isTrue();
        assertThat(skipped.message()).isEqualTo("业务日 2026-12-05 不是工作日，未发起夜间批");
        verify(nightBatchService, times(1)).run(MEMBER, PROJECT, BIZ_DATE, "AUTOLOOP");
    }

    @Test
    @DisplayName("空令牌、未提供令牌、错误令牌或服务端未配置令牌都拒绝")
    void invalidTokenRejected() {
        assertThat(controller.triggerByToken(body(MEMBER, PROJECT), request(null))
                .getStatusCode().value()).isEqualTo(401);
        assertThat(controller.triggerByToken(body(MEMBER, PROJECT), request(""))
                .getStatusCode().value()).isEqualTo(401);
        assertThat(controller.triggerByToken(body(MEMBER, PROJECT), request("wrong-token"))
                .getStatusCode().value()).isEqualTo(401);

        properties.setToken("");
        assertThat(controller.triggerByToken(body(MEMBER, PROJECT), request(TOKEN))
                .getStatusCode().value()).isEqualTo(401);

        verifyNoInteractions(projectMapper, userMapper, dataPermissionService, sysRoleService,
                nightBatchService);
    }

    @Test
    @DisplayName("userId/projectId/body 缺失时明确返回 400")
    void missingRequiredFieldsRejected() {
        assertThat(controller.triggerByToken(null, request(TOKEN)).getStatusCode().value())
                .isEqualTo(400);
        assertThat(controller.triggerByToken(new AiRunController.TriggerRequest(null, PROJECT, BIZ_DATE),
                request(TOKEN)).getStatusCode().value()).isEqualTo(400);
        assertThat(controller.triggerByToken(new AiRunController.TriggerRequest(MEMBER, null, BIZ_DATE),
                request(TOKEN)).getStatusCode().value()).isEqualTo(400);

        verifyNoInteractions(projectMapper, userMapper, dataPermissionService, sysRoleService,
                nightBatchService);
    }

    @Test
    @DisplayName("目标配置为空时入口关闭")
    void emptyTargetsRejected() {
        properties.setNightRunTargets("");

        ResponseEntity<?> response = controller.triggerByToken(body(MEMBER, PROJECT), request(TOKEN));

        assertThat(response.getStatusCode().value()).isEqualTo(403);
        verifyNoInteractions(projectMapper, userMapper, dataPermissionService, sysRoleService,
                nightBatchService);
    }

    @Test
    @DisplayName("混合非法配置整体拒绝，不默许合法部分")
    void invalidMixedTargetsRejected() {
        properties.setNightRunTargets(PROJECT + ":" + MEMBER + ",not-a-target");

        ResponseEntity<?> response = controller.triggerByToken(body(MEMBER, PROJECT), request(TOKEN));

        assertThat(response.getStatusCode().value()).isEqualTo(503);
        verifyNoInteractions(projectMapper, userMapper, dataPermissionService, sysRoleService,
                nightBatchService);
    }

    @Test
    @DisplayName("未明确授权的项目执行人组合拒绝")
    void unauthorizedTargetCombinationRejected() {
        ResponseEntity<?> response = controller.triggerByToken(body(MEMBER, OTHER_PROJECT), request(TOKEN));

        assertThat(response.getStatusCode().value()).isEqualTo(403);
        verifyNoInteractions(projectMapper, userMapper, dataPermissionService, sysRoleService,
                nightBatchService);
    }

    @Test
    @DisplayName("已授权组合但执行人停用时拒绝")
    void disabledTargetRejected() {
        when(userMapper.selectById(MEMBER))
                .thenReturn(user(MEMBER, PositionRoles.FULL_STACK_ENGINEER, 0));

        ResponseEntity<?> response = controller.triggerByToken(body(MEMBER, PROJECT), request(TOKEN));

        assertThat(response.getStatusCode().value()).isEqualTo(400);
        verifyNoInteractions(nightBatchService);
    }

    @Test
    @DisplayName("已授权组合但执行人已撤权/不是成员时拒绝")
    void revokedTargetRejected() {
        when(dataPermissionService.isProjectMember(MEMBER, PROJECT)).thenReturn(false);

        ResponseEntity<?> response = controller.triggerByToken(body(MEMBER, PROJECT), request(TOKEN));

        assertThat(response.getStatusCode().value()).isEqualTo(400);
        verifyNoInteractions(nightBatchService);
    }

    @Test
    @DisplayName("已授权组合但执行人有效角色含全局管理员时拒绝")
    void adminTargetRejected() {
        when(sysRoleService.getRolesByUserId(MEMBER)).thenReturn(List.of(
                role(PositionRoles.FULL_STACK_ENGINEER), role(PositionRoles.DIRECTOR)));

        ResponseEntity<?> response = controller.triggerByToken(body(MEMBER, PROJECT), request(TOKEN));

        assertThat(response.getStatusCode().value()).isEqualTo(400);
        verifyNoInteractions(nightBatchService);
    }

    @Test
    @DisplayName("已授权组合但项目不存在时拒绝")
    void missingProjectRejected() {
        when(projectMapper.selectById(PROJECT)).thenReturn(null);

        ResponseEntity<?> response = controller.triggerByToken(body(MEMBER, PROJECT), request(TOKEN));

        assertThat(response.getStatusCode().value()).isEqualTo(400);
        verifyNoInteractions(userMapper, nightBatchService);
    }

    private AiRunController.TriggerRequest body(Long userId, Long projectId) {
        return new AiRunController.TriggerRequest(userId, projectId, BIZ_DATE);
    }

    private MockHttpServletRequest request(String token) {
        MockHttpServletRequest request = new MockHttpServletRequest();
        if (token != null) {
            request.addHeader("X-Sidecar-Token", token);
        }
        return request;
    }

    private User user(Long id, String role, int status) {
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

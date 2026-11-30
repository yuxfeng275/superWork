package com.bu.management.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.bu.management.annotation.RequirePermission;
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
import java.lang.reflect.Method;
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

/** 手动触发：actor 只认认证属性，body.userId 是计划执行成员。 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class AiRunTriggerIdentityTest {

    private static final long ACTOR_MANAGER = 3L;
    private static final long ACTOR_ADMIN = 9L;
    private static final long MEMBER = 5L;
    private static final long OTHER_MEMBER = 6L;
    private static final long ADMIN_TARGET = 7L;
    private static final long MISSING_TARGET = 99L;
    private static final long PROJECT = 11L;
    private static final long OTHER_PROJECT = 12L;
    private static final LocalDate BIZ_DATE = LocalDate.of(2026, 12, 1);

    @Mock private NightBatchService nightBatchService;
    @Mock private SyncCheckService syncCheckService;
    @Mock private AiRunAccessService runAccessService;
    @Mock private AiInvocationMapper invocationMapper;
    @Mock private ProjectContextProperties properties;
    @Mock private ProjectFactAccessGuard projectAccessGuard;
    @Mock private ProjectMapper projectMapper;
    @Mock private UserMapper userMapper;
    @Mock private DataPermissionService dataPermissionService;
    @Mock private SysRoleService sysRoleService;

    private AiRunController controller;
    private NightRunTargetValidator targetValidator;
    private AiRun run;

    @BeforeEach
    void setUp() {
        targetValidator = new NightRunTargetValidator(projectMapper, userMapper,
                sysRoleService, dataPermissionService);
        NightRunTargetPolicy targetPolicy = new NightRunTargetPolicy(properties);
        controller = new AiRunController(nightBatchService, syncCheckService, runAccessService,
                invocationMapper, properties, projectAccessGuard, userMapper, targetValidator,
                targetPolicy);

        Project project = new Project();
        project.setId(PROJECT);
        project.setManagerId(ACTOR_MANAGER);
        when(projectMapper.selectById(PROJECT)).thenReturn(project);
        when(projectAccessGuard.isProjectManager(ACTOR_MANAGER, PROJECT)).thenReturn(true);
        when(projectAccessGuard.isProjectManager(ACTOR_ADMIN, PROJECT)).thenReturn(true);
        when(userMapper.selectById(ACTOR_MANAGER))
                .thenReturn(user(ACTOR_MANAGER, PositionRoles.SOLUTION_MANAGER, 1));
        when(userMapper.selectById(ACTOR_ADMIN))
                .thenReturn(user(ACTOR_ADMIN, PositionRoles.DIRECTOR, 1));
        when(userMapper.selectById(MEMBER))
                .thenReturn(user(MEMBER, PositionRoles.FULL_STACK_ENGINEER, 1));
        when(userMapper.selectById(OTHER_MEMBER))
                .thenReturn(user(OTHER_MEMBER, PositionRoles.FULL_STACK_ENGINEER, 1));
        when(userMapper.selectById(ADMIN_TARGET))
                .thenReturn(user(ADMIN_TARGET, PositionRoles.DIRECTOR, 1));
        when(sysRoleService.getRolesByUserId(MEMBER))
                .thenReturn(List.of(role(PositionRoles.FULL_STACK_ENGINEER)));
        when(sysRoleService.getRolesByUserId(OTHER_MEMBER))
                .thenReturn(List.of(role(PositionRoles.FULL_STACK_ENGINEER)));
        when(sysRoleService.getRolesByUserId(ACTOR_MANAGER))
                .thenReturn(List.of(role(PositionRoles.SOLUTION_MANAGER)));
        when(dataPermissionService.isProjectMember(MEMBER, PROJECT)).thenReturn(true);

        run = new AiRun();
        run.setId(88L);
        when(nightBatchService.run(MEMBER, PROJECT, BIZ_DATE, "API")).thenReturn(run);
    }

    @Test
    @DisplayName("项目负责人可为项目成员发起，执行身份取 body.userId 而不是 actor")
    void managerCanTriggerForProjectMember() {
        Result<AiRun> result = controller.trigger(ACTOR_MANAGER, request(MEMBER, PROJECT));

        assertThat(result.getCode()).isEqualTo(200);
        assertThat(result.getData()).isSameAs(run);
        verify(projectAccessGuard).isProjectManager(ACTOR_MANAGER, PROJECT);
        verify(nightBatchService, times(1)).run(MEMBER, PROJECT, BIZ_DATE, "API");
    }

    @Test
    @DisplayName("既有全局管理角色可为真实项目成员发起")
    void globalAdminCanTriggerForRealMember() {
        Result<AiRun> result = controller.trigger(ACTOR_ADMIN, request(MEMBER, PROJECT));

        assertThat(result.getCode()).isEqualTo(200);
        assertThat(result.getData()).isSameAs(run);
        verify(projectAccessGuard).isProjectManager(ACTOR_ADMIN, PROJECT);
        verify(nightBatchService, times(1)).run(MEMBER, PROJECT, BIZ_DATE, "API");
    }

    @Test
    @DisplayName("跨项目的负责人不能发起")
    void crossProjectManagerRejected() {
        Result<AiRun> result = controller.trigger(ACTOR_MANAGER, request(MEMBER, OTHER_PROJECT));

        assertThat(result.getCode()).isEqualTo(403);
        verify(userMapper).selectById(ACTOR_MANAGER);
        verifyNoInteractions(projectMapper, dataPermissionService, sysRoleService,
                nightBatchService);
    }

    @Test
    @DisplayName("普通成员不能发起")
    void ordinaryMemberCannotTrigger() {
        Result<AiRun> result = controller.trigger(MEMBER, request(MEMBER, PROJECT));

        assertThat(result.getCode()).isEqualTo(403);
        verify(userMapper).selectById(MEMBER);
        verifyNoInteractions(projectMapper, dataPermissionService, sysRoleService,
                nightBatchService);
    }

    @Test
    @DisplayName("actor 与执行人相同时只查询一次用户")
    void actorOwnerUsesSingleUserLookup() {
        when(nightBatchService.run(ACTOR_MANAGER, PROJECT, BIZ_DATE, "API")).thenReturn(run);

        Result<AiRun> result = controller.trigger(ACTOR_MANAGER, request(ACTOR_MANAGER, PROJECT));

        assertThat(result.getCode()).isEqualTo(200);
        verify(userMapper, times(1)).selectById(ACTOR_MANAGER);
        verify(nightBatchService, times(1)).run(ACTOR_MANAGER, PROJECT, BIZ_DATE, "API");
    }

    @Test
    @DisplayName("认证属性仍在但发起人当前停用时拒绝，执行人可用也不调用 run")
    void disabledActorRejected() {
        when(userMapper.selectById(ACTOR_MANAGER))
                .thenReturn(user(ACTOR_MANAGER, PositionRoles.SOLUTION_MANAGER, 0));

        Result<AiRun> result = controller.trigger(ACTOR_MANAGER, request(MEMBER, PROJECT));

        assertThat(result.getCode()).isEqualTo(401);
        verifyNoInteractions(projectAccessGuard, projectMapper, dataPermissionService,
                sysRoleService, nightBatchService);
    }

    @Test
    @DisplayName("认证属性仍在但发起人当前不存在时拒绝")
    void missingActorAccountRejected() {
        when(userMapper.selectById(ACTOR_MANAGER)).thenReturn(null);

        Result<AiRun> result = controller.trigger(ACTOR_MANAGER, request(MEMBER, PROJECT));

        assertThat(result.getCode()).isEqualTo(401);
        verifyNoInteractions(projectAccessGuard, projectMapper, dataPermissionService,
                sysRoleService, nightBatchService);
    }

    @Test
    @DisplayName("目标用户是项目负责人时也可运行")
    void projectManagerTargetCanRun() {
        when(userMapper.selectById(ACTOR_MANAGER))
                .thenReturn(user(ACTOR_MANAGER, PositionRoles.SOLUTION_MANAGER, 1));
        when(nightBatchService.run(ACTOR_MANAGER, PROJECT, BIZ_DATE, "API")).thenReturn(run);

        Result<AiRun> result = controller.trigger(ACTOR_ADMIN, request(ACTOR_MANAGER, PROJECT));

        assertThat(result.getCode()).isEqualTo(200);
        verify(nightBatchService, times(1)).run(ACTOR_MANAGER, PROJECT, BIZ_DATE, "API");
    }

    @Test
    @DisplayName("User.role 非规范但有效自定义角色非管理员时允许")
    void customEffectiveRoleCanRun() {
        when(userMapper.selectById(OTHER_MEMBER))
                .thenReturn(user(OTHER_MEMBER, "LEGACY_SERVICE", 1));
        when(sysRoleService.getRolesByUserId(OTHER_MEMBER))
                .thenReturn(List.of(role("CUSTOM_DELIVERY")));
        when(dataPermissionService.isProjectMember(OTHER_MEMBER, PROJECT)).thenReturn(true);
        when(nightBatchService.run(OTHER_MEMBER, PROJECT, BIZ_DATE, "API")).thenReturn(run);

        Result<AiRun> result = controller.trigger(ACTOR_MANAGER, request(OTHER_MEMBER, PROJECT));

        assertThat(result.getCode()).isEqualTo(200);
        verify(nightBatchService, times(1)).run(OTHER_MEMBER, PROJECT, BIZ_DATE, "API");
    }

    @Test
    @DisplayName("目标用户禁用时拒绝")
    void disabledTargetRejected() {
        when(userMapper.selectById(OTHER_MEMBER))
                .thenReturn(user(OTHER_MEMBER, PositionRoles.FULL_STACK_ENGINEER, 0));

        Result<AiRun> result = controller.trigger(ACTOR_MANAGER, request(OTHER_MEMBER, PROJECT));

        assertThat(result.getCode()).isEqualTo(400);
        assertThat(result.getMessage()).contains("禁用");
        verifyNoInteractions(nightBatchService);
    }

    @Test
    @DisplayName("目标用户不是项目成员或负责人时拒绝")
    void nonMemberTargetRejected() {
        Result<AiRun> result = controller.trigger(ACTOR_MANAGER, request(OTHER_MEMBER, PROJECT));

        assertThat(result.getCode()).isEqualTo(400);
        assertThat(result.getMessage()).contains("不是该项目成员或负责人");
        verifyNoInteractions(nightBatchService);
    }

    @Test
    @DisplayName("目标用户显式旧管理员标记仍拒绝")
    void explicitAdminTargetRejected() {
        Result<AiRun> result = controller.trigger(ACTOR_MANAGER, request(ADMIN_TARGET, PROJECT));

        assertThat(result.getCode()).isEqualTo(400);
        assertThat(result.getMessage()).contains("管理员");
        verifyNoInteractions(nightBatchService);
    }

    @Test
    @DisplayName("旧字段普通、有效角色含全局管理员时拒绝且 run 服务零调用")
    void effectiveAdminRoleOverridesNormalSnapshot() {
        when(userMapper.selectById(OTHER_MEMBER))
                .thenReturn(user(OTHER_MEMBER, PositionRoles.FULL_STACK_ENGINEER, 1));
        when(sysRoleService.getRolesByUserId(OTHER_MEMBER)).thenReturn(List.of(
                role(PositionRoles.FULL_STACK_ENGINEER), role(PositionRoles.DIRECTOR)));

        Result<AiRun> result = controller.trigger(ACTOR_MANAGER, request(OTHER_MEMBER, PROJECT));

        assertThat(result.getCode()).isEqualTo(400);
        assertThat(result.getMessage()).contains("管理员");
        verifyNoInteractions(nightBatchService, dataPermissionService);
    }

    @Test
    @DisplayName("目标用户没有有效角色时拒绝")
    void targetWithoutEffectiveRolesRejected() {
        when(sysRoleService.getRolesByUserId(OTHER_MEMBER)).thenReturn(List.of());

        Result<AiRun> result = controller.trigger(ACTOR_MANAGER, request(OTHER_MEMBER, PROJECT));

        assertThat(result.getCode()).isEqualTo(400);
        assertThat(result.getMessage()).contains("有效角色");
        verifyNoInteractions(nightBatchService);
    }

    @Test
    @DisplayName("目标用户不存在时返回 400")
    void missingTargetRejected() {
        when(userMapper.selectById(MISSING_TARGET)).thenReturn(null);

        Result<AiRun> result = controller.trigger(ACTOR_MANAGER, request(MISSING_TARGET, PROJECT));

        assertThat(result.getCode()).isEqualTo(400);
        assertThat(result.getMessage()).isEqualTo("执行成员不存在");
        verifyNoInteractions(nightBatchService);
    }

    @Test
    @DisplayName("手工无 bizDate：原样交给服务端按上海今天处理，授权校验不变")
    void manualTriggerWithoutBizDateLeavesDateToService() {
        when(nightBatchService.run(MEMBER, PROJECT, null, "API")).thenReturn(run);

        Result<AiRun> result = controller.trigger(ACTOR_MANAGER,
                new AiRunController.TriggerRequest(MEMBER, PROJECT, null));

        assertThat(result.getCode()).isEqualTo(200);
        verify(projectAccessGuard).isProjectManager(ACTOR_MANAGER, PROJECT);
        verify(nightBatchService, times(1)).run(MEMBER, PROJECT, null, "API");
    }

    @Test
    @DisplayName("缺 body/userId/projectId 明确返回 400")
    void missingRequiredParametersReturn400() {
        assertThat(controller.trigger(ACTOR_MANAGER, null).getCode()).isEqualTo(400);
        assertThat(controller.trigger(ACTOR_MANAGER,
                new AiRunController.TriggerRequest(null, PROJECT, BIZ_DATE)).getCode())
                .isEqualTo(400);
        assertThat(controller.trigger(ACTOR_MANAGER,
                new AiRunController.TriggerRequest(MEMBER, null, BIZ_DATE)).getCode())
                .isEqualTo(400);
        verifyNoInteractions(projectAccessGuard, projectMapper, userMapper, dataPermissionService,
                sysRoleService, nightBatchService);
    }

    @Test
    @DisplayName("缺认证 actor 返回 401")
    void missingActorRejected() {
        Result<AiRun> result = controller.trigger(null, request(MEMBER, PROJECT));

        assertThat(result.getCode()).isEqualTo(401);
        verifyNoInteractions(projectAccessGuard, projectMapper, userMapper, dataPermissionService,
                sysRoleService, nightBatchService);
    }

    @Test
    @DisplayName("手动触发声明既有 project:view 权限")
    void triggerRequiresProjectViewPermission() throws Exception {
        Method trigger = AiRunController.class.getMethod("trigger", Long.class,
                AiRunController.TriggerRequest.class);
        RequirePermission permission = trigger.getAnnotation(RequirePermission.class);

        assertThat(permission).isNotNull();
        assertThat(permission.value()).containsExactly("project:view");
    }

    private AiRunController.TriggerRequest request(Long userId, Long projectId) {
        return new AiRunController.TriggerRequest(userId, projectId, BIZ_DATE);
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

package com.bu.management.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.bu.management.constant.PositionRoles;
import com.bu.management.entity.AiRun;
import com.bu.management.entity.SysRole;
import com.bu.management.mapper.AiRunMapper;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

/** 运行面读取范围的角色口径：全局管理角色旁路，项目级权限只放项目准入，不放大成全局。 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class AiRunAccessServiceTest {

    private static final long USER_ID = 5L;

    @Mock private AiRunMapper runMapper;
    @Mock private SysRoleService sysRoleService;

    private AiRunAccessService service;

    @BeforeEach
    void setUp() {
        service = new AiRunAccessService(runMapper, sysRoleService);
    }

    @Test
    @DisplayName("普通成员：非全局管理员，按项目准入 + 本人/指派范围查询")
    void ordinaryMemberUsesScopedQuery() {
        when(sysRoleService.getRolesByUserId(USER_ID))
                .thenReturn(List.of(role(PositionRoles.FULL_STACK_ENGINEER)));
        when(sysRoleService.getPermissionCodesByUserId(USER_ID)).thenReturn(List.of());

        AiRun run = new AiRun();
        run.setId(7L);
        when(runMapper.selectVisibleRuns(USER_ID, null, null, null, null, false, false))
                .thenReturn(List.of(run));

        assertThat(service.listVisible(USER_ID, null, null)).containsExactly(run);
        verify(runMapper).selectVisibleRuns(USER_ID, null, null, null, null, false, false);
    }

    @Test
    @DisplayName("全局管理角色：走管理员旁路，可看历史无项目 run")
    void globalAdminUsesAdminBypass() {
        when(sysRoleService.getRolesByUserId(USER_ID))
                .thenReturn(List.of(role(PositionRoles.DIRECTOR)));

        service.listVisible(USER_ID, 11L, "SUCCEEDED");

        verify(runMapper).selectVisibleRuns(USER_ID, 11L, "SUCCEEDED", null, null, true, false);
    }

    @Test
    @DisplayName("project:manage 只作为项目准入，不把普通角色提升成全局管理员")
    void projectManagePermissionDoesNotBecomeGlobalAdmin() {
        when(sysRoleService.getRolesByUserId(USER_ID))
                .thenReturn(List.of(role(PositionRoles.FULL_STACK_ENGINEER)));
        when(sysRoleService.getPermissionCodesByUserId(USER_ID))
                .thenReturn(List.of(ProjectFactAccessGuard.PERMISSION_PROJECT_MANAGE));

        service.findVisible(USER_ID, 8L);

        verify(runMapper).selectVisibleRunById(8L, USER_ID, false, true);
    }

    @Test
    @DisplayName("详情查不到时返回 null，由 controller 统一按不存在处理")
    void detailReturnsNullWhenOutsideScope() {
        when(sysRoleService.getRolesByUserId(USER_ID))
                .thenReturn(List.of(role(PositionRoles.FULL_STACK_ENGINEER)));
        when(sysRoleService.getPermissionCodesByUserId(USER_ID)).thenReturn(List.of());
        when(runMapper.selectVisibleRunById(99L, USER_ID, false, false)).thenReturn(null);

        assertThat(service.findVisible(USER_ID, 99L)).isNull();
    }

    private SysRole role(String code) {
        SysRole role = new SysRole();
        role.setCode(code);
        return role;
    }
}

package com.bu.management.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.bu.management.constant.PositionRoles;
import com.bu.management.entity.AiRun;
import com.bu.management.entity.SysRole;
import com.bu.management.mapper.AiRunMapper;
import java.time.LocalDateTime;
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

    @Test
    @DisplayName("metrics 空范围/无权项目返回全 0 且 completionRate/avgDurationMs 为 null，days 夹紧 1..90")
    void aggregateMetricsEmptyAndDaysClamping() {
        when(sysRoleService.getRolesByUserId(USER_ID))
                .thenReturn(List.of(role(PositionRoles.FULL_STACK_ENGINEER)));
        when(sysRoleService.getPermissionCodesByUserId(USER_ID)).thenReturn(List.of());
        AiRunMapper.RunMetricsSummaryRow empty = new AiRunMapper.RunMetricsSummaryRow();
        empty.setTotalRuns(0L);
        when(runMapper.selectVisibleRunMetrics(eq(USER_ID), eq(99L), any(LocalDateTime.class), eq(false), eq(false)))
                .thenReturn(empty);

        AiRunAccessService.RunMetrics low = service.aggregateMetrics(USER_ID, 99L, 0);
        AiRunAccessService.RunMetrics high = service.aggregateMetrics(USER_ID, 99L, 365);

        assertThat(low.days()).isEqualTo(1);
        assertThat(high.days()).isEqualTo(90);
        assertThat(low.totalRuns()).isZero();
        assertThat(low.completionRate()).isNull();
        assertThat(low.avgDurationMs()).isNull();
        assertThat(low.totalInvocations()).isZero();
        assertThat(low.unknownInvocations()).isZero();
        verify(runMapper, never()).selectVisibleRunDurations(any(), any(), any(), anyBoolean(), anyBoolean());
        verify(runMapper, never()).selectVisibleInvocationMetrics(any(), any(), any(), anyBoolean(), anyBoolean());
    }

    @Test
    @DisplayName("metrics 仅运行中/待人工时 completionRate 为 null；耗时跳过缺失与负值")
    void aggregateMetricsCompletionRateAndDurationNullGuards() {
        when(sysRoleService.getRolesByUserId(USER_ID))
                .thenReturn(List.of(role(PositionRoles.FULL_STACK_ENGINEER)));
        when(sysRoleService.getPermissionCodesByUserId(USER_ID)).thenReturn(List.of());

        AiRunMapper.RunMetricsSummaryRow activeOnly = new AiRunMapper.RunMetricsSummaryRow();
        activeOnly.setTotalRuns(2L);
        activeOnly.setRunningRuns(1L);
        activeOnly.setWaitingHumanRuns(1L);
        activeOnly.setUnknownRuns(1L);
        when(runMapper.selectVisibleRunMetrics(eq(USER_ID), eq(11L), any(LocalDateTime.class), eq(false), eq(false)))
                .thenReturn(activeOnly);

        AiRun negative = new AiRun();
        negative.setStartedAt(LocalDateTime.of(2026, 12, 30, 10, 1, 0));
        negative.setFinishedAt(LocalDateTime.of(2026, 12, 30, 10, 0, 0));
        AiRun missingEnd = new AiRun();
        missingEnd.setStartedAt(LocalDateTime.of(2026, 12, 30, 10, 0, 0));
        when(runMapper.selectVisibleRunDurations(eq(USER_ID), eq(11L), any(LocalDateTime.class), eq(false), eq(false)))
                .thenReturn(List.of(negative, missingEnd));

        AiRunMapper.InvocationMetricsRow inv = new AiRunMapper.InvocationMetricsRow();
        inv.setTotalInvocations(3L);
        inv.setUnknownInvocations(2L);
        when(runMapper.selectVisibleInvocationMetrics(eq(USER_ID), eq(11L), any(LocalDateTime.class), eq(false), eq(false)))
                .thenReturn(inv);

        AiRunAccessService.RunMetrics res = service.aggregateMetrics(USER_ID, 11L, 7);

        assertThat(res.completionRate()).isNull();
        assertThat(res.avgDurationMs()).isNull();
        assertThat(res.runningRuns()).isEqualTo(1);
        assertThat(res.waitingHumanRuns()).isEqualTo(1);
        assertThat(res.unknownRuns()).isEqualTo(1);
        assertThat(res.totalInvocations()).isEqualTo(3);
        assertThat(res.unknownInvocations()).isEqualTo(2);
    }

    @Test
    @DisplayName("metrics 正常聚合 completionRate=(succeeded+partial)/terminal 与 avgDurationMs")
    void aggregateMetricsComputesRatesAndAverageDuration() {
        when(sysRoleService.getRolesByUserId(USER_ID))
                .thenReturn(List.of(role(PositionRoles.DIRECTOR)));

        AiRunMapper.RunMetricsSummaryRow summary = new AiRunMapper.RunMetricsSummaryRow();
        summary.setTotalRuns(6L);
        summary.setSucceededRuns(2L);
        summary.setPartialRuns(1L);
        summary.setFailedRuns(1L);
        summary.setCancelledRuns(0L);
        summary.setRunningRuns(1L);
        summary.setWaitingHumanRuns(1L);
        summary.setUnknownRuns(2L);
        when(runMapper.selectVisibleRunMetrics(eq(USER_ID), isNull(), any(LocalDateTime.class), eq(true), eq(false)))
                .thenReturn(summary);

        AiRun d1 = new AiRun();
        d1.setStartedAt(LocalDateTime.of(2026, 12, 30, 10, 0, 0));
        d1.setFinishedAt(LocalDateTime.of(2026, 12, 30, 10, 0, 10));
        AiRun d2 = new AiRun();
        d2.setStartedAt(LocalDateTime.of(2026, 12, 30, 10, 0, 0));
        d2.setFinishedAt(LocalDateTime.of(2026, 12, 30, 10, 0, 20));
        when(runMapper.selectVisibleRunDurations(eq(USER_ID), isNull(), any(LocalDateTime.class), eq(true), eq(false)))
                .thenReturn(List.of(d1, d2));

        AiRunMapper.InvocationMetricsRow inv = new AiRunMapper.InvocationMetricsRow();
        inv.setTotalInvocations(5L);
        inv.setUnknownInvocations(1L);
        when(runMapper.selectVisibleInvocationMetrics(eq(USER_ID), isNull(), any(LocalDateTime.class), eq(true), eq(false)))
                .thenReturn(inv);

        AiRunAccessService.RunMetrics res = service.aggregateMetrics(USER_ID, null, 14);

        assertThat(res.days()).isEqualTo(14);
        assertThat(res.totalRuns()).isEqualTo(6);
        assertThat(res.completionRate()).isEqualTo(0.75);
        assertThat(res.avgDurationMs()).isEqualTo(15_000L);
        assertThat(res.unknownRuns()).isEqualTo(2);
        assertThat(res.totalInvocations()).isEqualTo(5);
        assertThat(res.unknownInvocations()).isEqualTo(1);
    }

    private SysRole role(String code) {
        SysRole role = new SysRole();
        role.setCode(code);
        return role;
    }
}

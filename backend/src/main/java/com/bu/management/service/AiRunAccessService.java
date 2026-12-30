package com.bu.management.service;

import com.bu.management.constant.PositionRoles;
import com.bu.management.entity.AiRun;
import com.bu.management.entity.SysRole;
import com.bu.management.mapper.AiRunMapper;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

/**
 * AI 运行面的读取准入。
 *
 * <p>列表和详情共用同一套范围：范围先在 SQL 内收窄，再执行最近 50 条限制；
 * controller 只拿得到范围内的 run，无权与不存在对调用方返回相同结果。
 * 项目准入沿用 {@link ProjectFactAccessGuard} 的口径（管理角色 / 项目负责人 /
 * project_member / {@code project:manage}），但这里不按项目逐条回查后在 Java 过滤。
 *
 * @author BU Team
 * @since 2026-11-29
 */
@Service
@RequiredArgsConstructor
public class AiRunAccessService {

    private final AiRunMapper runMapper;

    private final SysRoleService sysRoleService;

    /** 列表：最近 50 条，projectId/status 只收窄，不扩大范围。 */
    public List<AiRun> listVisible(Long userId, Long projectId, String status) {
        return listVisible(userId, projectId, status, null, null);
    }

    /** 列表可再按 kind/bizDate 收窄；授权范围仍由同一 SQL 先限定。 */
    public List<AiRun> listVisible(Long userId, Long projectId, String status, String kind,
                                   LocalDate bizDate) {
        Scope scope = scopeOf(userId);
        String statusFilter = StringUtils.hasText(status) ? status : null;
        String kindFilter = StringUtils.hasText(kind) ? kind : null;
        return runMapper.selectVisibleRuns(userId, projectId, statusFilter, kindFilter, bizDate,
                scope.globalAdmin(), scope.projectManage());
    }

    public static final int MIN_METRIC_DAYS = 1;
    public static final int MAX_METRIC_DAYS = 90;

    /** 运行面零新表指标聚合响应。 */
    public record RunMetrics(
            int days,
            int totalRuns,
            int succeededRuns,
            int partialRuns,
            int failedRuns,
            int cancelledRuns,
            int runningRuns,
            int waitingHumanRuns,
            int unknownRuns,
            Double completionRate,
            Long avgDurationMs,
            int totalInvocations,
            int unknownInvocations) {
    }

    /** 详情：先按同一范围判定 run 是否可见；null 表示不存在或无权访问。 */
    public AiRun findVisible(Long userId, Long id) {
        Scope scope = scopeOf(userId);
        return runMapper.selectVisibleRunById(id, userId,
                scope.globalAdmin(), scope.projectManage());
    }

    /**
     * 指标聚合：复用 {@link #listVisible} 完全相同的可见范围，projectId 只收窄不扩大，
     * 无权指定某项目时按 0 统计返回，不泄露无权项目运行数。
     */
    public RunMetrics aggregateMetrics(Long userId, Long projectId, int days) {
        int safeDays = clampDays(days);
        LocalDateTime since = LocalDateTime.now().minusDays(safeDays);
        Scope scope = scopeOf(userId);
        AiRunMapper.RunMetricsSummaryRow summary = runMapper.selectVisibleRunMetrics(
                userId, projectId, since, scope.globalAdmin(), scope.projectManage());
        if (summary == null || toInt(summary.getTotalRuns()) == 0) {
            return new RunMetrics(safeDays, 0, 0, 0, 0, 0, 0, 0, 0, null, null, 0, 0);
        }

        int totalRuns = toInt(summary.getTotalRuns());
        int succeededRuns = toInt(summary.getSucceededRuns());
        int partialRuns = toInt(summary.getPartialRuns());
        int failedRuns = toInt(summary.getFailedRuns());
        int cancelledRuns = toInt(summary.getCancelledRuns());
        int runningRuns = toInt(summary.getRunningRuns());
        int waitingHumanRuns = toInt(summary.getWaitingHumanRuns());
        int unknownRuns = toInt(summary.getUnknownRuns());

        int terminalCount = succeededRuns + partialRuns + failedRuns + cancelledRuns;
        Double completionRate = terminalCount == 0
                ? null
                : (double) (succeededRuns + partialRuns) / terminalCount;

        List<AiRun> durationRows = runMapper.selectVisibleRunDurations(
                userId, projectId, since, scope.globalAdmin(), scope.projectManage());
        Long avgDurationMs = computeAvgDurationMs(durationRows);

        AiRunMapper.InvocationMetricsRow invSummary = runMapper.selectVisibleInvocationMetrics(
                userId, projectId, since, scope.globalAdmin(), scope.projectManage());
        int totalInvocations = invSummary == null ? 0 : toInt(invSummary.getTotalInvocations());
        int unknownInvocations = invSummary == null ? 0 : toInt(invSummary.getUnknownInvocations());

        return new RunMetrics(safeDays, totalRuns, succeededRuns, partialRuns, failedRuns,
                cancelledRuns, runningRuns, waitingHumanRuns, unknownRuns, completionRate,
                avgDurationMs, totalInvocations, unknownInvocations);
    }

    static int clampDays(int days) {
        return Math.max(MIN_METRIC_DAYS, Math.min(MAX_METRIC_DAYS, days));
    }

    private static Long computeAvgDurationMs(List<AiRun> durationRows) {
        if (durationRows == null || durationRows.isEmpty()) {
            return null;
        }
        long totalMs = 0L;
        int validCount = 0;
        for (AiRun row : durationRows) {
            if (row == null || row.getStartedAt() == null || row.getFinishedAt() == null) {
                continue;
            }
            long ms = Duration.between(row.getStartedAt(), row.getFinishedAt()).toMillis();
            if (ms >= 0L) {
                totalMs += ms;
                validCount++;
            }
        }
        return validCount == 0 ? null : Math.round((double) totalMs / validCount);
    }

    private static int toInt(Long value) {
        if (value == null || value <= 0L) {
            return 0;
        }
        return value > Integer.MAX_VALUE ? Integer.MAX_VALUE : value.intValue();
    }

    private Scope scopeOf(Long userId) {
        return new Scope(isGlobalAdmin(userId), hasProjectManage(userId));
    }

    private boolean isGlobalAdmin(Long userId) {
        if (userId == null) {
            return false;
        }
        List<SysRole> roles = sysRoleService.getRolesByUserId(userId);
        return roles != null && roles.stream()
                .map(SysRole::getCode)
                .anyMatch(PositionRoles::isAdminRole);
    }

    private boolean hasProjectManage(Long userId) {
        if (userId == null) {
            return false;
        }
        List<String> permissions = sysRoleService.getPermissionCodesByUserId(userId);
        return permissions != null
                && permissions.contains(ProjectFactAccessGuard.PERMISSION_PROJECT_MANAGE);
    }

    private record Scope(boolean globalAdmin, boolean projectManage) {
    }
}

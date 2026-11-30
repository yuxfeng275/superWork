package com.bu.management.service;

import com.bu.management.constant.PositionRoles;
import com.bu.management.entity.AiRun;
import com.bu.management.entity.SysRole;
import com.bu.management.mapper.AiRunMapper;
import java.time.LocalDate;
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

    /** 详情：先按同一范围判定 run 是否可见；null 表示不存在或无权访问。 */
    public AiRun findVisible(Long userId, Long id) {
        Scope scope = scopeOf(userId);
        return runMapper.selectVisibleRunById(id, userId,
                scope.globalAdmin(), scope.projectManage());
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

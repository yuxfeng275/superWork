package com.bu.management.orchestration;

import com.bu.management.constant.PositionRoles;
import com.bu.management.entity.Project;
import com.bu.management.entity.SysRole;
import com.bu.management.entity.User;
import com.bu.management.mapper.ProjectMapper;
import com.bu.management.mapper.UserMapper;
import com.bu.management.service.DataPermissionService;
import com.bu.management.service.SysRoleService;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

/**
 * 夜间批执行人的唯一授权口径：手动/定时入口与工具执行上下文共用。
 *
 * <p>只校验「执行成员」：启用、现行有效角色非空且不含全局管理角色、项目成员或负责人。
 * 发起人授权、run/node 状态不在这里；调用方各自补齐，避免复制角色/项目规则。
 */
@Service
@RequiredArgsConstructor
public class NightRunTargetValidator {

    public record TargetCheck(boolean allowed, int errorCode, String message) {
        static TargetCheck allow() {
            return new TargetCheck(true, 200, "success");
        }

        static TargetCheck deny(int errorCode, String message) {
            return new TargetCheck(false, errorCode, message);
        }
    }

    private final ProjectMapper projectMapper;
    private final UserMapper userMapper;
    private final SysRoleService sysRoleService;
    private final DataPermissionService dataPermissionService;

    public TargetCheck validate(Long userId, Long projectId, User preloadedUser) {
        Project project = projectMapper.selectById(projectId);
        if (project == null) {
            return TargetCheck.deny(400, "项目不存在");
        }
        User owner = preloadedUser != null ? preloadedUser : userMapper.selectById(userId);
        if (owner == null) {
            return TargetCheck.deny(400, "执行成员不存在");
        }
        if (!Integer.valueOf(1).equals(owner.getStatus())) {
            return TargetCheck.deny(400, "执行成员已禁用");
        }
        if (StringUtils.hasText(owner.getRole()) && PositionRoles.isAdminRole(owner.getRole())) {
            return TargetCheck.deny(400, "执行成员不能是管理员账号");
        }
        List<SysRole> effectiveRoles = sysRoleService.getRolesByUserId(owner.getId());
        if (effectiveRoles == null || effectiveRoles.isEmpty()) {
            return TargetCheck.deny(400, "执行成员没有有效角色");
        }
        if (effectiveRoles.stream().map(SysRole::getCode).anyMatch(PositionRoles::isAdminRole)) {
            return TargetCheck.deny(400, "执行成员不能是管理员账号");
        }
        boolean manager = userId != null && userId.equals(project.getManagerId());
        if (!manager && !dataPermissionService.isProjectMember(userId, projectId)) {
            return TargetCheck.deny(400, "执行成员不是该项目成员或负责人");
        }
        return TargetCheck.allow();
    }
}

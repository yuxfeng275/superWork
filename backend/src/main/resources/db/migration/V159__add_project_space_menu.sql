-- ====================================
-- V159: 独立一级功能「项目空间」（/project-space）菜单与零越权授权
-- 1) 在「工作」（path='/sec-work'，兜底 id=21）下幂等挂载「项目空间」（sort_order=1）；
-- 2) 仅向已拥有 /home 或 /projects 菜单权限的角色幂等授予 /project-space；
-- 3) 同步确保对应角色拥有父目录 /sec-work，避免侧边栏隐藏。
-- 0 张新业务表，不修改或删除任何存量业务表。
-- ====================================

SET @sec_work_id = COALESCE(
    (SELECT id FROM sys_menu WHERE path = '/sec-work' ORDER BY id ASC LIMIT 1),
    21
);

INSERT INTO sys_menu (parent_id, name, icon, path, component, sort_order, visible, status)
SELECT @sec_work_id, '项目空间', 'Folder', '/project-space', 'ProjectSpaceView', 1, 1, 1
FROM dual
WHERE NOT EXISTS (SELECT 1 FROM sys_menu WHERE path = '/project-space');

SET @project_space_menu_id = (
    SELECT id FROM sys_menu WHERE path = '/project-space' ORDER BY id ASC LIMIT 1
);

UPDATE sys_menu
SET parent_id = @sec_work_id,
    name = '项目空间',
    icon = 'Folder',
    component = 'ProjectSpaceView',
    sort_order = 1,
    visible = 1,
    status = 1
WHERE @project_space_menu_id IS NOT NULL
  AND id = @project_space_menu_id;

-- 仅向已拥有 /home 或 /projects 菜单权限的角色幂等授权（零越权）
INSERT IGNORE INTO sys_role_menu (role_id, menu_id)
SELECT DISTINCT rm.role_id, @project_space_menu_id
FROM sys_role_menu rm
JOIN sys_menu m ON m.id = rm.menu_id
WHERE @project_space_menu_id IS NOT NULL
  AND m.path IN ('/home', '/projects')
  AND NOT EXISTS (
      SELECT 1 FROM sys_role_menu existing
      WHERE existing.role_id = rm.role_id
        AND existing.menu_id = @project_space_menu_id
  );

-- 同步补授「工作」父目录节点，防止侧边栏因缺父节点而隐藏 /project-space
INSERT IGNORE INTO sys_role_menu (role_id, menu_id)
SELECT DISTINCT rm.role_id, @sec_work_id
FROM sys_role_menu rm
WHERE @sec_work_id IS NOT NULL
  AND @project_space_menu_id IS NOT NULL
  AND rm.menu_id = @project_space_menu_id
  AND NOT EXISTS (
      SELECT 1 FROM sys_role_menu existing
      WHERE existing.role_id = rm.role_id
        AND existing.menu_id = @sec_work_id
  );

-- ====================================
-- V161: 新建顶级一级菜单分组「AI 交付」（/sec-delivery），迁入项目空间、需求交付与 AI 运行记录
-- 1) 幂等创建/更新顶级目录「AI 交付」（parent_id=0, path='/sec-delivery', icon='BranchesOutlined', sort_order=3）；
-- 2) 将 /project-space（sort_order=1）、/delivery（sort_order=2）、/ai-runs（sort_order=3）迁移到「AI 交付」下，
--    仅更新 parent_id 与 sort_order，保留原 id、名称、路径、图标与既有子菜单授权；
-- 3) 零越权父菜单授权：仅向已拥有 /project-space、/delivery 或 /ai-runs 任一菜单权限的角色
--    幂等补授 /sec-delivery，绝不向其他角色新授子菜单权限，也不删除既有 /sec-work 授权。
-- 全程使用会话变量规避 MySQL Error 1093，支持重复执行，兼容 MySQL 8。
-- ====================================

-- 1. 幂等插入或更新顶级菜单「AI 交付」
INSERT INTO sys_menu (parent_id, name, icon, path, component, sort_order, visible, status)
SELECT 0, 'AI 交付', 'BranchesOutlined', '/sec-delivery', NULL, 3, 1, 1
FROM dual
WHERE NOT EXISTS (SELECT 1 FROM sys_menu WHERE path = '/sec-delivery');

SET @sec_delivery_id = (
    SELECT id FROM sys_menu
    WHERE path = '/sec-delivery'
    ORDER BY id ASC
    LIMIT 1
);

UPDATE sys_menu
SET parent_id = 0,
    name = 'AI 交付',
    icon = 'BranchesOutlined',
    component = NULL,
    sort_order = 3,
    visible = 1,
    status = 1
WHERE @sec_delivery_id IS NOT NULL
  AND id = @sec_delivery_id;

-- 2. 解析 3 个待迁移子菜单 ID（保留原 id 与既有 sys_role_menu 授权）
SET @project_space_menu_id = (
    SELECT id FROM sys_menu
    WHERE path = '/project-space'
    ORDER BY id ASC
    LIMIT 1
);

SET @delivery_menu_id = (
    SELECT id FROM sys_menu
    WHERE path = '/delivery'
    ORDER BY id ASC
    LIMIT 1
);

SET @ai_runs_menu_id = (
    SELECT id FROM sys_menu
    WHERE path = '/ai-runs'
    ORDER BY id ASC
    LIMIT 1
);

-- 3. 仅更新 parent_id 与 sort_order，不改名、不改路径、不改图标、不碰任何老菜单
UPDATE sys_menu
SET parent_id = @sec_delivery_id,
    sort_order = 1
WHERE @sec_delivery_id IS NOT NULL
  AND @project_space_menu_id IS NOT NULL
  AND id = @project_space_menu_id;

UPDATE sys_menu
SET parent_id = @sec_delivery_id,
    sort_order = 2
WHERE @sec_delivery_id IS NOT NULL
  AND @delivery_menu_id IS NOT NULL
  AND id = @delivery_menu_id;

UPDATE sys_menu
SET parent_id = @sec_delivery_id,
    sort_order = 3
WHERE @sec_delivery_id IS NOT NULL
  AND @ai_runs_menu_id IS NOT NULL
  AND id = @ai_runs_menu_id;

-- 4. 零越权父菜单授权：仅向已拥有 3 个子菜单中任一项的角色补授 /sec-delivery
INSERT IGNORE INTO sys_role_menu (role_id, menu_id)
SELECT DISTINCT rm.role_id, @sec_delivery_id
FROM sys_role_menu rm
JOIN sys_menu m ON m.id = rm.menu_id
WHERE @sec_delivery_id IS NOT NULL
  AND m.path IN ('/project-space', '/delivery', '/ai-runs')
  AND NOT EXISTS (
      SELECT 1 FROM sys_role_menu existing
      WHERE existing.role_id = rm.role_id
        AND existing.menu_id = @sec_delivery_id
  );

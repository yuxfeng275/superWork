-- ====================================
-- V156: 将顶级菜单「基础」和「知识库」归入「系统」下
-- 1) 「基础」（原 path=/base）移至「系统」下：path=''（与同级分组「权限与人员」「系统配置」一致），sort_order=3；
-- 2) 「知识库」（path=/knowledge）移至「系统」下：sort_order=108（紧跟「数据集成中心」107 之后）；
-- 3) 权限防丢失（零越权）：为已拥有「基础」「知识库」或基础子菜单（/business-lines、/projects、/customers）
--    授权但尚未拥有「系统」父目录授权的角色，仅幂等补授「系统」父目录节点，绝不授予任何系统管理子页面。
-- ====================================

-- 1. 解析目标菜单 ID（使用会话变量规避 MySQL Error 1093，并兼容二次幂等执行）
SET @system_menu_id = (
    SELECT id FROM sys_menu
    WHERE path = '/system' AND parent_id = 0
    ORDER BY id ASC
    LIMIT 1
);

SET @base_menu_id = COALESCE(
    (SELECT id FROM sys_menu WHERE path = '/base' ORDER BY id ASC LIMIT 1),
    (SELECT parent_id FROM sys_menu WHERE path = '/business-lines' AND parent_id > 0 ORDER BY id ASC LIMIT 1),
    (SELECT id FROM sys_menu WHERE parent_id = @system_menu_id AND COALESCE(path, '') = '' AND name IN ('基础', '基础数据', '基础分类') ORDER BY id ASC LIMIT 1)
);

SET @knowledge_menu_id = (
    SELECT id FROM sys_menu
    WHERE path = '/knowledge'
    ORDER BY id ASC
    LIMIT 1
);

-- 2. 将「基础」归入「系统」下作为二级分组（排在「权限与人员」1、「系统配置」2 之后）
UPDATE sys_menu
SET parent_id = @system_menu_id,
    path = '',
    sort_order = 3
WHERE @system_menu_id IS NOT NULL
  AND @base_menu_id IS NOT NULL
  AND id = @base_menu_id;

-- 3. 将「知识库」归入「系统」下作为二级单页项（排在「数据集成中心」107 之后）
UPDATE sys_menu
SET parent_id = @system_menu_id,
    sort_order = 108
WHERE @system_menu_id IS NOT NULL
  AND @knowledge_menu_id IS NOT NULL
  AND id = @knowledge_menu_id;

-- 4. 权限同步：仅补授「系统」父目录节点，确保普通角色仍可在「系统」下访问「基础」与「知识库」，且不越权看到系统管理子页
INSERT IGNORE INTO sys_role_menu (role_id, menu_id)
SELECT DISTINCT rm.role_id, @system_menu_id
FROM sys_role_menu rm
JOIN sys_menu m ON m.id = rm.menu_id
WHERE @system_menu_id IS NOT NULL
  AND (
      (@base_menu_id IS NOT NULL AND m.id = @base_menu_id)
      OR (@knowledge_menu_id IS NOT NULL AND m.id = @knowledge_menu_id)
      OR m.path IN ('/business-lines', '/projects', '/customers')
  )
  AND NOT EXISTS (
      SELECT 1 FROM sys_role_menu existing
      WHERE existing.role_id = rm.role_id
        AND existing.menu_id = @system_menu_id
  );

-- ====================================
-- V163: 将「知识库」（/knowledge）从「系统」移入顶级一级菜单「AI 交付」（/sec-delivery）
-- 1) 仅更新 /knowledge 的 parent_id = @sec_delivery_id、sort_order = 4，
--    保留原 id、name、icon、path、component、visible、status 与既有 sys_role_menu 授权；
-- 2) 不修改 /system 或其他子菜单；
-- 3) 零越权父菜单授权：仅向已拥有 /knowledge 菜单权限但尚未拥有 /sec-delivery 的角色
--    幂等补授 /sec-delivery，绝不新授子菜单权限，也不删除既有 /system 授权。
-- 全程使用会话变量规避 MySQL Error 1093，支持重复执行，兼容 MySQL 8。
-- ====================================

-- 1. 解析目标菜单 ID（使用会话变量规避 MySQL Error 1093，兼容二次幂等执行）
SET @sec_delivery_id = (
    SELECT id FROM sys_menu
    WHERE path = '/sec-delivery'
    ORDER BY id ASC
    LIMIT 1
);

SET @knowledge_menu_id = (
    SELECT id FROM sys_menu
    WHERE path = '/knowledge'
    ORDER BY id ASC
    LIMIT 1
);

-- 2. 将「知识库」归入「AI 交付」下作为第 4 个子菜单（仅更新 parent_id 与 sort_order）
UPDATE sys_menu
SET parent_id = @sec_delivery_id,
    sort_order = 4
WHERE @sec_delivery_id IS NOT NULL
  AND @knowledge_menu_id IS NOT NULL
  AND id = @knowledge_menu_id;

-- 3. 零越权父菜单授权：仅向已拥有 /knowledge 权限且尚未拥有 /sec-delivery 的角色补授 /sec-delivery
INSERT IGNORE INTO sys_role_menu (role_id, menu_id)
SELECT DISTINCT rm.role_id, @sec_delivery_id
FROM sys_role_menu rm
JOIN sys_menu m ON m.id = rm.menu_id
WHERE @sec_delivery_id IS NOT NULL
  AND @knowledge_menu_id IS NOT NULL
  AND m.id = @knowledge_menu_id
  AND NOT EXISTS (
      SELECT 1 FROM sys_role_menu existing
      WHERE existing.role_id = rm.role_id
        AND existing.menu_id = @sec_delivery_id
  );

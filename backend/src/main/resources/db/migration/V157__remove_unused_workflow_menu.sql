-- ====================================
-- V157: 下线「工作流配置」菜单与权限（/system/workflow）
-- 工作流配置为历史空转配置，前端页面、路由及后端 WorkflowConfigController/Service/Mapper 已移除。
-- 仅清理菜单与权限关联记录，不删除 workflow_config 数据表。
-- ====================================

-- 1. 清理角色-权限关联（按权限码及关联菜单匹配，支持重复执行）
DELETE rp FROM sys_role_permission rp
JOIN sys_permission p ON p.id = rp.permission_id
LEFT JOIN sys_menu m ON m.id = p.menu_id
WHERE p.code IN ('system:workflow:list', 'system:workflow:edit')
   OR m.path = '/system/workflow'
   OR m.path LIKE '/system/workflow/%';

-- 2. 清理权限定义
DELETE p FROM sys_permission p
LEFT JOIN sys_menu m ON m.id = p.menu_id
WHERE p.code IN ('system:workflow:list', 'system:workflow:edit')
   OR m.path = '/system/workflow'
   OR m.path LIKE '/system/workflow/%';

-- 3. 清理角色-菜单关联
DELETE rm FROM sys_role_menu rm
JOIN sys_menu m ON m.id = rm.menu_id
WHERE m.path = '/system/workflow'
   OR m.path LIKE '/system/workflow/%';

-- 4. 清理菜单项
DELETE FROM sys_menu
WHERE path = '/system/workflow'
   OR path LIKE '/system/workflow/%';

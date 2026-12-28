-- ====================================
-- V154: 补齐商机与报价模块接口权限码（sys_permission + sys_role_permission）
-- 沿用 V95/V81/V74 幂等模式：
-- 1) 商机与报价读写权限按现有菜单授权（/opportunities、/quotations）同步授予对应角色，避免误伤已有正常用户；
-- 2) 折扣审批/批量重算（quotation:approve）与定价策略/模板管理（quotation:policy:manage）仅授予管理岗位角色。
-- ====================================

INSERT INTO sys_permission (code, name, description, type, menu_id)
SELECT 'opportunity:view', '查看线索商机', '查看线索商机、跟进记录、问句与 AI 教练', 'menu', id
FROM sys_menu WHERE path = '/opportunities'
ON DUPLICATE KEY UPDATE name = VALUES(name), description = VALUES(description), status = 1;

INSERT INTO sys_permission (code, name, description, type, menu_id)
SELECT 'opportunity:manage', '管理线索商机', '创建编辑删除商机、管理跟进记录、确认问句与采纳建议', 'button', id
FROM sys_menu WHERE path = '/opportunities'
ON DUPLICATE KEY UPDATE name = VALUES(name), description = VALUES(description), status = 1;

INSERT INTO sys_permission (code, name, description, type, menu_id)
SELECT 'quotation:view', '查看报价单', '查看报价单、试算、导出及定价策略与模板只读', 'menu', id
FROM sys_menu WHERE path = '/quotations'
ON DUPLICATE KEY UPDATE name = VALUES(name), description = VALUES(description), status = 1;

INSERT INTO sys_permission (code, name, description, type, menu_id)
SELECT 'quotation:edit', '编辑报价单', '创建编辑删除报价单、状态流转、版本方案及发起折扣申请', 'button', id
FROM sys_menu WHERE path = '/quotations'
ON DUPLICATE KEY UPDATE name = VALUES(name), description = VALUES(description), status = 1;

INSERT INTO sys_permission (code, name, description, type, menu_id)
SELECT 'quotation:approve', '审批报价折扣', '审批报价折扣申请与批量重算存量报价单', 'button', id
FROM sys_menu WHERE path = '/quotations'
ON DUPLICATE KEY UPDATE name = VALUES(name), description = VALUES(description), status = 1;

INSERT INTO sys_permission (code, name, description, type, menu_id)
SELECT 'quotation:policy:manage', '管理报价策略与模板', '创建编辑发布归档报价策略、策略项及报价模板', 'button', id
FROM sys_menu WHERE path = '/quotation-policies'
ON DUPLICATE KEY UPDATE name = VALUES(name), description = VALUES(description), status = 1;

-- 1. 商机权限：授予已拥有 /opportunities 菜单授权的角色 + 管理岗位角色
INSERT IGNORE INTO sys_role_permission (role_id, permission_id)
SELECT DISTINCT rm.role_id, p.id
FROM sys_role_menu rm
JOIN sys_menu m ON m.id = rm.menu_id AND m.path = '/opportunities'
JOIN sys_permission p ON p.code IN ('opportunity:view', 'opportunity:manage');

INSERT IGNORE INTO sys_role_permission (role_id, permission_id)
SELECT r.id, p.id
FROM sys_role r
JOIN sys_permission p ON p.code IN ('opportunity:view', 'opportunity:manage')
WHERE r.code IN ('DIRECTOR', 'DEPUTY_DIRECTOR', 'BUSINESS_OWNER', 'EFFECTIVENESS_OWNER', 'BU_ADMIN');

-- 2. 报价单读写权限：授予已拥有 /quotations 菜单授权的角色 + 管理岗位角色
INSERT IGNORE INTO sys_role_permission (role_id, permission_id)
SELECT DISTINCT rm.role_id, p.id
FROM sys_role_menu rm
JOIN sys_menu m ON m.id = rm.menu_id AND m.path = '/quotations'
JOIN sys_permission p ON p.code IN ('quotation:view', 'quotation:edit');

INSERT IGNORE INTO sys_role_permission (role_id, permission_id)
SELECT r.id, p.id
FROM sys_role r
JOIN sys_permission p ON p.code IN ('quotation:view', 'quotation:edit')
WHERE r.code IN ('DIRECTOR', 'DEPUTY_DIRECTOR', 'BUSINESS_OWNER', 'EFFECTIVENESS_OWNER', 'BU_ADMIN');

-- 3. 折扣审批与定价策略/模板管理：仅授予管理岗位角色
INSERT IGNORE INTO sys_role_permission (role_id, permission_id)
SELECT r.id, p.id
FROM sys_role r
JOIN sys_permission p ON p.code IN ('quotation:approve', 'quotation:policy:manage')
WHERE r.code IN ('DIRECTOR', 'DEPUTY_DIRECTOR', 'BUSINESS_OWNER', 'EFFECTIVENESS_OWNER', 'BU_ADMIN');

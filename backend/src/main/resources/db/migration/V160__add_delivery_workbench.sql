-- ====================================
-- V160: 独立一级功能「需求交付工作台」（/delivery & /delivery/:id）
-- 1) 新建轻量主表 ai_delivery_item（零侵入 ai_run / ai_artifact / requirement / bu_key_matter）；
-- 2) 在「工作」（path='/sec-work'，兜底 id=21）下幂等挂载「需求交付」（sort_order=2）；
-- 3) 仅向已拥有 /home 或 /projects 菜单权限的角色幂等授予 /delivery 并补授 /sec-work（零越权）。
-- ====================================

CREATE TABLE IF NOT EXISTS ai_delivery_item (
    id                    BIGINT AUTO_INCREMENT PRIMARY KEY,
    item_no               VARCHAR(32)  NOT NULL,
    project_id            BIGINT       NOT NULL,
    title                 VARCHAR(200) NOT NULL,
    description           TEXT         NULL,
    template_code         VARCHAR(32)  NOT NULL DEFAULT 'CODE_BACKEND',
    stage                 VARCHAR(32)  NOT NULL DEFAULT 'DRAFT',
    owner_user_id         BIGINT       NOT NULL,
    approver_user_id      BIGINT       NULL,
    repo_id               BIGINT       NULL,
    bound_fact_ids_json   TEXT         NULL,
    spec_json             MEDIUMTEXT   NULL,
    clarify_messages_json MEDIUMTEXT   NULL,
    plan_versions_json    MEDIUMTEXT   NULL,
    rounds_json           MEDIUMTEXT   NULL,
    current_round         INT          NOT NULL DEFAULT 1,
    current_run_id        BIGINT       NULL,
    accepted_artifact_id  BIGINT       NULL,
    written_fact_id       BIGINT       NULL,
    pr_merged_confirmed   TINYINT(1)   NOT NULL DEFAULT 0,
    writeback_title       VARCHAR(200) NULL,
    writeback_summary     TEXT         NULL,
    writeback_visibility  VARCHAR(32)  NOT NULL DEFAULT 'PROJECT',
    doc_delivery_json     MEDIUMTEXT   NULL,
    audit_log_json        MEDIUMTEXT   NULL,
    version               INT          NOT NULL DEFAULT 0,
    created_at            DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at            DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    UNIQUE KEY uk_ai_delivery_item_no (item_no),
    INDEX idx_ai_delivery_project_stage (project_id, stage, updated_at),
    INDEX idx_ai_delivery_owner_stage (owner_user_id, stage),
    INDEX idx_ai_delivery_current_run (current_run_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

SET @sec_work_id = COALESCE(
    (SELECT id FROM sys_menu WHERE path = '/sec-work' ORDER BY id ASC LIMIT 1),
    21
);

INSERT INTO sys_menu (parent_id, name, icon, path, component, sort_order, visible, status)
SELECT @sec_work_id, '需求交付', 'BranchesOutlined', '/delivery', 'DeliveryWorkbenchView', 2, 1, 1
FROM dual
WHERE NOT EXISTS (SELECT 1 FROM sys_menu WHERE path = '/delivery');

SET @delivery_menu_id = (
    SELECT id FROM sys_menu WHERE path = '/delivery' ORDER BY id ASC LIMIT 1
);

UPDATE sys_menu
SET parent_id = @sec_work_id,
    name = '需求交付',
    icon = 'BranchesOutlined',
    component = 'DeliveryWorkbenchView',
    sort_order = 2,
    visible = 1,
    status = 1
WHERE @delivery_menu_id IS NOT NULL
  AND id = @delivery_menu_id;

-- 仅向已拥有 /home 或 /projects 菜单权限的角色幂等授权（零越权）
INSERT IGNORE INTO sys_role_menu (role_id, menu_id)
SELECT DISTINCT rm.role_id, @delivery_menu_id
FROM sys_role_menu rm
JOIN sys_menu m ON m.id = rm.menu_id
WHERE @delivery_menu_id IS NOT NULL
  AND m.path IN ('/home', '/projects')
  AND NOT EXISTS (
      SELECT 1 FROM sys_role_menu existing
      WHERE existing.role_id = rm.role_id
        AND existing.menu_id = @delivery_menu_id
  );

-- 同步补授「工作」父目录节点，防止侧边栏因缺父节点而隐藏 /delivery
INSERT IGNORE INTO sys_role_menu (role_id, menu_id)
SELECT DISTINCT rm.role_id, @sec_work_id
FROM sys_role_menu rm
WHERE @sec_work_id IS NOT NULL
  AND @delivery_menu_id IS NOT NULL
  AND rm.menu_id = @delivery_menu_id
  AND NOT EXISTS (
      SELECT 1 FROM sys_role_menu existing
      WHERE existing.role_id = rm.role_id
        AND existing.menu_id = @sec_work_id
  );

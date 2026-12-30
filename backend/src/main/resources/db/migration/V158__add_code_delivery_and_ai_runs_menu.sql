-- ====================================
-- V158: 双轨 P0 —— 云端编码交付字段 + LoopForge 仓库映射 + 「AI 运行记录」菜单
-- 1) ai_artifact 扩展 run_id / node_id / attempt / mr_url / commit_sha / test_summary 与 idx_ai_artifact_run_id；
-- 2) project_git_repo 扩展 loopforge_project_id / loopforge_repository_id / loopforge_workflow_id；
-- 3) 将 /ai-runs 挂到「工作」（path='/sec-work'）下作为可见菜单并向拥有 /home 或 /projects 权限的角色幂等授权。
-- 全程幂等，支持重复执行，不 DROP 任何表。
-- ====================================

-- 1. ai_artifact 扩展列
SET @sql = (
    SELECT IF(
        EXISTS(
            SELECT 1 FROM information_schema.COLUMNS
            WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'ai_artifact' AND COLUMN_NAME = 'run_id'
        ),
        'SELECT 1',
        'ALTER TABLE ai_artifact ADD COLUMN run_id BIGINT NULL COMMENT ''关联 ai_run.id'' AFTER task_id'
    )
);
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = (
    SELECT IF(
        EXISTS(
            SELECT 1 FROM information_schema.COLUMNS
            WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'ai_artifact' AND COLUMN_NAME = 'node_id'
        ),
        'SELECT 1',
        'ALTER TABLE ai_artifact ADD COLUMN node_id BIGINT NULL COMMENT ''关联 ai_run_node.id'' AFTER run_id'
    )
);
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = (
    SELECT IF(
        EXISTS(
            SELECT 1 FROM information_schema.COLUMNS
            WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'ai_artifact' AND COLUMN_NAME = 'attempt'
        ),
        'SELECT 1',
        'ALTER TABLE ai_artifact ADD COLUMN attempt INT NULL COMMENT ''产出时的节点尝试次'' AFTER node_id'
    )
);
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = (
    SELECT IF(
        EXISTS(
            SELECT 1 FROM information_schema.COLUMNS
            WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'ai_artifact' AND COLUMN_NAME = 'mr_url'
        ),
        'SELECT 1',
        'ALTER TABLE ai_artifact ADD COLUMN mr_url VARCHAR(500) NULL COMMENT ''Draft PR/MR 链接'' AFTER branch'
    )
);
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = (
    SELECT IF(
        EXISTS(
            SELECT 1 FROM information_schema.COLUMNS
            WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'ai_artifact' AND COLUMN_NAME = 'commit_sha'
        ),
        'SELECT 1',
        'ALTER TABLE ai_artifact ADD COLUMN commit_sha VARCHAR(64) NULL COMMENT ''最新提交 SHA'' AFTER mr_url'
    )
);
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = (
    SELECT IF(
        EXISTS(
            SELECT 1 FROM information_schema.COLUMNS
            WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'ai_artifact' AND COLUMN_NAME = 'test_summary'
        ),
        'SELECT 1',
        'ALTER TABLE ai_artifact ADD COLUMN test_summary TEXT NULL COMMENT ''单测/验证摘要'' AFTER commit_sha'
    )
);
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = (
    SELECT IF(
        EXISTS(
            SELECT 1 FROM information_schema.STATISTICS
            WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'ai_artifact' AND INDEX_NAME = 'idx_ai_artifact_run_id'
        ),
        'SELECT 1',
        'ALTER TABLE ai_artifact ADD INDEX idx_ai_artifact_run_id (run_id)'
    )
);
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

-- 2. project_git_repo 扩展 LoopForge 映射列（不存明文密钥）
SET @sql = (
    SELECT IF(
        EXISTS(
            SELECT 1 FROM information_schema.COLUMNS
            WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'project_git_repo' AND COLUMN_NAME = 'loopforge_project_id'
        ),
        'SELECT 1',
        'ALTER TABLE project_git_repo ADD COLUMN loopforge_project_id VARCHAR(128) NULL COMMENT ''LoopForge 项目 ID'' AFTER credential_ref'
    )
);
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = (
    SELECT IF(
        EXISTS(
            SELECT 1 FROM information_schema.COLUMNS
            WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'project_git_repo' AND COLUMN_NAME = 'loopforge_repository_id'
        ),
        'SELECT 1',
        'ALTER TABLE project_git_repo ADD COLUMN loopforge_repository_id VARCHAR(128) NULL COMMENT ''LoopForge 仓库 ID'' AFTER loopforge_project_id'
    )
);
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = (
    SELECT IF(
        EXISTS(
            SELECT 1 FROM information_schema.COLUMNS
            WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'project_git_repo' AND COLUMN_NAME = 'loopforge_workflow_id'
        ),
        'SELECT 1',
        'ALTER TABLE project_git_repo ADD COLUMN loopforge_workflow_id VARCHAR(128) NULL COMMENT ''LoopForge 工作流 ID（可选）'' AFTER loopforge_repository_id'
    )
);
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

-- 3. sys_menu 挂载「AI 运行记录」（/ai-runs）到「工作」（path='/sec-work'，兜底 id=21）
SET @sec_work_id = COALESCE(
    (SELECT id FROM sys_menu WHERE path = '/sec-work' ORDER BY id ASC LIMIT 1),
    21
);

INSERT INTO sys_menu (parent_id, name, icon, path, component, sort_order, visible, status)
SELECT @sec_work_id, 'AI 运行记录', 'BranchesOutlined', '/ai-runs', 'AiRunsView', 9, 1, 1
FROM dual
WHERE NOT EXISTS (SELECT 1 FROM sys_menu WHERE path = '/ai-runs');

SET @ai_runs_menu_id = (
    SELECT id FROM sys_menu WHERE path = '/ai-runs' ORDER BY id ASC LIMIT 1
);

UPDATE sys_menu
SET parent_id = @sec_work_id,
    name = 'AI 运行记录',
    icon = 'BranchesOutlined',
    sort_order = 9,
    visible = 1,
    status = 1
WHERE @ai_runs_menu_id IS NOT NULL
  AND id = @ai_runs_menu_id;

-- 4. 幂等向拥有 /home 或 /projects 权限的角色授予「AI 运行记录」菜单（零越权）
INSERT IGNORE INTO sys_role_menu (role_id, menu_id)
SELECT DISTINCT rm.role_id, @ai_runs_menu_id
FROM sys_role_menu rm
JOIN sys_menu m ON m.id = rm.menu_id
WHERE @ai_runs_menu_id IS NOT NULL
  AND m.path IN ('/home', '/projects')
  AND NOT EXISTS (
      SELECT 1 FROM sys_role_menu existing
      WHERE existing.role_id = rm.role_id
        AND existing.menu_id = @ai_runs_menu_id
  );

-- 5. 同步补授「工作」父目录节点（参照 V156 写法，防止侧边栏因缺父节点而隐藏 /ai-runs）
INSERT IGNORE INTO sys_role_menu (role_id, menu_id)
SELECT DISTINCT rm.role_id, @sec_work_id
FROM sys_role_menu rm
WHERE @sec_work_id IS NOT NULL
  AND @ai_runs_menu_id IS NOT NULL
  AND rm.menu_id = @ai_runs_menu_id
  AND NOT EXISTS (
      SELECT 1 FROM sys_role_menu existing
      WHERE existing.role_id = rm.role_id
        AND existing.menu_id = @sec_work_id
  );

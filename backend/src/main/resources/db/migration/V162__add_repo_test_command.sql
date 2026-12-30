-- ====================================
-- V162: project_git_repo 补充可选验证命令字段 test_command
-- 说明：仅新增可选列，保留历史 loopforge_* 列不删，确保历史数据与兼容层安全。
-- 全程幂等，支持重复执行，不 DROP 任何表或列。
-- ====================================

SET @sql = (
    SELECT IF(
        EXISTS(
            SELECT 1 FROM information_schema.COLUMNS
            WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'project_git_repo' AND COLUMN_NAME = 'test_command'
        ),
        'SELECT 1',
        'ALTER TABLE project_git_repo ADD COLUMN test_command VARCHAR(500) NULL COMMENT ''可选验证命令（如 npm test）'' AFTER work_dir'
    )
);
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

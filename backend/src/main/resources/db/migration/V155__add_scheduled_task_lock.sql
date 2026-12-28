-- ====================================
-- V155: 定时任务轻量分布式锁表（多实例防重跑）
-- 零新增依赖，通过 MySQL 主键原子抢锁 + 过期租约接管保护全部 @Scheduled 入口。
-- ====================================

CREATE TABLE IF NOT EXISTS scheduled_task_lock (
    task_key     VARCHAR(128) NOT NULL COMMENT '定时任务唯一标识',
    locked_by    VARCHAR(128) NOT NULL COMMENT '持锁节点标识（hostname:pid:uuid）',
    locked_until DATETIME(3)  NOT NULL COMMENT '租约过期时间（UTC）',
    updated_at   DATETIME(3)  NOT NULL COMMENT '最近更新时间（UTC）',
    PRIMARY KEY (task_key),
    KEY idx_scheduled_task_lock_until (locked_until)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT = '定时任务轻量分布式锁';

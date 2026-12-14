-- 大事儿到期企微群聊提醒：发送记录表与系统配置项
CREATE TABLE IF NOT EXISTS bu_key_matter_reminder_log (
    id BIGINT PRIMARY KEY AUTO_INCREMENT,
    key_matter_id BIGINT NOT NULL,
    reminder_type VARCHAR(24) NOT NULL COMMENT 'ONE_DAY_BEFORE=完成前1天, DUE_TODAY=完成当天',
    target_date DATE NOT NULL COMMENT '提醒对应的计划完成日期',
    status VARCHAR(16) NOT NULL COMMENT 'SENT / FAILED',
    mentioned_targets VARCHAR(255) NULL COMMENT '艾特目标（企微userid或手机号摘要）',
    error_message VARCHAR(500) NULL,
    sent_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE KEY uk_key_matter_reminder (key_matter_id, reminder_type, target_date),
    INDEX idx_key_matter_reminder_sent_at (sent_at),
    CONSTRAINT fk_key_matter_reminder_matter
        FOREIGN KEY (key_matter_id) REFERENCES bu_key_matter(id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='大事儿到期企微群提醒记录';

INSERT INTO system_config_item (
    group_code, group_name, group_description,
    config_key, config_name, config_description,
    value_type, config_value, is_sensitive, is_required, sort_order, status
)
VALUES
    ('key-matter-reminder', '大事儿到期提醒', '在企业微信群聊中于计划完成前 1 天与完成当天艾特负责人提醒',
     'enabled', '启用企微群提醒', '开启后将按设定时间自动推送大事儿到期提醒到企业微信群',
     'BOOLEAN', 'false', 0, 0, 10, 1),
    ('key-matter-reminder', '大事儿到期提醒', '在企业微信群聊中于计划完成前 1 天与完成当天艾特负责人提醒',
     'webhook-url', '企微群机器人 Webhook', '企业微信群聊机器人的 Webhook 地址（支持群聊艾特）',
     'PASSWORD', NULL, 1, 0, 20, 1),
    ('key-matter-reminder', '大事儿到期提醒', '在企业微信群聊中于计划完成前 1 天与完成当天艾特负责人提醒',
     'remind-hour', '每天提醒时间（小时）', '每天整点触发提醒的小时数（0-23，北京时间），默认 9 点',
     'NUMBER', '9', 0, 0, 30, 1),
    ('key-matter-reminder', '大事儿到期提醒', '在企业微信群聊中于计划完成前 1 天与完成当天艾特负责人提醒',
     'mention-participants', '同时艾特参与人', '关闭时仅艾特事项负责人；开启后同时艾特参与人',
     'BOOLEAN', 'false', 0, 0, 40, 1)
ON DUPLICATE KEY UPDATE
    group_name = VALUES(group_name),
    group_description = VALUES(group_description),
    config_name = VALUES(config_name),
    config_description = VALUES(config_description),
    value_type = VALUES(value_type),
    is_sensitive = VALUES(is_sensitive),
    is_required = VALUES(is_required),
    sort_order = VALUES(sort_order),
    status = 1;

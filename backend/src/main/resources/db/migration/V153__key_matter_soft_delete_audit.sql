-- 大事儿支持创建人软删除并留痕（保留原事项及周进展，不物理删行）
ALTER TABLE bu_key_matter
    ADD COLUMN deleted_at DATETIME NULL COMMENT '删除时间（软删除留痕）' AFTER updated_at,
    ADD COLUMN deleted_by BIGINT NULL COMMENT '删除人用户 ID' AFTER deleted_at,
    ADD COLUMN delete_reason VARCHAR(500) NULL COMMENT '删除原因' AFTER deleted_by,
    ADD INDEX idx_bu_key_matter_deleted_at (deleted_at);

package com.bu.management.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import java.time.LocalDateTime;
import lombok.Data;

/**
 * 需求交付工作台主表实体（独立轻量工作事项，不侵入旧云效 requirement 与 bu_key_matter 表）。
 *
 * <p>承载 7 阶段全生命周期：DRAFT → CLARIFYING → PLANNING → WAITING_APPROVAL → EXECUTING →
 * IN_ACCEPTANCE → CLOSED / ABANDONED，并通过 {@code version} 实现乐观锁并发控制。
 */
@Data
@TableName("ai_delivery_item")
public class AiDeliveryItem {

    @TableId(type = IdType.AUTO)
    private Long id;

    private String itemNo;

    private Long projectId;

    private String title;

    private String description;

    /** CODE_BACKEND / CODE_FRONTEND / BUGFIX / DOC_PLAN */
    private String templateCode;

    /** DRAFT / CLARIFYING / PLANNING / WAITING_APPROVAL / EXECUTING / IN_ACCEPTANCE / CLOSED / ABANDONED */
    private String stage;

    private Long ownerUserId;

    private Long approverUserId;

    private Long repoId;

    private String boundFactIdsJson;

    private String specJson;

    private String clarifyMessagesJson;

    private String planVersionsJson;

    private String roundsJson;

    private Integer currentRound;

    private Long currentRunId;

    private Long acceptedArtifactId;

    private Long writtenFactId;

    private Integer prMergedConfirmed;

    private String writebackTitle;

    private String writebackSummary;

    /** PROJECT / OWNER */
    private String writebackVisibility;

    private String docDeliveryJson;

    private String auditLogJson;

    private Integer version;

    private LocalDateTime createdAt;

    private LocalDateTime updatedAt;
}

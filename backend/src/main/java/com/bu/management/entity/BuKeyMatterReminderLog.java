package com.bu.management.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDate;
import java.time.LocalDateTime;

@Data
@TableName("bu_key_matter_reminder_log")
public class BuKeyMatterReminderLog {
    @TableId(type = IdType.AUTO)
    private Long id;
    private Long keyMatterId;
    private String reminderType;
    private LocalDate targetDate;
    private String status;
    private String mentionedTargets;
    private String errorMessage;
    private LocalDateTime sentAt;
}

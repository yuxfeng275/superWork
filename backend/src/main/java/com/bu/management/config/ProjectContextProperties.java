package com.bu.management.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 项目智能体闭环（agent-autoloop 桥）配置。
 * 令牌只用于 /internal/project-context/** 内部端点，业务接口仍走登录用户身份。
 */
@Data
@Component
@ConfigurationProperties(prefix = "project-context")
public class ProjectContextProperties {

    /** 内部接口令牌；空表示其他内部接口不校验，但 night-batch 定时入口要求必须配置 */
    private String token = "";

    /** 定时 night-batch 允许的 projectId:userId 组合，逗号分隔；空表示关闭 */
    private String nightRunTargets = "";

    /** 单次汇入每个来源最多拉取的行数，防止首次汇入被历史数据淹没 */
    private int maxSourceRows = 200;

    /** 手工投递（文件/说明/聊天）的落盘根目录 */
    private String factStorageDir = "/data/project-facts";

    /** 手工投递单文件大小上限（MB） */
    private int factMaxFileMb = 50;

    /** 事实保留期（天）：到期只清 FILE_UPLOAD / CHAT_EXPORT 的正文，事实行保留；非正数按 180 处理 */
    private int factRetentionDays = 180;

    /** 事实保留期清理的执行时间（Spring cron，六段式），默认每天 03:30 */
    private String factRetentionCron = "0 30 3 * * *";
}

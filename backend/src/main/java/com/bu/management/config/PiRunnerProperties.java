package com.bu.management.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 内置 {@code pi-runner} 轻量隔离编码执行器配置。
 *
 * <p>默认关闭、令牌默认空（fail-closed），绝不把凭据写进代码或数据库。
 * 磁盘可用空间与并发上限作为 241 宿主机硬护栏，触发编码前强制检查。
 */
@Data
@Component
@ConfigurationProperties(prefix = "ai.pi-runner")
public class PiRunnerProperties {

    /** 是否启用内置 pi-runner 编码执行器，默认关闭。 */
    private boolean enabled = false;

    /** pi-runner 服务地址（Docker 内网默认 http://pi-runner:8791）。 */
    private String baseUrl = "http://pi-runner:8791";

    /** 共享令牌，经 X-Runner-Token 发送，仅通过环境变量 AI_PI_RUNNER_API_TOKEN 注入，空时 fail-closed。 */
    private String apiToken = "";

    /** 默认 GitHub PAT，仅通过环境变量 AI_PI_RUNNER_GITHUB_TOKEN 注入；仓库配置 credentialRef 时优先读 GIT_TOKEN_<REF>。 */
    private String githubToken = "";

    /** 轮询 run 状态的间隔毫秒数。 */
    private long pollIntervalMs = 3000L;

    /** 单次编码运行最大等待秒数；超时转 UNKNOWN 而非 FAILED。 */
    private long timeoutSeconds = 900L;

    /** 宿主机磁盘可用空间熔断阈值（GiB），默认 30 GiB。 */
    private long minFreeDiskGib = 30L;

    /** 同时允许 RUNNING 中的 CODE_TASK 数量上限，默认 1。 */
    private int maxConcurrent = 1;

    /** 磁盘空间检查路径（默认当前目录，生产可指向数据卷路径 /data/project-facts）。 */
    private String diskCheckPath = ".";
}

package com.bu.management.executor;

import com.bu.management.config.PiRunnerProperties;
import com.bu.management.config.YunxiaoRuntimeConfig;
import com.bu.management.integration.PiRunnerClient;
import com.bu.management.service.AiModelConfigService;
import com.bu.management.service.YunxiaoConfigService;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.annotation.PreDestroy;
import java.net.URI;
import java.time.Duration;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

/**
 * 内置 {@code pi-runner} 轻量隔离编码执行器插槽。
 *
 * <p>职责边界：
 * <ul>
 *   <li>独立 IO 轮询线程池（与外层编排池隔离，不占用 {@code ForkJoinPool.commonPool()}）；</li>
 *   <li>复用 {@link LoopForgeExecutor#validateWorkBranch(String)} 与 {@link LoopForgeExecutor#validateBaseBranch(String)}
 *       严格锁定 {@code ai/*} 工作分支；</li>
 *   <li>动态从合拍「模型管理」（{@link AiModelConfigService}）解析默认模型与密钥；</li>
 *   <li>按 {@code repoUrl} 自动识别 Git 平台（GitHub / 阿里云云效 Codeup），云效自动复用 {@link YunxiaoConfigService}；</li>
 *   <li>区分确定性 4xx（{@code FAILED}）与派发/轮询瞬时抖动（有限重试后转 {@code UNKNOWN}），外层超时绝不调用 cancel。</li>
 * </ul>
 */
@Slf4j
@Component
public class PiRunnerExecutor implements AgentExecutor {

    public static final String KIND = "pi-runner";

    public static final String PLATFORM_AUTO = "auto";
    public static final String PLATFORM_GITHUB = "github";
    public static final String PLATFORM_YUNXIAO = "yunxiao";

    private static final int MAX_CONSECUTIVE_POLL_ERRORS = 3;
    private static final int MAX_LOGS_TAIL_CHARS = 4000;
    private static final int MAX_DIFF_SUMMARY_CHARS = 2000;
    private static final int MAX_TEST_SUMMARY_CHARS = 2000;
    private static final int MAX_ERROR_MESSAGE_CHARS = 500;

    private final PiRunnerProperties properties;

    private final PiRunnerClient client;

    private final ObjectMapper objectMapper;

    @Autowired(required = false)
    private AiModelConfigService aiModelConfigService;

    @Autowired(required = false)
    private YunxiaoConfigService yunxiaoConfigService;

    private final Function<String, String> envLookup;

    private final ExecutorService pollExecutor;

    @Autowired
    public PiRunnerExecutor(PiRunnerProperties properties,
                            PiRunnerClient client,
                            ObjectMapper objectMapper) {
        this(properties, client, objectMapper, null, null, System::getenv);
    }

    public PiRunnerExecutor(PiRunnerProperties properties,
                            PiRunnerClient client,
                            ObjectMapper objectMapper,
                            AiModelConfigService aiModelConfigService,
                            YunxiaoConfigService yunxiaoConfigService) {
        this(properties, client, objectMapper, aiModelConfigService, yunxiaoConfigService, System::getenv);
    }

    PiRunnerExecutor(PiRunnerProperties properties,
                     PiRunnerClient client,
                     ObjectMapper objectMapper,
                     AiModelConfigService aiModelConfigService,
                     YunxiaoConfigService yunxiaoConfigService,
                     Function<String, String> envLookup) {
        this.properties = properties;
        this.client = client;
        this.objectMapper = objectMapper;
        this.aiModelConfigService = aiModelConfigService;
        this.yunxiaoConfigService = yunxiaoConfigService;
        this.envLookup = envLookup == null ? System::getenv : envLookup;
        AtomicInteger seq = new AtomicInteger(1);
        this.pollExecutor = Executors.newFixedThreadPool(4, runnable -> {
            Thread t = new Thread(runnable, "pi-runner-poll-" + seq.getAndIncrement());
            t.setDaemon(true);
            return t;
        });
    }

    @PreDestroy
    public void shutdown() {
        pollExecutor.shutdownNow();
    }

    @Override
    public String kind() {
        return KIND;
    }

    @Override
    public Set<Capability> capabilities() {
        return Set.of(Capability.STRUCTURED, Capability.CANCEL);
    }

    @Override
    public ExecHandle start(ExecRequest request, ExecSink sink) {
        AtomicReference<String> remoteRunId = new AtomicReference<>();
        AtomicBoolean cancelled = new AtomicBoolean(false);

        CompletableFuture<ExecOutcome> future = CompletableFuture.supplyAsync(() -> {
            String workBranch = null;
            try {
                if (properties == null || !properties.isEnabled()) {
                    throw new IllegalStateException("pi-runner 执行器未启用（ai.pi-runner.enabled=false）");
                }
                if (!StringUtils.hasText(properties.getApiToken())) {
                    throw new IllegalStateException("pi-runner API Token 未配置，已拒绝执行");
                }

                Map<String, String> env = request.env() == null ? Map.of() : request.env();
                String repoUrl = requireEnv(env, "repoUrl", "仓库地址（repoUrl）不能为空");
                String baseBranch = LoopForgeExecutor.validateBaseBranch(
                        StringUtils.hasText(env.get("baseBranch")) ? env.get("baseBranch") : "main");
                workBranch = LoopForgeExecutor.validateWorkBranch(env.get("workBranch"));
                String title = StringUtils.hasText(env.get("title"))
                        ? env.get("title").strip() : "合拍编码任务 " + request.runId();
                String workDir = blankToNull(env.get("workDir"));
                String testCommand = blankToNull(env.get("testCommand"));
                String credentialRef = blankToNull(env.get("credentialRef"));

                PiRunnerClient.ModelConfig modelConfig = resolveModelConfig(env);
                String gitPlatform = detectGitPlatform(repoUrl);
                GitCredentials credentials = resolveGitCredentials(gitPlatform, credentialRef);
                long timeoutSeconds = Math.max(1L, properties.getTimeoutSeconds());

                PiRunnerClient.StartRunRequest startReq = new PiRunnerClient.StartRunRequest(
                        request.runId(),
                        title,
                        repoUrl,
                        baseBranch,
                        workBranch,
                        request.prompt(),
                        request.systemPrompt(),
                        workDir,
                        testCommand,
                        timeoutSeconds,
                        modelConfig,
                        gitPlatform,
                        credentials.gitAuth(),
                        credentials.yunxiao());

                PiRunnerClient.StartRunResult started;
                try {
                    started = client.startRun(startReq);
                } catch (PiRunnerClient.TransientPiRunnerException e) {
                    String msg = "pi-runner 派发结果未知（" + e.getMessage() + "），请先核对远端状态，切勿重复派发";
                    emitResult(sink, null, workBranch, null, null, null, null, null, msg, null, "unknown");
                    sink.onFinish(ExecOutcome.UNKNOWN, msg);
                    return ExecOutcome.UNKNOWN;
                }

                remoteRunId.set(started.runnerRunId());
                sink.onSession(started.runnerRunId());

                long pollMs = Math.max(50L, properties.getPollIntervalMs());
                long deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds);
                int consecutiveTransientErrors = 0;
                String lastStatus = "queued";

                while (true) {
                    if (cancelled.get() || Thread.currentThread().isInterrupted()) {
                        emitResult(sink, started.runnerRunId(), workBranch,
                                null, null, null, null, null, null, null, "cancelled");
                        sink.onFinish(ExecOutcome.CANCELLED, "pi-runner 编码任务已取消");
                        return ExecOutcome.CANCELLED;
                    }

                    PiRunnerClient.RunStatusResult status;
                    try {
                        status = client.getRun(started.runnerRunId());
                        consecutiveTransientErrors = 0;
                    } catch (PiRunnerClient.TransientPiRunnerException e) {
                        consecutiveTransientErrors++;
                        log.warn("轮询 pi-runner run={} 瞬时异常（第 {}/{} 次）：{}",
                                started.runnerRunId(), consecutiveTransientErrors,
                                MAX_CONSECUTIVE_POLL_ERRORS, e.getMessage());
                        if (consecutiveTransientErrors >= MAX_CONSECUTIVE_POLL_ERRORS
                                || System.nanoTime() >= deadlineNanos) {
                            String msg = "轮询 pi-runner 连续异常（runnerRunId=" + started.runnerRunId()
                                    + "），请核对远端实际状态：" + e.getMessage();
                            emitResult(sink, started.runnerRunId(), workBranch,
                                    null, null, null, null, null, msg, null, "unknown");
                            sink.onFinish(ExecOutcome.UNKNOWN, msg);
                            return ExecOutcome.UNKNOWN;
                        }
                        Thread.sleep(pollMs);
                        continue;
                    }

                    String normalized = status.status() == null
                            ? "" : status.status().strip().toLowerCase(Locale.ROOT);
                    if (StringUtils.hasText(normalized)) {
                        lastStatus = normalized;
                    }
                    String actualBranch = StringUtils.hasText(status.workBranch())
                            ? status.workBranch() : workBranch;

                    if ("succeeded".equals(normalized) || "completed".equals(normalized)) {
                        emitResult(sink, started.runnerRunId(), actualBranch,
                                status.mrUrl(), status.commitSha(), status.testSummary(),
                                status.diffSummary(), status.logsTail(), status.errorMessage(),
                                status.durationMs(), "succeeded");
                        String summary = StringUtils.hasText(status.diffSummary())
                                ? status.diffSummary() : "pi-runner 编码完成，已生成分支 " + actualBranch;
                        sink.onFinish(ExecOutcome.OK, PiRunnerClient.sanitizeText(summary, MAX_ERROR_MESSAGE_CHARS));
                        return ExecOutcome.OK;
                    }
                    if ("failed".equals(normalized) || "error".equals(normalized)) {
                        String rawErr = StringUtils.hasText(status.errorMessage())
                                ? status.errorMessage() : "pi-runner 执行失败";
                        String safeErr = PiRunnerClient.sanitizeText(rawErr, MAX_ERROR_MESSAGE_CHARS);
                        emitResult(sink, started.runnerRunId(), actualBranch,
                                status.mrUrl(), status.commitSha(), status.testSummary(),
                                status.diffSummary(), status.logsTail(), safeErr,
                                status.durationMs(), "failed");
                        sink.onFinish(ExecOutcome.FAILED, safeErr);
                        return ExecOutcome.FAILED;
                    }
                    if ("cancelled".equals(normalized) || "canceled".equals(normalized)) {
                        emitResult(sink, started.runnerRunId(), actualBranch,
                                status.mrUrl(), status.commitSha(), status.testSummary(),
                                status.diffSummary(), status.logsTail(), status.errorMessage(),
                                status.durationMs(), "cancelled");
                        sink.onFinish(ExecOutcome.CANCELLED, "pi-runner 编码任务已取消");
                        return ExecOutcome.CANCELLED;
                    }

                    if (System.nanoTime() >= deadlineNanos) {
                        String waitingNote = "waiting".equals(lastStatus)
                                ? "（远端处于 waiting 状态）" : "";
                        String msg = "等待 pi-runner 结果超时" + waitingNote
                                + "，runnerRunId=" + started.runnerRunId() + "，请核对实际状态";
                        emitResult(sink, started.runnerRunId(), actualBranch,
                                status.mrUrl(), status.commitSha(), status.testSummary(),
                                status.diffSummary(), status.logsTail(), msg,
                                status.durationMs(), "unknown");
                        sink.onFinish(ExecOutcome.UNKNOWN, msg);
                        return ExecOutcome.UNKNOWN;
                    }

                    Thread.sleep(pollMs);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                sink.onFinish(ExecOutcome.CANCELLED, "pi-runner 轮询被中断");
                return ExecOutcome.CANCELLED;
            } catch (PiRunnerClient.ClientErrorException e) {
                String safeMsg = PiRunnerClient.sanitizeText(e.getMessage(), MAX_ERROR_MESSAGE_CHARS);
                log.warn("pi-runner 参数或权限错误 runId={}：{}", request.runId(), safeMsg);
                sink.onFinish(ExecOutcome.FAILED, safeMsg);
                return ExecOutcome.FAILED;
            } catch (Exception e) {
                String safeMsg = PiRunnerClient.sanitizeText(e.getMessage(), MAX_ERROR_MESSAGE_CHARS);
                log.warn("pi-runner 执行失败 runId={}：{}", request.runId(), safeMsg);
                sink.onFinish(ExecOutcome.FAILED, safeMsg);
                return ExecOutcome.FAILED;
            }
        }, pollExecutor);

        return new ExecHandle() {
            @Override
            public String sessionId() {
                return remoteRunId.get();
            }

            @Override
            public ExecOutcome await(Duration timeout) throws InterruptedException {
                try {
                    return future.get(Math.max(1L, timeout.toMillis()), TimeUnit.MILLISECONDS);
                } catch (TimeoutException e) {
                    // 外层兜底超时：仅停止本地轮询线程，绝不调用 client.cancelRun 误杀远端可能已成功的任务
                    future.cancel(true);
                    return ExecOutcome.UNKNOWN;
                } catch (ExecutionException e) {
                    return ExecOutcome.FAILED;
                }
            }

            @Override
            public void cancel() {
                cancelled.set(true);
                try {
                    String runId = remoteRunId.get();
                    if (StringUtils.hasText(runId)) {
                        client.cancelRun(runId);
                    }
                } finally {
                    future.cancel(true);
                }
            }
        };
    }

    /** 按 repoUrl 主机名识别 Git 平台（codeup.aliyun.com → yunxiao，github.com → github，其余 → auto）。 */
    public static String detectGitPlatform(String repoUrl) {
        if (!StringUtils.hasText(repoUrl)) {
            return PLATFORM_AUTO;
        }
        try {
            URI uri = URI.create(repoUrl.strip());
            String host = uri.getHost();
            if (!StringUtils.hasText(host)) {
                return PLATFORM_AUTO;
            }
            String lower = host.toLowerCase(Locale.ROOT);
            if ("codeup.aliyun.com".equals(lower) || lower.endsWith(".codeup.aliyun.com")) {
                return PLATFORM_YUNXIAO;
            }
            if ("github.com".equals(lower) || lower.endsWith(".github.com")) {
                return PLATFORM_GITHUB;
            }
            return PLATFORM_AUTO;
        } catch (IllegalArgumentException e) {
            return PLATFORM_AUTO;
        }
    }

    /** 将仓库 credentialRef 归一为环境变量名：{@code GIT_TOKEN_<NORMALIZED_REF>}。 */
    public static String normalizeCredentialEnvName(String credentialRef) {
        if (!StringUtils.hasText(credentialRef)) {
            return null;
        }
        String normalized = credentialRef.strip()
                .toUpperCase(Locale.ROOT)
                .replaceAll("[^A-Z0-9]+", "_")
                .replaceAll("^_+|_+$", "");
        return normalized.isEmpty() ? null : "GIT_TOKEN_" + normalized;
    }

    private record GitCredentials(PiRunnerClient.GitAuth gitAuth, PiRunnerClient.YunxiaoConfig yunxiao) {
    }

    private PiRunnerClient.ModelConfig resolveModelConfig(Map<String, String> env) {
        String provider = blankToNull(env.get("modelProvider"));
        String modelId = blankToNull(env.get("modelId"));
        String baseUrl = blankToNull(env.get("modelBaseUrl"));
        String apiKey = blankToNull(env.get("modelApiKey"));
        String proxy = blankToNull(env.get("modelProxy"));

        if (baseUrl == null || apiKey == null || modelId == null || provider == null) {
            if (aiModelConfigService == null) {
                throw new IllegalStateException("未注入模型管理服务（AiModelConfigService），无法解析默认模型");
            }
            Optional<AiModelConfigService.ModelOption> optionOpt = aiModelConfigService.defaultModel();
            if (optionOpt.isEmpty()) {
                optionOpt = aiModelConfigService.listAvailableModels().stream().findFirst();
            }
            AiModelConfigService.ModelOption option = optionOpt.orElseThrow(() ->
                    new IllegalStateException("未配置可用的 AI 模型，请在「模型管理」中启用至少一个模型"));
            AiModelConfigService.ModelConfig resolved =
                    aiModelConfigService.resolveModelConfig(option.provider(), option.model());
            if (provider == null) {
                provider = AiModelConfigService.PROVIDER_GLM.equals(option.provider())
                        ? AiModelConfigService.LEGACY_PROVIDER_ZHIPU
                        : option.provider();
            }
            if (modelId == null) {
                modelId = resolved.model();
            }
            if (baseUrl == null) {
                baseUrl = resolved.baseUrl();
            }
            if (apiKey == null) {
                apiKey = resolved.apiKey();
            }
            if (proxy == null) {
                proxy = blankToNull(resolved.proxy());
            }
        }

        if (!StringUtils.hasText(provider) || !StringUtils.hasText(modelId)
                || !StringUtils.hasText(baseUrl) || !StringUtils.hasText(apiKey)) {
            throw new IllegalStateException("默认模型配置不完整，请检查「模型管理」中的接口地址与 API Key");
        }
        return new PiRunnerClient.ModelConfig(provider, modelId, baseUrl, apiKey, proxy);
    }

    private GitCredentials resolveGitCredentials(String gitPlatform, String credentialRef) {
        if (PLATFORM_YUNXIAO.equals(gitPlatform)) {
            if (yunxiaoConfigService == null) {
                throw new IllegalStateException("未注入云效配置服务（YunxiaoConfigService），无法连接 Codeup 仓库");
            }
            YunxiaoRuntimeConfig cfg = yunxiaoConfigService.getRuntimeConfig();
            if (cfg == null || !cfg.isConfigured()) {
                throw new IllegalStateException("云效连接器尚未启用或配置不完整，请在「连接器管理」完成云效配置");
            }
            PiRunnerClient.YunxiaoConfig yunxiao = new PiRunnerClient.YunxiaoConfig(
                    cfg.edition(),
                    cfg.baseUrl(),
                    cfg.organizationId(),
                    cfg.token());
            return new GitCredentials(new PiRunnerClient.GitAuth(cfg.token(), null), yunxiao);
        }

        String token = resolveTokenFromRefOrDefault(credentialRef);
        if (PLATFORM_GITHUB.equals(gitPlatform)) {
            if (!StringUtils.hasText(token)) {
                String envName = normalizeCredentialEnvName(credentialRef);
                String hint = envName != null
                        ? "缺少环境变量 " + envName + " 或 AI_PI_RUNNER_GITHUB_TOKEN"
                        : "缺少环境变量 AI_PI_RUNNER_GITHUB_TOKEN";
                throw new IllegalStateException("GitHub 访问令牌未配置（" + hint + "）");
            }
            return new GitCredentials(new PiRunnerClient.GitAuth(token, "x-access-token"), null);
        }

        // auto 平台：仅透传显式仓库凭据或默认 GitHub PAT，绝不向未知仓库透传云效令牌
        PiRunnerClient.GitAuth auth = StringUtils.hasText(token)
                ? new PiRunnerClient.GitAuth(token, null)
                : null;
        return new GitCredentials(auth, null);
    }

    private String resolveTokenFromRefOrDefault(String credentialRef) {
        String envName = normalizeCredentialEnvName(credentialRef);
        if (envName != null) {
            String fromEnv = blankToNull(envLookup.apply(envName));
            if (fromEnv != null) {
                return fromEnv;
            }
        }
        return properties == null ? null : blankToNull(properties.getGithubToken());
    }

    private void emitResult(ExecSink sink,
                            String runnerRunId,
                            String branch,
                            String mrUrl,
                            String commitSha,
                            String testSummary,
                            String diffSummary,
                            String logsTail,
                            String errorMessage,
                            Long durationMs,
                            String status) {
        try {
            ObjectNode json = objectMapper.createObjectNode();
            if (StringUtils.hasText(runnerRunId)) {
                json.put("runnerRunId", runnerRunId);
            }
            if (StringUtils.hasText(branch)) {
                json.put("branch", branch);
            }
            if (StringUtils.hasText(mrUrl)) {
                json.put("mrUrl", mrUrl);
            }
            if (StringUtils.hasText(commitSha)) {
                json.put("commitSha", commitSha);
            }
            if (StringUtils.hasText(testSummary)) {
                json.put("testSummary", PiRunnerClient.sanitizeText(testSummary, MAX_TEST_SUMMARY_CHARS));
            }
            if (StringUtils.hasText(diffSummary)) {
                json.put("diffSummary", PiRunnerClient.sanitizeText(diffSummary, MAX_DIFF_SUMMARY_CHARS));
            }
            if (StringUtils.hasText(logsTail)) {
                json.put("logsTail", PiRunnerClient.sanitizeText(logsTail, MAX_LOGS_TAIL_CHARS));
            }
            if (StringUtils.hasText(errorMessage)) {
                json.put("errorMessage", PiRunnerClient.sanitizeText(errorMessage, MAX_ERROR_MESSAGE_CHARS));
            }
            if (durationMs != null && durationMs >= 0L) {
                json.put("durationMs", durationMs);
            }
            json.put("status", status);
            sink.onText(objectMapper.writeValueAsString(json));
        } catch (Exception e) {
            log.warn("序列化 pi-runner 结果失败：{}", e.getMessage());
        }
    }

    private static String requireEnv(Map<String, String> env, String key, String message) {
        String value = env.get(key);
        if (!StringUtils.hasText(value)) {
            throw new IllegalArgumentException(message);
        }
        return value.strip();
    }

    private static String blankToNull(String value) {
        return StringUtils.hasText(value) ? value.strip() : null;
    }
}

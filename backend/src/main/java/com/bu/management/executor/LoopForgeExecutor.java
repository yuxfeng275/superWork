package com.bu.management.executor;

import com.bu.management.config.LoopForgeProperties;
import com.bu.management.integration.LoopForgeClient;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.annotation.PreDestroy;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Map;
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
import java.util.regex.Pattern;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

/**
 * LoopForge L3 云端编码执行器插槽。
 *
 * <p>职责边界：
 * <ul>
 *   <li>独立 IO 轮询线程池（绝不占用 {@code ForkJoinPool.commonPool()}，与外层编排池完全隔离）；</li>
 *   <li>严格正则校验 {@code workBranch}（{@code ^ai/[A-Za-z0-9][A-Za-z0-9._/-]{0,100}$}）与 {@code baseBranch}；</li>
 *   <li>区分确定性 4xx（{@code FAILED}）与派发/轮询瞬时抖动（有限重试后转 {@code UNKNOWN}，绝不误判为失败）；</li>
 *   <li>绝不提供自动合并主干能力。</li>
 * </ul>
 */
@Slf4j
@Component
public class LoopForgeExecutor implements AgentExecutor {

    public static final String KIND = "loopforge";

    private static final int MAX_CONSECUTIVE_POLL_ERRORS = 3;

    private static final Pattern WORK_BRANCH_PATTERN =
            Pattern.compile("^ai/[A-Za-z0-9][A-Za-z0-9._/-]{0,100}$");

    private static final Pattern BASE_BRANCH_PATTERN =
            Pattern.compile("^[A-Za-z0-9][A-Za-z0-9._/-]{0,100}$");

    private final LoopForgeProperties properties;

    private final LoopForgeClient client;

    private final ObjectMapper objectMapper;

    private final ExecutorService pollExecutor;

    @Autowired
    public LoopForgeExecutor(LoopForgeProperties properties,
                             LoopForgeClient client,
                             ObjectMapper objectMapper) {
        this.properties = properties;
        this.client = client;
        this.objectMapper = objectMapper;
        AtomicInteger seq = new AtomicInteger(1);
        this.pollExecutor = Executors.newFixedThreadPool(4, runnable -> {
            Thread t = new Thread(runnable, "loopforge-poll-" + seq.getAndIncrement());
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
            String issueId = null;
            String workBranch = null;
            try {
                if (!properties.isEnabled()) {
                    throw new IllegalStateException("LoopForge 执行器未启用（ai.loopforge.enabled=false）");
                }
                if (!StringUtils.hasText(properties.getApiToken())) {
                    throw new IllegalStateException("LoopForge API Token 未配置，已拒绝执行");
                }
                Map<String, String> env = request.env() == null ? Map.of() : request.env();
                String lfProjectId = requireEnv(env, "loopforgeProjectId", "仓库未配置 LoopForge 项目 ID");
                String lfRepoId = requireEnv(env, "loopforgeRepositoryId", "仓库未配置 LoopForge 仓库 ID");
                String lfWorkflowId = env.get("loopforgeWorkflowId");
                String baseBranch = validateBaseBranch(
                        StringUtils.hasText(env.get("baseBranch")) ? env.get("baseBranch") : "main");
                workBranch = validateWorkBranch(env.get("workBranch"));
                String title = StringUtils.hasText(env.get("title"))
                        ? env.get("title").strip() : "合拍云端编码任务 " + request.runId();

                LoopForgeClient.IssueResult issue = client.createIssue(
                        new LoopForgeClient.CreateIssueRequest(
                                lfProjectId,
                                title,
                                request.prompt(),
                                List.of(lfRepoId),
                                lfWorkflowId,
                                baseBranch,
                                workBranch));
                issueId = issue.issueId();

                LoopForgeClient.DispatchResult dispatched;
                try {
                    dispatched = client.dispatchIssue(issueId, lfWorkflowId);
                } catch (LoopForgeClient.TransientLoopForgeException e) {
                    // dispatch 阶段发生网络/超时故障时，远端可能已派发，必须标 UNKNOWN 而非 FAILED
                    String msg = "LoopForge 派发结果未知（" + e.getMessage() + "），请先核对远端状态，切勿重复派发";
                    emitResult(sink, issueId, null, workBranch, null, null, null, "unknown");
                    sink.onFinish(ExecOutcome.UNKNOWN, msg);
                    return ExecOutcome.UNKNOWN;
                }

                remoteRunId.set(dispatched.runId());
                sink.onSession(dispatched.runId());

                long pollMs = Math.max(50L, properties.getPollIntervalMs());
                long deadlineNanos = System.nanoTime()
                        + TimeUnit.SECONDS.toNanos(Math.max(1L, properties.getTimeoutSeconds()));
                int consecutiveTransientErrors = 0;
                String lastStatus = "queued";

                while (true) {
                    if (cancelled.get() || Thread.currentThread().isInterrupted()) {
                        emitResult(sink, issueId, dispatched.runId(), workBranch,
                                null, null, null, "cancelled");
                        sink.onFinish(ExecOutcome.CANCELLED, "LoopForge 编码任务已取消");
                        return ExecOutcome.CANCELLED;
                    }

                    LoopForgeClient.RunStatusResult status;
                    try {
                        status = client.getRun(dispatched.runId());
                        consecutiveTransientErrors = 0;
                    } catch (LoopForgeClient.TransientLoopForgeException e) {
                        consecutiveTransientErrors++;
                        log.warn("轮询 LoopForge run={} 瞬时异常（第 {}/{} 次）：{}",
                                dispatched.runId(), consecutiveTransientErrors,
                                MAX_CONSECUTIVE_POLL_ERRORS, e.getMessage());
                        if (consecutiveTransientErrors >= MAX_CONSECUTIVE_POLL_ERRORS
                                || System.nanoTime() >= deadlineNanos) {
                            emitResult(sink, issueId, dispatched.runId(), workBranch,
                                    null, null, null, "unknown");
                            sink.onFinish(ExecOutcome.UNKNOWN,
                                    "轮询 LoopForge 连续异常（runId=" + dispatched.runId()
                                            + "），请核对远端实际状态：" + e.getMessage());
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
                        emitResult(sink, issueId, dispatched.runId(), actualBranch,
                                status.mrUrl(), status.commitSha(), status.testSummary(), "succeeded");
                        String summary = StringUtils.hasText(status.summary())
                                ? status.summary() : "LoopForge 编码完成，已生成分支 " + actualBranch;
                        sink.onFinish(ExecOutcome.OK, summary);
                        return ExecOutcome.OK;
                    }
                    if ("failed".equals(normalized) || "error".equals(normalized)) {
                        emitResult(sink, issueId, dispatched.runId(), actualBranch,
                                status.mrUrl(), status.commitSha(), status.testSummary(), "failed");
                        String err = StringUtils.hasText(status.errorMessage())
                                ? status.errorMessage()
                                : (StringUtils.hasText(status.summary()) ? status.summary() : "LoopForge 执行失败");
                        sink.onFinish(ExecOutcome.FAILED, err);
                        return ExecOutcome.FAILED;
                    }
                    if ("cancelled".equals(normalized) || "canceled".equals(normalized)) {
                        emitResult(sink, issueId, dispatched.runId(), actualBranch,
                                status.mrUrl(), status.commitSha(), status.testSummary(), "cancelled");
                        sink.onFinish(ExecOutcome.CANCELLED, "LoopForge 任务已取消");
                        return ExecOutcome.CANCELLED;
                    }

                    if (System.nanoTime() >= deadlineNanos) {
                        String waitingNote = "waiting".equals(lastStatus)
                                ? "（远端处于 waiting 等待人工/外部条件状态）" : "";
                        emitResult(sink, issueId, dispatched.runId(), actualBranch,
                                status.mrUrl(), status.commitSha(), status.testSummary(), "unknown");
                        sink.onFinish(ExecOutcome.UNKNOWN,
                                "等待 LoopForge 结果超时" + waitingNote
                                        + "，runId=" + dispatched.runId() + "，请核对实际状态");
                        return ExecOutcome.UNKNOWN;
                    }

                    Thread.sleep(pollMs);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                sink.onFinish(ExecOutcome.CANCELLED, "LoopForge 轮询被中断");
                return ExecOutcome.CANCELLED;
            } catch (LoopForgeClient.ClientErrorException e) {
                log.warn("LoopForge 参数或权限错误 runId={}：{}", request.runId(), e.getMessage());
                sink.onFinish(ExecOutcome.FAILED, e.getMessage());
                return ExecOutcome.FAILED;
            } catch (Exception e) {
                log.warn("LoopForge 执行失败 runId={}：{}", request.runId(), e.getMessage());
                sink.onFinish(ExecOutcome.FAILED, e.getMessage());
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

    /**
     * 分支安全锁：工作分支必须满足 {@code ^ai/[A-Za-z0-9][A-Za-z0-9._/-]{0,100}$}，
     * 严禁 {@code main}/{@code master}/{@code release/*} 及非法 git ref 序列。
     */
    public static String validateWorkBranch(String rawBranch) {
        if (!StringUtils.hasText(rawBranch)) {
            throw new IllegalArgumentException("工作分支不能为空，必须以 ai/ 开头");
        }
        String branch = rawBranch.strip();
        String lower = branch.toLowerCase(Locale.ROOT);
        if ("main".equals(lower) || "master".equals(lower) || lower.startsWith("release/")) {
            throw new IllegalArgumentException("禁止推送受保护分支：" + branch);
        }
        if (!WORK_BRANCH_PATTERN.matcher(branch).matches()
                || hasUnsafeRefSequence(branch)) {
            throw new IllegalArgumentException("工作分支名不合法（必须以 ai/ 开头且仅含合法分支字符）：" + branch);
        }
        return branch;
    }

    /** 校验基准分支名，禁止控制字符、shell 元字符与非法 git ref 序列。 */
    public static String validateBaseBranch(String rawBranch) {
        if (!StringUtils.hasText(rawBranch)) {
            throw new IllegalArgumentException("基准分支不能为空");
        }
        String branch = rawBranch.strip();
        if (!BASE_BRANCH_PATTERN.matcher(branch).matches()
                || hasUnsafeRefSequence(branch)) {
            throw new IllegalArgumentException("基准分支名不合法：" + branch);
        }
        return branch;
    }

    private static boolean hasUnsafeRefSequence(String branch) {
        return branch.contains("..")
                || branch.contains("//")
                || branch.contains("/.")
                || branch.endsWith("/")
                || branch.endsWith(".")
                || branch.endsWith(".lock");
    }

    private void emitResult(ExecSink sink, String issueId, String runId, String branch,
                            String mrUrl, String commitSha, String testSummary, String status) {
        try {
            ObjectNode json = objectMapper.createObjectNode();
            if (StringUtils.hasText(issueId)) {
                json.put("loopforgeIssueId", issueId);
            }
            if (StringUtils.hasText(runId)) {
                json.put("loopforgeRunId", runId);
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
                json.put("testSummary", testSummary);
            }
            json.put("status", status);
            sink.onText(objectMapper.writeValueAsString(json));
        } catch (Exception e) {
            log.warn("序列化 LoopForge 结果失败：{}", e.getMessage());
        }
    }

    private static String requireEnv(Map<String, String> env, String key, String message) {
        String value = env.get(key);
        if (!StringUtils.hasText(value)) {
            throw new IllegalArgumentException(message);
        }
        return value.strip();
    }
}

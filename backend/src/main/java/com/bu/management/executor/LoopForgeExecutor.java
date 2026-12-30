package com.bu.management.executor;

import com.bu.management.config.LoopForgeProperties;
import com.bu.management.integration.LoopForgeClient;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

/**
 * LoopForge L3 云端编码执行器插槽。
 *
 * <p>职责边界：
 * <ul>
 *   <li>严格校验工作分支名（必须以 {@code ai/} 开头，严禁推 {@code main}/{@code master}/{@code release/*}）；</li>
 *   <li>创建 LoopForge issue → dispatch → 轮询 run 直到终态；</li>
 *   <li>超时返回 {@link ExecOutcome#UNKNOWN}，绝不误判为失败；</li>
 *   <li>绝不提供自动合并主干能力。</li>
 * </ul>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class LoopForgeExecutor implements AgentExecutor {

    public static final String KIND = "loopforge";

    private final LoopForgeProperties properties;

    private final LoopForgeClient client;

    private final ObjectMapper objectMapper;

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
                String baseBranch = StringUtils.hasText(env.get("baseBranch"))
                        ? env.get("baseBranch").strip() : "main";
                String workBranch = validateWorkBranch(env.get("workBranch"));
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
                LoopForgeClient.DispatchResult dispatched = client.dispatchIssue(issue.issueId());
                remoteRunId.set(dispatched.runId());
                sink.onSession(dispatched.runId());

                long pollMs = Math.max(50L, properties.getPollIntervalMs());
                long deadlineNanos = System.nanoTime()
                        + TimeUnit.SECONDS.toNanos(Math.max(1L, properties.getTimeoutSeconds()));

                while (true) {
                    if (cancelled.get() || Thread.currentThread().isInterrupted()) {
                        emitResult(sink, issue.issueId(), dispatched.runId(), workBranch,
                                null, null, null, "cancelled");
                        sink.onFinish(ExecOutcome.CANCELLED, "LoopForge 编码任务已取消");
                        return ExecOutcome.CANCELLED;
                    }

                    LoopForgeClient.RunStatusResult status = client.getRun(dispatched.runId());
                    String normalized = status.status() == null
                            ? "" : status.status().strip().toLowerCase(Locale.ROOT);
                    String actualBranch = StringUtils.hasText(status.workBranch())
                            ? status.workBranch() : workBranch;

                    if ("succeeded".equals(normalized) || "completed".equals(normalized)) {
                        emitResult(sink, issue.issueId(), dispatched.runId(), actualBranch,
                                status.mrUrl(), status.commitSha(), status.testSummary(), "succeeded");
                        String summary = StringUtils.hasText(status.summary())
                                ? status.summary() : "LoopForge 编码完成，已生成分支 " + actualBranch;
                        sink.onFinish(ExecOutcome.OK, summary);
                        return ExecOutcome.OK;
                    }
                    if ("failed".equals(normalized) || "error".equals(normalized)) {
                        emitResult(sink, issue.issueId(), dispatched.runId(), actualBranch,
                                status.mrUrl(), status.commitSha(), status.testSummary(), "failed");
                        String err = StringUtils.hasText(status.errorMessage())
                                ? status.errorMessage()
                                : (StringUtils.hasText(status.summary()) ? status.summary() : "LoopForge 执行失败");
                        sink.onFinish(ExecOutcome.FAILED, err);
                        return ExecOutcome.FAILED;
                    }
                    if ("cancelled".equals(normalized) || "canceled".equals(normalized)) {
                        emitResult(sink, issue.issueId(), dispatched.runId(), actualBranch,
                                status.mrUrl(), status.commitSha(), status.testSummary(), "cancelled");
                        sink.onFinish(ExecOutcome.CANCELLED, "LoopForge 任务已取消");
                        return ExecOutcome.CANCELLED;
                    }

                    if (System.nanoTime() >= deadlineNanos) {
                        emitResult(sink, issue.issueId(), dispatched.runId(), actualBranch,
                                status.mrUrl(), status.commitSha(), status.testSummary(), "unknown");
                        sink.onFinish(ExecOutcome.UNKNOWN,
                                "等待 LoopForge 结果超时，runId=" + dispatched.runId() + "，请核对实际状态");
                        return ExecOutcome.UNKNOWN;
                    }

                    Thread.sleep(pollMs);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                sink.onFinish(ExecOutcome.CANCELLED, "LoopForge 轮询被中断");
                return ExecOutcome.CANCELLED;
            } catch (Exception e) {
                log.warn("LoopForge 执行失败 runId={}：{}", request.runId(), e.getMessage());
                sink.onFinish(ExecOutcome.FAILED, e.getMessage());
                return ExecOutcome.FAILED;
            }
        });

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
                    return ExecOutcome.UNKNOWN;
                } catch (ExecutionException e) {
                    return ExecOutcome.FAILED;
                }
            }

            @Override
            public void cancel() {
                cancelled.set(true);
                String runId = remoteRunId.get();
                if (StringUtils.hasText(runId)) {
                    client.cancelRun(runId);
                }
                future.cancel(true);
            }
        };
    }

    /**
     * 分支安全锁：工作分支必须以 {@code ai/} 开头，严禁 {@code main}/{@code master}/{@code release/*}。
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
        if (!branch.startsWith("ai/") || branch.length() <= 3) {
            throw new IllegalArgumentException("工作分支必须以 ai/ 开头：" + branch);
        }
        if (branch.contains("..") || branch.contains(" ") || branch.contains("\t") || branch.contains("\n")) {
            throw new IllegalArgumentException("工作分支包含非法字符：" + branch);
        }
        return branch;
    }

    private void emitResult(ExecSink sink, String issueId, String runId, String branch,
                            String mrUrl, String commitSha, String testSummary, String status) {
        try {
            ObjectNode json = objectMapper.createObjectNode();
            json.put("loopforgeIssueId", issueId);
            json.put("loopforgeRunId", runId);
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

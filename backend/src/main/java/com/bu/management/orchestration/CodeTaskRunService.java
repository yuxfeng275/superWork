package com.bu.management.orchestration;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.bu.management.config.LoopForgeProperties;
import com.bu.management.entity.AiArtifact;
import com.bu.management.entity.AiGate;
import com.bu.management.entity.AiInvocation;
import com.bu.management.entity.AiRun;
import com.bu.management.entity.AiRunNode;
import com.bu.management.entity.ProjectGitRepo;
import com.bu.management.executor.AgentExecutor;
import com.bu.management.executor.ExecutorRegistry;
import com.bu.management.executor.LoopForgeExecutor;
import com.bu.management.mapper.AiInvocationMapper;
import com.bu.management.mapper.AiRunMapper;
import com.bu.management.mapper.AiRunNodeMapper;
import com.bu.management.mapper.ProjectGitRepoMapper;
import com.bu.management.service.AiArtifactService;
import com.bu.management.service.ProjectFactAccessGuard;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicReference;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.util.StringUtils;

/**
 * 双轨 P0 云端编码编排服务：统一上下文打包 → 技术方案 → 方案闸门（默认启用）→ LoopForge 沙箱编码提 Draft PR/MR。
 *
 * <p>核心硬护栏：
 * <ol>
 *   <li>合拍是唯一状态机与权限边界：全部按发起人本人权限校验；</li>
 *   <li>241 宿主机磁盘熔断（默认 {@code >= 30 GiB}）与并发上限（默认最多 1 个 RUNNING 的 CODE_TASK）；</li>
 *   <li>分支名强制由服务端生成 {@code ai/<runNo>}，严禁推送受保护分支，绝不提供自动合并；</li>
 *   <li>前置写 {@code ai_invocation} 幂等键，防止崩溃重跑重复派发 LoopForge 或重复建 MR。</li>
 * </ol>
 */
@Slf4j
@Service
public class CodeTaskRunService {

    public static final String KIND_CODE_TASK = "CODE_TASK";
    public static final String SOP_CODE = "code-delivery";
    public static final int SOP_VERSION = 1;

    public static final String NODE_CONTEXT_PACK = "context_pack";
    public static final String NODE_PLAN = "plan";
    public static final String NODE_PLAN_GATE = "plan_gate";
    public static final String NODE_CODE_EXEC = "code_exec";

    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("yyyyMMdd");
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("HHmmss");
    private static final long BYTES_PER_GIB = 1024L * 1024L * 1024L;

    /** 可注入的宿主机磁盘可用空间查询器，默认调用 {@link Files#getFileStore(Path)}。 */
    @FunctionalInterface
    public interface DiskSpaceProvider {
        long usableBytes(Path path) throws IOException;
    }

    /** 发起云端编码任务的请求体。 */
    public record CreateCodeTaskRequest(
            Long projectId,
            Long repoId,
            String title,
            String goal,
            List<Long> factIds,
            Boolean skipPlanGate) {
    }

    private final AiRunMapper runMapper;
    private final AiRunNodeMapper nodeMapper;
    private final AiInvocationMapper invocationMapper;
    private final ProjectGitRepoMapper gitRepoMapper;
    private final ProjectFactAccessGuard accessGuard;
    private final ProjectContextPackager contextPackager;
    private final AiArtifactService artifactService;
    private final AiGateService gateService;
    private final ExecutorRegistry executorRegistry;
    private final LoopForgeProperties loopForgeProperties;
    private final ObjectMapper objectMapper;
    private final DiskSpaceProvider diskSpaceProvider;

    @Autowired
    public CodeTaskRunService(
            AiRunMapper runMapper,
            AiRunNodeMapper nodeMapper,
            AiInvocationMapper invocationMapper,
            ProjectGitRepoMapper gitRepoMapper,
            ProjectFactAccessGuard accessGuard,
            ProjectContextPackager contextPackager,
            AiArtifactService artifactService,
            AiGateService gateService,
            ExecutorRegistry executorRegistry,
            LoopForgeProperties loopForgeProperties,
            ObjectMapper objectMapper) {
        this(runMapper, nodeMapper, invocationMapper, gitRepoMapper, accessGuard,
                contextPackager, artifactService, gateService, executorRegistry,
                loopForgeProperties, objectMapper, CodeTaskRunService::defaultUsableBytes);
    }

    public CodeTaskRunService(
            AiRunMapper runMapper,
            AiRunNodeMapper nodeMapper,
            AiInvocationMapper invocationMapper,
            ProjectGitRepoMapper gitRepoMapper,
            ProjectFactAccessGuard accessGuard,
            ProjectContextPackager contextPackager,
            AiArtifactService artifactService,
            AiGateService gateService,
            ExecutorRegistry executorRegistry,
            LoopForgeProperties loopForgeProperties,
            ObjectMapper objectMapper,
            DiskSpaceProvider diskSpaceProvider) {
        this.runMapper = runMapper;
        this.nodeMapper = nodeMapper;
        this.invocationMapper = invocationMapper;
        this.gitRepoMapper = gitRepoMapper;
        this.accessGuard = accessGuard;
        this.contextPackager = contextPackager;
        this.artifactService = artifactService;
        this.gateService = gateService;
        this.executorRegistry = executorRegistry;
        this.loopForgeProperties = loopForgeProperties;
        this.objectMapper = objectMapper;
        this.diskSpaceProvider = diskSpaceProvider;
    }

    /**
     * 发起云端编码任务：
     * 默认走两段式（context_pack → plan → plan_gate 暂停在 WAITING_HUMAN）；
     * 若显式 {@code skipPlanGate=true} 则跳过方案闸门直接进入 {@code code_exec}。
     */
    public AiRun startCodeTask(Long ownerUserId, CreateCodeTaskRequest req) {
        if (ownerUserId == null) {
            throw new IllegalArgumentException("发起人不能为空");
        }
        if (req == null || req.projectId() == null || req.repoId() == null) {
            throw new IllegalArgumentException("projectId 和 repoId 不能为空");
        }
        if (!StringUtils.hasText(req.title()) || !StringUtils.hasText(req.goal())) {
            throw new IllegalArgumentException("任务标题和目标不能为空");
        }
        if (!accessGuard.canWrite(ownerUserId, req.projectId())) {
            throw new SecurityException("无权在该项目发起云端编码任务");
        }

        ProjectGitRepo repo = requireEnabledProjectRepo(req.projectId(), req.repoId());
        boolean skipPlanGate = Boolean.TRUE.equals(req.skipPlanGate());
        if (skipPlanGate) {
            // 直通编码前先做磁盘与并发准入检查，避免建空 run
            checkExecutionGuardrails(null);
        }

        String title = req.title().strip();
        String goal = req.goal().strip();
        AiRun run = createRun(ownerUserId, req.projectId(), title);
        String workBranch = LoopForgeExecutor.validateWorkBranch("ai/" + run.getRunNo());

        String metaJson = writeJson(Map.of(
                "repoId", repo.getId(),
                "title", title,
                "goal", goal,
                "workBranch", workBranch,
                "skipPlanGate", skipPlanGate,
                "factIds", req.factIds() == null ? List.of() : req.factIds()));

        AiRunNode contextNode = insertNode(run.getId(), NODE_CONTEXT_PACK, 1, "none", "[]", 0, metaJson);
        AiRunNode planNode = insertNode(run.getId(), NODE_PLAN, 2, "sidecar",
                "[\"" + NODE_CONTEXT_PACK + "\"]", 0, metaJson);
        AiRunNode gateNode = insertNode(run.getId(), NODE_PLAN_GATE, 3, "none",
                "[\"" + NODE_PLAN + "\"]", skipPlanGate ? 0 : 1, metaJson);
        AiRunNode codeExecNode = insertNode(run.getId(), NODE_CODE_EXEC, 4, LoopForgeExecutor.KIND,
                "[\"" + NODE_PLAN_GATE + "\"]", 0, metaJson);

        // 节点 1：统一上下文打包
        ProjectContextPackager.ContextBundle bundle;
        try {
            markNodeRunning(contextNode);
            bundle = contextPackager.pack(ownerUserId, req.projectId(), goal, req.factIds());
            if (bundle.factIds().isEmpty()) {
                String msg = "请先在项目空间补充至少一条业务事实或文件后再发起";
                markNodeFailed(contextNode, "NO_FACTS", msg);
                finishRun(run, RunStatus.FAILED, msg);
                throw new IllegalArgumentException(msg);
            }
            String contextOut = writeJson(Map.of(
                    "factIds", bundle.factIds(),
                    "factCount", bundle.factCount(),
                    "fileCount", bundle.fileCount(),
                    "summary", bundle.summary(),
                    "workBranch", workBranch,
                    "repoId", repo.getId()));
            markNodeSucceeded(contextNode, contextOut);
        } catch (IllegalArgumentException | SecurityException e) {
            if (!NodeStatus.FAILED.name().equals(contextNode.getStatus())) {
                markNodeFailed(contextNode, "CONTEXT_PACK_FAILED", e.getMessage());
                finishRun(run, RunStatus.FAILED, e.getMessage());
            }
            throw e;
        } catch (Exception e) {
            markNodeFailed(contextNode, "CONTEXT_PACK_ERROR", e.getMessage());
            finishRun(run, RunStatus.FAILED, "上下文打包失败：" + e.getMessage());
            throw new IllegalStateException("上下文打包失败：" + e.getMessage(), e);
        }

        // 节点 2：生成技术方案并落 PLAN 制品（IN_REVIEW）
        AiArtifact planArtifact;
        String planContent;
        try {
            markNodeRunning(planNode);
            planContent = generatePlanContent(run, planNode, repo, title, goal, workBranch, bundle);
            String evidenceJson = writeJson(bundle.factIds());
            AiArtifact created = artifactService.create(ownerUserId, req.projectId(),
                    new AiArtifactService.ArtifactCreateRequest(
                            "[方案] " + title,
                            AiArtifactService.KIND_PLAN,
                            planContent,
                            evidenceJson,
                            repo.getId(),
                            workBranch,
                            req.projectId(),
                            run.getRunNo(),
                            run.getId(),
                            planNode.getId(),
                            planNode.getAttempt(),
                            null,
                            null,
                            null));
            planArtifact = artifactService.submit(ownerUserId, created.getId());
            String planOut = writeJson(Map.of(
                    "planArtifactId", planArtifact.getId(),
                    "branch", workBranch,
                    "repoId", repo.getId(),
                    "factIds", bundle.factIds(),
                    "title", title));
            markNodeSucceeded(planNode, planOut);
        } catch (Exception e) {
            markNodeFailed(planNode, "PLAN_FAILED", e.getMessage());
            finishRun(run, RunStatus.FAILED, "技术方案生成失败：" + e.getMessage());
            throw new IllegalStateException("技术方案生成失败：" + e.getMessage(), e);
        }

        // 节点 3：方案闸门（默认启用）或直通编码
        if (skipPlanGate) {
            markNodeRunning(gateNode);
            markNodeSucceeded(gateNode, writeJson(Map.of("skipped", true)));
            return executeCodeExec(run, codeExecNode, repo, title, goal, planContent,
                    workBranch, bundle.factIds());
        }

        markNodeRunning(gateNode);
        gateNode.setStatus(NodeStatus.WAITING_GATE.name());
        gateNode.setOutputJson(writeJson(Map.of(
                "planArtifactId", planArtifact.getId(),
                "branch", workBranch,
                "repoName", repo.getName(),
                "rejectTo", NODE_PLAN)));
        nodeMapper.updateById(gateNode);

        String question = String.format(
                "请审批技术方案「%s」（目标仓库：%s，工作分支：%s，打回将回到 %s 节点）",
                title, repo.getName(), workBranch, NODE_PLAN);
        AiGate gate = gateService.request(run.getId(), gateNode.getId(), ownerUserId,
                question, LocalDateTime.now().plusHours(24));

        run.setStatus(RunStatus.WAITING_HUMAN.name());
        run.setLeaseOwner(null);
        run.setLeaseExpiresAt(null);
        run.setSummary("技术方案已生成（闸门 #" + gate.getId() + "），等待人工拍板后启动云端编码");
        run.setUpdatedAt(LocalDateTime.now());
        runMapper.updateById(run);
        return run;
    }

    /**
     * 审批通过后异步续跑（事务提交后调度，避免阻塞 HTTP 响应与行锁冲突）。
     */
    public void resumeAfterGateApprovedAsync(Long runId) {
        if (runId == null) {
            return;
        }
        Runnable task = () -> CompletableFuture.runAsync(() -> {
            try {
                resumeAfterGateApproved(runId);
            } catch (Exception e) {
                log.warn("CODE_TASK runId={} 审批后续跑异常：{}", runId, e.getMessage());
            }
        });
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    task.run();
                }
            });
        } else {
            task.run();
        }
    }

    /**
     * 同步续跑入口：审批通过 {@code plan_gate} 后推进 {@code code_exec}。
     */
    public AiRun resumeAfterGateApproved(Long runId) {
        AiRun run = runMapper.selectById(runId);
        if (run == null) {
            throw new IllegalArgumentException("run 不存在：" + runId);
        }
        if (!KIND_CODE_TASK.equals(run.getKind())) {
            return run;
        }
        List<AiRunNode> nodes = nodeMapper.selectList(Wrappers.<AiRunNode>lambdaQuery()
                .eq(AiRunNode::getRunId, runId)
                .orderByAsc(AiRunNode::getSeq));
        AiRunNode contextNode = findNode(nodes, NODE_CONTEXT_PACK);
        AiRunNode planNode = findNode(nodes, NODE_PLAN);
        AiRunNode gateNode = findNode(nodes, NODE_PLAN_GATE);
        AiRunNode codeExecNode = findNode(nodes, NODE_CODE_EXEC);
        if (contextNode == null || planNode == null || gateNode == null || codeExecNode == null) {
            throw new IllegalStateException("CODE_TASK 节点不完整：runId=" + runId);
        }
        if (!NodeStatus.SUCCEEDED.name().equals(gateNode.getStatus())) {
            throw new IllegalStateException("方案闸门尚未审批通过，不能启动编码：runId=" + runId);
        }
        if (NodeStatus.SUCCEEDED.name().equals(codeExecNode.getStatus())) {
            return run;
        }

        JsonNode meta = readJson(codeExecNode.getInputJson());
        JsonNode contextOut = readJson(contextNode.getOutputJson());
        JsonNode planOut = readJson(planNode.getOutputJson());

        long repoId = meta.path("repoId").asLong(0L);
        String title = meta.path("title").asText("云端编码任务 " + run.getRunNo());
        String goal = meta.path("goal").asText("");
        String workBranch = LoopForgeExecutor.validateWorkBranch(
                meta.path("workBranch").asText("ai/" + run.getRunNo()));
        List<Long> factIds = extractLongList(contextOut.path("factIds"));
        String planContent = loadPlanContent(planOut.path("planArtifactId").asLong(0L), goal);

        ProjectGitRepo repo;
        try {
            repo = requireEnabledProjectRepo(run.getProjectId(), repoId);
            checkExecutionGuardrails(run.getId());
        } catch (RuntimeException e) {
            markNodeFailed(codeExecNode, "GUARDRAIL_REJECTED", e.getMessage());
            finishRun(run, RunStatus.FAILED, e.getMessage());
            throw e;
        }

        run.setStatus(RunStatus.RUNNING.name());
        run.setEpoch((run.getEpoch() == null ? 0 : run.getEpoch()) + 1);
        run.setLeaseOwner("code-task");
        run.setLeaseExpiresAt(LocalDateTime.now().plusMinutes(30));
        run.setSummary("方案已通过，正在执行 LoopForge 云端编码");
        run.setUpdatedAt(LocalDateTime.now());
        runMapper.updateById(run);

        return executeCodeExec(run, codeExecNode, repo, title, goal, planContent, workBranch, factIds);
    }

    /**
     * 方案闸门被驳回时，清晰更新 run 状态为 CANCELLED（不静默卡死在 WAITING_HUMAN）。
     */
    public void handleGateRejected(Long runId, String reason) {
        if (runId == null) {
            return;
        }
        AiRun run = runMapper.selectById(runId);
        if (run == null || !KIND_CODE_TASK.equals(run.getKind())) {
            return;
        }
        String summary = StringUtils.hasText(reason)
                ? "方案已打回：" + truncate(reason.strip(), 400)
                : "方案已打回，编码任务已终止";
        finishRun(run, RunStatus.CANCELLED, summary);
    }

    /**
     * 磁盘空间与并发上限硬护栏检查。
     */
    public void checkExecutionGuardrails(Long excludeRunId) {
        long minGib = Math.max(0L, loopForgeProperties.getMinFreeDiskGib());
        if (minGib > 0L) {
            String pathStr = StringUtils.hasText(loopForgeProperties.getDiskCheckPath())
                    ? loopForgeProperties.getDiskCheckPath().strip() : ".";
            long usableBytes;
            try {
                usableBytes = diskSpaceProvider.usableBytes(Path.of(pathStr));
            } catch (IOException e) {
                throw new IllegalStateException("无法检测宿主机磁盘可用空间，已熔断编码任务：" + e.getMessage(), e);
            }
            long usableGib = usableBytes / BYTES_PER_GIB;
            if (usableGib < minGib) {
                throw new IllegalStateException(String.format(
                        "服务器可用磁盘不足（当前 %d GiB < %d GiB），已熔断编码任务，请先清理磁盘",
                        usableGib, minGib));
            }
        }

        int maxConcurrent = Math.max(1, loopForgeProperties.getMaxConcurrent());
        var query = Wrappers.<AiRun>lambdaQuery()
                .eq(AiRun::getKind, KIND_CODE_TASK)
                .eq(AiRun::getStatus, RunStatus.RUNNING.name());
        if (excludeRunId != null) {
            query.ne(AiRun::getId, excludeRunId);
        }
        Long running = runMapper.selectCount(query);
        if (running != null && running >= maxConcurrent) {
            throw new IllegalStateException("当前已有云端编码任务正在执行，请稍后再试");
        }
    }

    /** 列出某次 run 的全部节点。 */
    public List<AiRunNode> listNodes(Long runId) {
        return nodeMapper.selectList(Wrappers.<AiRunNode>lambdaQuery()
                .eq(AiRunNode::getRunId, runId)
                .orderByAsc(AiRunNode::getSeq));
    }

    // ==================== 内部执行逻辑 ====================

    private AiRun executeCodeExec(AiRun run, AiRunNode codeExecNode, ProjectGitRepo repo,
                                  String title, String goal, String planContent,
                                  String workBranch, List<Long> factIds) {
        checkExecutionGuardrails(run.getId());
        markNodeRunning(codeExecNode);

        // 幂等键：防崩溃重跑重复派发 LoopForge 或重复建 MR
        String actionKey = sha256(run.getProjectId() + ":" + repo.getId() + ":"
                + run.getId() + ":" + workBranch + ":loopforge_dispatch");
        AiInvocation existing = invocationMapper.selectOne(Wrappers.<AiInvocation>lambdaQuery()
                .eq(AiInvocation::getRunId, run.getId())
                .eq(AiInvocation::getLogicalActionKey, actionKey)
                .last("limit 1"));
        if (existing != null) {
            if ("SUCCEEDED".equals(existing.getStatus())) {
                log.info("CODE_TASK runId={} 命中 ai_invocation 幂等记录 id={}，不重复派发 LoopForge",
                        run.getId(), existing.getId());
                markNodeSucceeded(codeExecNode, existing.getResultJson());
                finishRun(run, RunStatus.SUCCEEDED, "命中历史执行记录，已复用结果（未重复建 MR）");
                return run;
            }
            if ("STARTED".equals(existing.getStatus()) || "UNKNOWN".equals(existing.getStatus())) {
                String msg = "检测到未决的 LoopForge 调用记录（invocation #" + existing.getId()
                        + "），请先核对实际分支/MR 状态，禁止重复派发";
                markNodeUnknown(codeExecNode, msg);
                finishRun(run, RunStatus.PARTIAL, msg);
                return run;
            }
        }

        // 校验 LoopForge 必要配置（绝不静默伪造成功）
        String configError = validateLoopForgeConfig(repo);
        if (configError != null) {
            markNodeFailed(codeExecNode, "LOOPFORGE_CONFIG_MISSING", configError);
            finishRun(run, RunStatus.FAILED, configError);
            return run;
        }

        // 前置写 ai_invocation（必须早于任何副作用）
        AiInvocation invocation = new AiInvocation();
        invocation.setRunId(run.getId());
        invocation.setNodeId(codeExecNode.getId());
        invocation.setAttempt(codeExecNode.getAttempt());
        invocation.setCallId("lf-" + run.getId() + "-" + codeExecNode.getAttempt());
        invocation.setLogicalActionKey(actionKey);
        invocation.setToolName("loopforge_dispatch");
        invocation.setArgsJson(writeJson(Map.of(
                "repoId", repo.getId(),
                "loopforgeProjectId", repo.getLoopforgeProjectId(),
                "loopforgeRepositoryId", repo.getLoopforgeRepositoryId(),
                "workBranch", workBranch,
                "baseBranch", StringUtils.hasText(repo.getDefaultBranch()) ? repo.getDefaultBranch() : "main")));
        invocation.setStatus("STARTED");
        invocation.setStartedAt(LocalDateTime.now());
        invocationMapper.insert(invocation);

        AgentExecutor executor = executorRegistry.require(LoopForgeExecutor.KIND);
        Map<String, String> env = new LinkedHashMap<>();
        env.put("loopforgeProjectId", repo.getLoopforgeProjectId());
        env.put("loopforgeRepositoryId", repo.getLoopforgeRepositoryId());
        if (StringUtils.hasText(repo.getLoopforgeWorkflowId())) {
            env.put("loopforgeWorkflowId", repo.getLoopforgeWorkflowId());
        }
        env.put("baseBranch", StringUtils.hasText(repo.getDefaultBranch()) ? repo.getDefaultBranch() : "main");
        env.put("workBranch", workBranch);
        env.put("title", title);

        String prompt = buildCodeExecPrompt(title, goal, planContent, workBranch);
        AgentExecutor.ExecRequest execRequest = new AgentExecutor.ExecRequest(
                String.valueOf(run.getId()),
                String.valueOf(codeExecNode.getId()),
                codeExecNode.getAttempt(),
                run.getOwnerUserId(),
                run.getProjectId(),
                "请严格按已批准的技术方案在工作分支实现并提交 Draft PR/MR，严禁合并主分支。",
                prompt,
                null,
                List.of(),
                env);

        StringBuilder capturedText = new StringBuilder();
        AtomicReference<String> finishSummary = new AtomicReference<>("");
        AgentExecutor.ExecSink sink = new AgentExecutor.ExecSink() {
            @Override
            public void onSession(String executorSessionId) {
                codeExecNode.setExecutorSessionId(executorSessionId);
                nodeMapper.updateById(codeExecNode);
            }

            @Override
            public void onText(String delta) {
                if (delta != null) {
                    capturedText.append(delta);
                }
            }

            @Override
            public void onThinking(String delta) {
            }

            @Override
            public void onToolCall(String callId, String toolName, String argsJson) {
            }

            @Override
            public void onToolResult(String callId, String resultJson, boolean isError) {
            }

            @Override
            public void onFinish(AgentExecutor.ExecOutcome outcome, String summary) {
                if (summary != null) {
                    finishSummary.set(summary);
                }
            }
        };

        AgentExecutor.ExecOutcome outcome;
        try {
            AgentExecutor.ExecHandle handle = executor.start(execRequest, sink);
            long timeoutSec = Math.max(10L, loopForgeProperties.getTimeoutSeconds());
            outcome = handle.await(Duration.ofSeconds(timeoutSec));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            outcome = AgentExecutor.ExecOutcome.UNKNOWN;
            finishSummary.set("等待 LoopForge 编码结果被中断，请核对实际状态");
        } catch (Exception e) {
            outcome = AgentExecutor.ExecOutcome.FAILED;
            finishSummary.set("LoopForge 调用异常：" + e.getMessage());
        }

        String rawOutput = capturedText.toString();
        JsonNode resultJson = readJson(rawOutput);

        if (outcome == AgentExecutor.ExecOutcome.OK) {
            String resultBranch = StringUtils.hasText(resultJson.path("branch").asText(null))
                    ? resultJson.path("branch").asText() : workBranch;
            String mrUrl = blankToNull(resultJson.path("mrUrl").asText(null));
            String commitSha = blankToNull(resultJson.path("commitSha").asText(null));
            String testSummary = blankToNull(resultJson.path("testSummary").asText(null));

            invocation.setStatus("SUCCEEDED");
            invocation.setResultJson(StringUtils.hasText(rawOutput) ? rawOutput : "{}");
            invocation.setFinishedAt(LocalDateTime.now());
            invocationMapper.updateById(invocation);

            String patchContent = buildPatchArtifactContent(title, resultBranch, mrUrl, commitSha,
                    testSummary, finishSummary.get());
            String evidenceJson = writeJson(factIds == null || factIds.isEmpty() ? List.of() : factIds);
            AiArtifact patchCreated = artifactService.create(run.getOwnerUserId(), run.getProjectId(),
                    new AiArtifactService.ArtifactCreateRequest(
                            "[代码] " + title,
                            AiArtifactService.KIND_PATCH,
                            patchContent,
                            evidenceJson,
                            repo.getId(),
                            resultBranch,
                            run.getProjectId(),
                            run.getRunNo(),
                            run.getId(),
                            codeExecNode.getId(),
                            codeExecNode.getAttempt(),
                            mrUrl,
                            commitSha,
                            testSummary));
            artifactService.submit(run.getOwnerUserId(), patchCreated.getId());

            markNodeSucceeded(codeExecNode, StringUtils.hasText(rawOutput) ? rawOutput : "{}");
            String runSummary = StringUtils.hasText(mrUrl)
                    ? "云端编码已完成，Draft PR/MR：" + mrUrl
                    : "云端编码已完成，工作分支：" + resultBranch;
            finishRun(run, RunStatus.SUCCEEDED, runSummary);
            return run;
        }

        if (outcome == AgentExecutor.ExecOutcome.UNKNOWN) {
            invocation.setStatus("UNKNOWN");
            invocation.setResultJson(StringUtils.hasText(rawOutput) ? rawOutput : null);
            invocation.setFinishedAt(LocalDateTime.now());
            invocationMapper.updateById(invocation);

            String msg = StringUtils.hasText(finishSummary.get())
                    ? finishSummary.get() : "云端编码结果未知，请核对 LoopForge 实际分支与 MR 状态";
            markNodeUnknown(codeExecNode, msg);
            finishRun(run, RunStatus.PARTIAL, msg);
            return run;
        }

        invocation.setStatus("FAILED");
        invocation.setErrorCode(outcome.name());
        invocation.setResultJson(StringUtils.hasText(rawOutput) ? rawOutput : null);
        invocation.setFinishedAt(LocalDateTime.now());
        invocationMapper.updateById(invocation);

        String err = StringUtils.hasText(finishSummary.get())
                ? finishSummary.get() : "LoopForge 编码执行失败";
        markNodeFailed(codeExecNode, outcome.name(), err);
        finishRun(run, RunStatus.FAILED, err);
        return run;
    }

    private String generatePlanContent(AiRun run, AiRunNode planNode, ProjectGitRepo repo,
                                       String title, String goal, String workBranch,
                                       ProjectContextPackager.ContextBundle bundle) {
        if (executorRegistry != null && executorRegistry.supports("sidecar")) {
            try {
                AgentExecutor sidecar = executorRegistry.require("sidecar");
                StringBuilder text = new StringBuilder();
                AgentExecutor.ExecRequest req = new AgentExecutor.ExecRequest(
                        String.valueOf(run.getId()),
                        String.valueOf(planNode.getId()),
                        planNode.getAttempt(),
                        run.getOwnerUserId(),
                        run.getProjectId(),
                        "你是合拍项目的技术方案架构师。请基于提供的项目事实，输出简洁可执行的技术方案（含改造范围、风险点、验证方案），引用证据时标注 [fact:<id>]。",
                        "任务标题：" + title + "\n目标仓库：" + repo.getName() + "（分支 " + workBranch
                                + "）\n任务目标：" + goal + "\n\n" + bundle.markdown(),
                        null,
                        List.of(),
                        Map.of());
                AgentExecutor.ExecHandle handle = sidecar.start(req, new AgentExecutor.ExecSink() {
                    @Override public void onSession(String id) {}
                    @Override public void onText(String delta) { if (delta != null) text.append(delta); }
                    @Override public void onThinking(String delta) {}
                    @Override public void onToolCall(String c, String t, String a) {}
                    @Override public void onToolResult(String c, String r, boolean e) {}
                    @Override public void onFinish(AgentExecutor.ExecOutcome o, String s) {}
                });
                AgentExecutor.ExecOutcome out = handle.await(Duration.ofSeconds(60));
                if (out == AgentExecutor.ExecOutcome.OK && StringUtils.hasText(text.toString())) {
                    return text.toString().strip();
                }
            } catch (Exception e) {
                log.info("sidecar 方案生成不可用，降级为结构化方案草稿：{}", e.getMessage());
            }
        }
        return "## 技术实现方案草稿\n\n"
                + "- **任务标题**：" + title + "\n"
                + "- **目标仓库**：" + repo.getName() + "（" + repo.getRepoUrl() + "）\n"
                + "- **工作分支**：`" + workBranch + "`（基于 `"
                + (StringUtils.hasText(repo.getDefaultBranch()) ? repo.getDefaultBranch() : "main")
                + "`，严禁自动合并主干）\n"
                + "- **任务目标**：" + goal + "\n"
                + "- **引用证据**：" + bundle.factIds().stream().map(id -> "[fact:" + id + "]")
                .reduce((a, b) -> a + ", " + b).orElse("无") + "\n\n"
                + "### 打包上下文摘要\n\n"
                + bundle.summary() + "\n";
    }

    private String validateLoopForgeConfig(ProjectGitRepo repo) {
        if (!loopForgeProperties.isEnabled()) {
            return "LoopForge 云端编码尚未启用（缺少配置 ai.loopforge.enabled=true）";
        }
        if (!StringUtils.hasText(loopForgeProperties.getApiToken())) {
            return "LoopForge API Token 未配置（缺少环境变量 AI_LOOPFORGE_API_TOKEN）";
        }
        if (!StringUtils.hasText(repo.getLoopforgeProjectId())) {
            return "目标仓库「" + repo.getName() + "」尚未配置 LoopForge 项目 ID（loopforgeProjectId）";
        }
        if (!StringUtils.hasText(repo.getLoopforgeRepositoryId())) {
            return "目标仓库「" + repo.getName() + "」尚未配置 LoopForge 仓库 ID（loopforgeRepositoryId）";
        }
        if (executorRegistry == null || !executorRegistry.supports(LoopForgeExecutor.KIND)) {
            return "未注册 LoopForge 执行器插槽";
        }
        return null;
    }

    private ProjectGitRepo requireEnabledProjectRepo(Long projectId, Long repoId) {
        ProjectGitRepo repo = gitRepoMapper.selectById(repoId);
        if (repo == null || !Objects.equals(repo.getProjectId(), projectId)) {
            throw new IllegalArgumentException("代码仓库不存在或不属于该项目");
        }
        if (!Integer.valueOf(1).equals(repo.getEnabled())) {
            throw new IllegalArgumentException("目标代码仓库已停用，请先启用后再发起编码");
        }
        return repo;
    }

    private AiRun createRun(Long ownerUserId, Long projectId, String title) {
        LocalDateTime now = LocalDateTime.now();
        LocalDate today = now.toLocalDate();
        String suffix = String.format("%04x", ThreadLocalRandom.current().nextInt(0x10000));
        AiRun run = new AiRun();
        run.setRunNo("CT-" + today.format(DAY) + "-" + now.format(TIME) + "-" + suffix);
        run.setKind(KIND_CODE_TASK);
        run.setSopCode(SOP_CODE);
        run.setSopVersion(SOP_VERSION);
        run.setProjectId(projectId);
        run.setOwnerUserId(ownerUserId);
        run.setBizDate(today);
        run.setTriggerSource("API");
        run.setStatus(RunStatus.RUNNING.name());
        run.setEpoch(1);
        run.setLeaseOwner("code-task");
        run.setLeaseExpiresAt(now.plusMinutes(30));
        run.setAttempt(1);
        run.setSummary("云端编码任务已启动：" + truncate(title, 200));
        run.setStartedAt(now);
        run.setCreatedAt(now);
        run.setUpdatedAt(now);
        try {
            runMapper.insert(run);
        } catch (DuplicateKeyException e) {
            // 同日同项目同成员发起多条编码任务时，附加短后缀避免命中 uk_run_biz 冲突
            run.setSopCode(SOP_CODE + "-" + suffix);
            runMapper.insert(run);
        }
        return run;
    }

    private AiRunNode insertNode(Long runId, String nodeKey, int seq, String executorKind,
                                 String deps, int gateRequired, String inputJson) {
        AiRunNode node = new AiRunNode();
        node.setRunId(runId);
        node.setNodeKey(nodeKey);
        node.setSeq(seq);
        node.setExecutorKind(executorKind);
        node.setStatus(NodeStatus.PENDING.name());
        node.setAttempt(0);
        node.setMaxAttempt(2);
        node.setReworkCount(0);
        node.setEpoch(1);
        node.setDeps(deps);
        node.setGateRequired(gateRequired);
        node.setInputJson(inputJson);
        nodeMapper.insert(node);
        return node;
    }

    private void markNodeRunning(AiRunNode node) {
        node.setStatus(NodeStatus.RUNNING.name());
        node.setAttempt((node.getAttempt() == null ? 0 : node.getAttempt()) + 1);
        node.setStartedAt(LocalDateTime.now());
        node.setFinishedAt(null);
        node.setErrorCode(null);
        node.setErrorMessage(null);
        nodeMapper.updateById(node);
    }

    private void markNodeSucceeded(AiRunNode node, String outputJson) {
        node.setStatus(NodeStatus.SUCCEEDED.name());
        node.setOutputJson(outputJson);
        node.setFinishedAt(LocalDateTime.now());
        nodeMapper.updateById(node);
    }

    private void markNodeFailed(AiRunNode node, String errorCode, String errorMessage) {
        node.setStatus(NodeStatus.FAILED.name());
        node.setErrorCode(errorCode);
        node.setErrorMessage(truncate(errorMessage, 900));
        node.setFinishedAt(LocalDateTime.now());
        nodeMapper.updateById(node);
    }

    private void markNodeUnknown(AiRunNode node, String errorMessage) {
        node.setStatus(NodeStatus.UNKNOWN.name());
        node.setErrorCode("UNKNOWN_OUTCOME");
        node.setErrorMessage(truncate(errorMessage, 900));
        node.setFinishedAt(LocalDateTime.now());
        nodeMapper.updateById(node);
    }

    private void finishRun(AiRun run, RunStatus status, String summary) {
        LocalDateTime now = LocalDateTime.now();
        run.setStatus(status.name());
        run.setSummary(truncate(summary, 950));
        run.setLeaseOwner(null);
        run.setLeaseExpiresAt(null);
        if (status.isTerminal()) {
            run.setFinishedAt(now);
        }
        run.setUpdatedAt(now);
        runMapper.updateById(run);
    }

    private String loadPlanContent(Long planArtifactId, String fallbackGoal) {
        if (planArtifactId != null && planArtifactId > 0) {
            try {
                AiArtifact artifact = artifactService.get(planArtifactId);
                if (artifact != null && StringUtils.hasText(artifact.getContent())) {
                    return artifact.getContent();
                }
            } catch (Exception ignored) {
                // 回退到任务目标
            }
        }
        return fallbackGoal;
    }

    private static String buildCodeExecPrompt(String title, String goal, String planContent,
                                              String workBranch) {
        return "任务标题：" + title + "\n"
                + "工作分支（禁止改主分支）：" + workBranch + "\n"
                + "任务目标：" + goal + "\n\n"
                + "已批准的技术方案：\n" + (planContent == null ? "" : planContent);
    }

    private static String buildPatchArtifactContent(String title, String branch, String mrUrl,
                                                    String commitSha, String testSummary,
                                                    String summary) {
        StringBuilder sb = new StringBuilder();
        sb.append("## 云端编码交付摘要\n\n");
        sb.append("- **任务**：").append(title).append("\n");
        sb.append("- **工作分支**：`").append(branch).append("`\n");
        if (StringUtils.hasText(commitSha)) {
            sb.append("- **Commit SHA**：`").append(commitSha).append("`\n");
        }
        if (StringUtils.hasText(mrUrl)) {
            sb.append("- **Draft PR/MR**：").append(mrUrl).append("\n");
        }
        if (StringUtils.hasText(testSummary)) {
            sb.append("\n### 单测与验证摘要\n\n").append(testSummary).append("\n");
        }
        if (StringUtils.hasText(summary)) {
            sb.append("\n### 执行器说明\n\n").append(summary).append("\n");
        }
        return sb.toString();
    }

    private static AiRunNode findNode(List<AiRunNode> nodes, String key) {
        return nodes.stream().filter(n -> key.equals(n.getNodeKey())).findFirst().orElse(null);
    }

    private String writeJson(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (Exception e) {
            return "{}";
        }
    }

    private JsonNode readJson(String raw) {
        if (!StringUtils.hasText(raw)) {
            return objectMapper.createObjectNode();
        }
        try {
            return objectMapper.readTree(raw);
        } catch (Exception e) {
            ObjectNode empty = objectMapper.createObjectNode();
            return empty;
        }
    }

    private static List<Long> extractLongList(JsonNode array) {
        List<Long> ids = new ArrayList<>();
        if (array != null && array.isArray()) {
            for (JsonNode item : array) {
                if (item.isIntegralNumber() && item.asLong() > 0) {
                    ids.add(item.asLong());
                }
            }
        }
        return ids;
    }

    private static long defaultUsableBytes(Path path) throws IOException {
        Path target = path == null ? Path.of(".") : path.toAbsolutePath();
        while (target != null && !Files.exists(target)) {
            target = target.getParent();
        }
        if (target == null) {
            target = Path.of(".").toAbsolutePath();
        }
        return Files.getFileStore(target).getUsableSpace();
    }

    private static String sha256(String text) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(text.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 不可用", e);
        }
    }

    private static String blankToNull(String value) {
        return StringUtils.hasText(value) ? value.strip() : null;
    }

    private static String truncate(String value, int max) {
        if (value == null || value.length() <= max) {
            return value == null ? "" : value;
        }
        return value.substring(0, max) + "…";
    }
}

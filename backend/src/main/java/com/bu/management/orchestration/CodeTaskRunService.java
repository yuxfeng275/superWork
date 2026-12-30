package com.bu.management.orchestration;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.bu.management.config.PiRunnerProperties;
import com.bu.management.config.YunxiaoRuntimeConfig;
import com.bu.management.entity.AiArtifact;
import com.bu.management.entity.AiGate;
import com.bu.management.entity.AiInvocation;
import com.bu.management.entity.AiRun;
import com.bu.management.entity.AiRunNode;
import com.bu.management.entity.Project;
import com.bu.management.entity.ProjectGitRepo;
import com.bu.management.executor.AgentExecutor;
import com.bu.management.executor.ExecutorRegistry;
import com.bu.management.executor.LoopForgeExecutor;
import com.bu.management.executor.PiRunnerExecutor;
import com.bu.management.integration.LoopForgeClient;
import com.bu.management.integration.PiRunnerClient;
import com.bu.management.mapper.AiGateMapper;
import com.bu.management.mapper.AiInvocationMapper;
import com.bu.management.mapper.AiRunMapper;
import com.bu.management.mapper.AiRunNodeMapper;
import com.bu.management.mapper.ProjectGitRepoMapper;
import com.bu.management.mapper.ProjectMapper;
import com.bu.management.service.AiArtifactService;
import com.bu.management.service.AiModelConfigService;
import com.bu.management.service.ProjectFactAccessGuard;
import com.bu.management.service.YunxiaoConfigService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.annotation.PreDestroy;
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
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.util.StringUtils;

/**
 * 编码交付编排服务：统一上下文打包 → 技术方案 → 方案闸门（默认启用）→ 内置 {@code pi-runner} 隔离容器提 Draft PR/MR。
 *
 * <p>核心硬护栏：
 * <ol>
 *   <li>独立有界编排线程池（绝不与 {@code ForkJoinPool.commonPool()} 混用）；</li>
 *   <li>互斥临界区执行磁盘熔断（{@code >= 30 GiB}）+ 活跃 {@code code_exec} 并发检查 + 节点 CAS 抢占，消除 TOCTOU；</li>
 *   <li>分支名强制由服务端生成 {@code ai/<runNo>}，严禁推送受保护分支，绝不提供自动合并；</li>
 *   <li>前置写 {@code ai_invocation} 幂等键并捕获 {@link DuplicateKeyException}，防止崩溃重跑重复建 MR；</li>
 *   <li>{@code cancel} / {@code reconcile} / 崩溃恢复兼容识别新 {@code pi_runner_dispatch} 与历史 {@code loopforge_dispatch}。</li>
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

    public static final String TOOL_PI_RUNNER_DISPATCH = "pi_runner_dispatch";
    public static final String TOOL_LOOPFORGE_DISPATCH = "loopforge_dispatch";
    public static final List<String> DISPATCH_TOOL_NAMES =
            List.of(TOOL_PI_RUNNER_DISPATCH, TOOL_LOOPFORGE_DISPATCH);

    private static final int MAX_LOGS_TAIL_CHARS = 4000;
    private static final int MAX_DIFF_SUMMARY_CHARS = 2000;

    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("yyyyMMdd");
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("HHmmss");
    private static final long BYTES_PER_GIB = 1024L * 1024L * 1024L;
    /**
     * ai_run_node.output_json 在 V150__ai_run_core.sql 中为 MySQL JSON 列（无 500 字截断限制），
     * 上限放宽至 16000 字符以完整保留已审批方案摘要，同时防止单节点输出 JSON 无限膨胀。
     */
    public static final int MAX_PLAN_SUMMARY_CHARS = 16_000;

    /** 单机编排临界区锁：串行化「磁盘校验 + code_exec 并发计数 + 节点 CAS 抢占」，防止两单同时过闸击穿 maxConcurrent。 */
    private final Object execGuardLock = new Object();

    /** 独立有界编排线程池，与 PiRunnerExecutor 内部 IO 轮询池隔离，避免嵌套阻塞死锁。 */
    private final ExecutorService orchestrationExecutor;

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
    private final PiRunnerProperties piRunnerProperties;
    private final ObjectMapper objectMapper;
    private final DiskSpaceProvider diskSpaceProvider;
    private final PiRunnerClient piRunnerClient;
    private final LoopForgeClient loopForgeClient;
    private final AiGateMapper gateMapper;
    private final ProjectMapper projectMapper;
    @Autowired(required = false)
    private AiModelConfigService aiModelConfigService;
    @Autowired(required = false)
    private YunxiaoConfigService yunxiaoConfigService;
    private final Function<String, String> envLookup;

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
            PiRunnerProperties piRunnerProperties,
            ObjectMapper objectMapper,
            PiRunnerClient piRunnerClient,
            LoopForgeClient loopForgeClient,
            AiGateMapper gateMapper,
            ProjectMapper projectMapper) {
        this(runMapper, nodeMapper, invocationMapper, gitRepoMapper, accessGuard,
                contextPackager, artifactService, gateService, executorRegistry,
                piRunnerProperties, objectMapper, CodeTaskRunService::defaultUsableBytes,
                piRunnerClient, loopForgeClient, gateMapper, projectMapper,
                null, null, System::getenv);
    }

    /** 便于单测注入磁盘探测、模型/云效服务及环境变量查找器。 */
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
            PiRunnerProperties piRunnerProperties,
            ObjectMapper objectMapper,
            DiskSpaceProvider diskSpaceProvider,
            PiRunnerClient piRunnerClient,
            LoopForgeClient loopForgeClient,
            AiGateMapper gateMapper,
            ProjectMapper projectMapper,
            AiModelConfigService aiModelConfigService,
            YunxiaoConfigService yunxiaoConfigService,
            Function<String, String> envLookup) {
        this.runMapper = runMapper;
        this.nodeMapper = nodeMapper;
        this.invocationMapper = invocationMapper;
        this.gitRepoMapper = gitRepoMapper;
        this.accessGuard = accessGuard;
        this.contextPackager = contextPackager;
        this.artifactService = artifactService;
        this.gateService = gateService;
        this.executorRegistry = executorRegistry;
        this.piRunnerProperties = piRunnerProperties;
        this.objectMapper = objectMapper;
        this.diskSpaceProvider = diskSpaceProvider;
        this.piRunnerClient = piRunnerClient;
        this.loopForgeClient = loopForgeClient;
        this.gateMapper = gateMapper;
        this.projectMapper = projectMapper;
        this.aiModelConfigService = aiModelConfigService;
        this.yunxiaoConfigService = yunxiaoConfigService;
        this.envLookup = envLookup == null ? System::getenv : envLookup;
        AtomicInteger seq = new AtomicInteger(1);
        this.orchestrationExecutor = Executors.newFixedThreadPool(2, runnable -> {
            Thread t = new Thread(runnable, "code-task-orch-" + seq.getAndIncrement());
            t.setDaemon(true);
            return t;
        });
    }

    @PreDestroy
    public void shutdown() {
        orchestrationExecutor.shutdown();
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
        String title = req.title().strip();
        String goal = req.goal().strip();

        // 先打包并校验项目事实非空，再创建 ai_run，避免空事实时写入失败脏记录
        ProjectContextPackager.ContextBundle bundle =
                contextPackager.pack(ownerUserId, req.projectId(), goal, req.factIds());
        if (bundle.factIds().isEmpty()) {
            throw new IllegalArgumentException("请先在项目空间补充至少一条业务事实或文件后再发起");
        }
        if (skipPlanGate) {
            checkExecutionGuardrails(null);
        }

        AiRun run = createRun(ownerUserId, req.projectId(), title);
        String workBranch = LoopForgeExecutor.validateWorkBranch("ai/" + run.getRunNo());

        String metaJson = writeJson(Map.of(
                "repoId", repo.getId(),
                "title", title,
                "goal", goal,
                "workBranch", workBranch,
                "skipPlanGate", skipPlanGate,
                "factIds", bundle.factIds()));

        AiRunNode contextNode = insertNode(run.getId(), NODE_CONTEXT_PACK, 1, "none", "[]", 0, metaJson);
        AiRunNode planNode = insertNode(run.getId(), NODE_PLAN, 2, "sidecar",
                "[\"" + NODE_CONTEXT_PACK + "\"]", 0, metaJson);
        AiRunNode gateNode = insertNode(run.getId(), NODE_PLAN_GATE, 3, "none",
                "[\"" + NODE_PLAN + "\"]", skipPlanGate ? 0 : 1, metaJson);
        AiRunNode codeExecNode = insertNode(run.getId(), NODE_CODE_EXEC, 4, PiRunnerExecutor.KIND,
                "[\"" + NODE_PLAN_GATE + "\"]", 0, metaJson);

        // 节点 1：记录统一上下文打包结果
        markNodeRunning(contextNode);
        Map<String, Object> startContextOut = new LinkedHashMap<>();
        startContextOut.put("factIds", bundle.factIds());
        startContextOut.put("factCount", bundle.factCount());
        startContextOut.put("fileIds", bundle.fileIds() == null ? List.of() : bundle.fileIds());
        startContextOut.put("fileCount", bundle.fileCount());
        startContextOut.put("summary", bundle.summary());
        startContextOut.put("workBranch", workBranch);
        startContextOut.put("repoId", repo.getId());
        markNodeSucceeded(contextNode, writeJson(startContextOut));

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
                    workBranch, bundle.factIds(), false);
        }

        markNodeRunning(gateNode);
        gateNode.setStatus(NodeStatus.WAITING_GATE.name());
        gateNode.setOutputJson(writeJson(Map.of(
                "planArtifactId", planArtifact.getId(),
                "branch", workBranch,
                "repoName", repo.getName())));
        nodeMapper.updateById(gateNode);

        String question = String.format(
                "请审批技术方案「%s」（目标仓库：%s，工作分支：%s；打回后本次编码运行将终止，可调整目标后重新发起）",
                title, repo.getName(), workBranch);
        Long gateAssignee = resolveGateAssignee(req.projectId(), ownerUserId);
        AiGate gate = gateService.request(run.getId(), gateNode.getId(), gateAssignee,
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
     * 为需求交付工作台已人工拍板的方案筹备云端编码运行（短事务、不阻塞、不重复调用 sidecar 生成方案）：
     * 校验仓库启用态与磁盘/并发硬护栏，复用已审批方案制品创建 ai_run 及标准 4 节点
     * （context_pack / plan / plan_gate 置 SUCCEEDED，code_exec 置 READY），
     * 调用方随后通过 {@link #resumeAfterGateApprovedAsync(Long)} 在事务提交后异步派发编码沙箱。
     */
    public AiRun prepareApprovedCodeRun(
            Long ownerUserId,
            CreateCodeTaskRequest req,
            Long approvedPlanArtifactId,
            String approvedPlanBody) {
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
        if (req.factIds() == null || req.factIds().isEmpty()) {
            throw new IllegalArgumentException("请先至少绑定一条项目共享事实后再发起云端编码");
        }

        ProjectGitRepo repo = requireEnabledProjectRepo(req.projectId(), req.repoId());
        String title = req.title().strip();
        String goal = req.goal().strip();
        List<Long> requestedFactIds = req.factIds();

        // 复用 ProjectContextPackager 严格校验共享事实与 PROJECT 级可共享文件，绝不硬编码 fileCount=0 或泄露私有文件
        ProjectContextPackager.ContextBundle bundle =
                contextPackager.pack(ownerUserId, req.projectId(), goal, requestedFactIds);
        if (bundle.factIds().isEmpty()) {
            throw new IllegalArgumentException("请先至少绑定一条项目共享事实后再发起云端编码");
        }
        List<Long> factIds = bundle.factIds();
        List<Long> fileIds = bundle.fileIds() == null ? List.of() : bundle.fileIds();

        checkExecutionGuardrails(null);

        AiRun run = createRun(ownerUserId, req.projectId(), title);
        String workBranch = LoopForgeExecutor.validateWorkBranch("ai/" + run.getRunNo());

        String metaJson = writeJson(Map.of(
                "repoId", repo.getId(),
                "title", title,
                "goal", goal,
                "workBranch", workBranch,
                "skipPlanGate", true,
                "factIds", factIds));

        AiRunNode contextNode = insertNode(run.getId(), NODE_CONTEXT_PACK, 1, "none", "[]", 0, metaJson);
        AiRunNode planNode = insertNode(run.getId(), NODE_PLAN, 2, "sidecar",
                "[\"" + NODE_CONTEXT_PACK + "\"]", 0, metaJson);
        AiRunNode gateNode = insertNode(run.getId(), NODE_PLAN_GATE, 3, "none",
                "[\"" + NODE_PLAN + "\"]", 0, metaJson);
        insertNode(run.getId(), NODE_CODE_EXEC, 4, PiRunnerExecutor.KIND,
                "[\"" + NODE_PLAN_GATE + "\"]", 0, metaJson);

        markNodeRunning(contextNode);
        Map<String, Object> contextOutMap = new LinkedHashMap<>();
        contextOutMap.put("factIds", factIds);
        contextOutMap.put("factCount", bundle.factCount());
        contextOutMap.put("fileIds", fileIds);
        contextOutMap.put("fileCount", bundle.fileCount());
        contextOutMap.put("summary", StringUtils.hasText(bundle.summary())
                ? bundle.summary()
                : "来自需求交付工作台已验证共享事实（" + factIds.size() + " 条）");
        contextOutMap.put("workBranch", workBranch);
        contextOutMap.put("repoId", repo.getId());
        markNodeSucceeded(contextNode, writeJson(contextOutMap));

        markNodeRunning(planNode);
        Map<String, Object> planOutMap = new LinkedHashMap<>();
        if (approvedPlanArtifactId != null) {
            planOutMap.put("planArtifactId", approvedPlanArtifactId);
        }
        planOutMap.put("branch", workBranch);
        planOutMap.put("repoId", repo.getId());
        planOutMap.put("factIds", factIds);
        planOutMap.put("title", title);
        if (StringUtils.hasText(approvedPlanBody)) {
            planOutMap.put("planSummary", truncate(approvedPlanBody.strip(), MAX_PLAN_SUMMARY_CHARS));
        }
        markNodeSucceeded(planNode, writeJson(planOutMap));

        markNodeRunning(gateNode);
        markNodeSucceeded(gateNode, writeJson(Map.of(
                "approvedBy", ownerUserId,
                "source", "delivery_workbench")));

        run.setStatus(RunStatus.RUNNING.name());
        run.setSummary("人工拍板已通过，正在异步派发云端编码沙箱（工作分支：" + workBranch + "）");
        run.setUpdatedAt(LocalDateTime.now());
        runMapper.updateById(run);
        return run;
    }

    /**
     * 审批通过后异步续跑（事务提交后提交至独立有界编排线程池，绝不阻塞 HTTP 响应）。
     */
    public void resumeAfterGateApprovedAsync(Long runId) {
        if (runId == null) {
            return;
        }
        Runnable task = () -> orchestrationExecutor.execute(() -> {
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
     *
     * <p>通过临界区 + 节点条件 CAS 防止并发重入；若因磁盘不足或并发已满被拦下，
     * 保持可恢复状态（不永久标 FAILED），清理磁盘或空闲后可重新触发续跑。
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
        // 已在执行、已完成或结果未知时幂等返回，绝不重复抢占或破坏 epoch/attempt
        if (NodeStatus.RUNNING.name().equals(codeExecNode.getStatus())
                || NodeStatus.SUCCEEDED.name().equals(codeExecNode.getStatus())
                || NodeStatus.UNKNOWN.name().equals(codeExecNode.getStatus())) {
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
        String planSummaryFallback = blankToNull(planOut.path("planSummary").asText(null));
        String planContent = loadPlanContent(
                planOut.path("planArtifactId").asLong(0L),
                planSummaryFallback != null ? planSummaryFallback : goal);

        ProjectGitRepo repo;
        try {
            repo = requireEnabledProjectRepo(run.getProjectId(), repoId);
        } catch (RuntimeException e) {
            markNodeFailed(codeExecNode, "REPO_INVALID", e.getMessage());
            finishRun(run, RunStatus.FAILED, e.getMessage());
            throw e;
        }

        return executeCodeExec(run, codeExecNode, repo, title, goal, planContent,
                workBranch, factIds, true);
    }

    /**
     * 方案闸门被驳回时，同步将 {@code plan_gate}、{@code code_exec} 与 {@code ai_run} 统一收敛为 CANCELLED，
     * 避免出现 run=CANCELLED 但节点仍停在 READY 的矛盾状态。
     */
    public void handleGateRejected(Long runId, String reason) {
        if (runId == null) {
            return;
        }
        AiRun run = runMapper.selectById(runId);
        if (run == null || !KIND_CODE_TASK.equals(run.getKind())) {
            return;
        }
        LocalDateTime now = LocalDateTime.now();
        List<AiRunNode> nodes = listNodes(runId);
        for (AiRunNode node : nodes) {
            if (NODE_PLAN_GATE.equals(node.getNodeKey()) || NODE_CODE_EXEC.equals(node.getNodeKey())) {
                if (!NodeStatus.SUCCEEDED.name().equals(node.getStatus())
                        && !NodeStatus.CANCELLED.name().equals(node.getStatus())) {
                    node.setStatus(NodeStatus.CANCELLED.name());
                    node.setFinishedAt(now);
                    nodeMapper.updateById(node);
                }
            }
        }
        String summary = StringUtils.hasText(reason)
                ? "方案已打回，本次编码运行已终止（原因：" + truncate(reason.strip(), 350) + "），可调整目标后重新发起"
                : "方案已打回，本次编码运行已终止，可调整目标后重新发起";
        finishRun(run, RunStatus.CANCELLED, summary);
    }

    /**
     * 磁盘空间与活跃 {@code code_exec} 并发上限硬护栏检查。
     * 仅统计实际进入 {@code code_exec} 阶段（RUNNING）的任务，不因方案生成阶段误占编码配额。
     */
    public void checkExecutionGuardrails(Long excludeNodeId) {
        long minGib = Math.max(0L, piRunnerProperties.getMinFreeDiskGib());
        if (minGib > 0L) {
            String pathStr = StringUtils.hasText(piRunnerProperties.getDiskCheckPath())
                    ? piRunnerProperties.getDiskCheckPath().strip() : ".";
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

        int maxConcurrent = Math.max(1, piRunnerProperties.getMaxConcurrent());
        var query = Wrappers.<AiRunNode>lambdaQuery()
                .eq(AiRunNode::getNodeKey, NODE_CODE_EXEC)
                .eq(AiRunNode::getStatus, NodeStatus.RUNNING.name());
        if (excludeNodeId != null) {
            query.ne(AiRunNode::getId, excludeNodeId);
        }
        Long running = nodeMapper.selectCount(query);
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

    /**
     * 取消运行：仅允许 PENDING/RUNNING/WAITING_HUMAN；
     * 若存在远端 {@code runnerRunId} 或历史 {@code loopforgeRunId}，best-effort 调对应客户端取消；
     * 远端未确认取消时在 {@code summary} 中显式提示「远端取消未确认，请人工复核」。
     */
    public AiRun cancelRun(Long runId, Long actorUserId) {
        if (runId == null) {
            throw new IllegalArgumentException("runId 不能为空");
        }
        AiRun run = runMapper.selectById(runId);
        if (run == null) {
            throw new IllegalArgumentException("run 不存在：" + runId);
        }
        Set<String> cancellable = Set.of(
                RunStatus.PENDING.name(),
                RunStatus.RUNNING.name(),
                RunStatus.WAITING_HUMAN.name());
        if (!cancellable.contains(run.getStatus())) {
            throw new IllegalStateException("当前状态（" + run.getStatus() + "）已终态，无法取消");
        }

        List<AiRunNode> nodes = listNodes(runId);
        AiRunNode codeExecNode = findNode(nodes, NODE_CODE_EXEC);
        AiInvocation dispatchInv = findLatestDispatchInvocation(runId);
        String remoteRunId = extractRemoteRunId(codeExecNode, dispatchInv);
        boolean legacyLoopForge = isLegacyLoopForge(codeExecNode, dispatchInv);

        boolean remoteAttempted = false;
        boolean remoteConfirmed = false;
        if (StringUtils.hasText(remoteRunId)) {
            remoteAttempted = true;
            if (legacyLoopForge) {
                if (loopForgeClient == null) {
                    log.warn("取消 runId={} 时未注入 LoopForgeClient，远端取消未确认（remoteRunId={}）",
                            runId, remoteRunId);
                } else {
                    try {
                        remoteConfirmed = loopForgeClient.cancelRun(remoteRunId);
                    } catch (Exception e) {
                        remoteConfirmed = false;
                        log.warn("取消 runId={} 调用 LoopForge.cancelRun({}) 异常：{}",
                                runId, remoteRunId, sanitizeErrorMessage(e.getMessage()));
                    }
                }
            } else {
                if (piRunnerClient == null) {
                    log.warn("取消 runId={} 时未注入 PiRunnerClient，远端取消未确认（remoteRunId={}）",
                            runId, remoteRunId);
                } else {
                    try {
                        remoteConfirmed = piRunnerClient.cancelRun(remoteRunId);
                    } catch (Exception e) {
                        remoteConfirmed = false;
                        log.warn("取消 runId={} 调用 PiRunnerClient.cancelRun({}) 异常：{}",
                                runId, remoteRunId, sanitizeErrorMessage(e.getMessage()));
                    }
                }
            }
        }

        LocalDateTime now = LocalDateTime.now();
        String summary;
        if (remoteAttempted && !remoteConfirmed) {
            summary = "任务已取消；远端取消未确认，请人工复核（runId=" + remoteRunId + "）";
        } else if (remoteAttempted) {
            summary = "任务已取消（已请求取消远端 runId=" + remoteRunId + "）";
        } else {
            summary = "任务已由用户取消";
        }

        AiRun runPatch = new AiRun();
        runPatch.setStatus(RunStatus.CANCELLED.name());
        runPatch.setSummary(truncate(summary, 950));
        runPatch.setLeaseOwner(null);
        runPatch.setLeaseExpiresAt(null);
        runPatch.setFinishedAt(now);
        runPatch.setUpdatedAt(now);
        int updatedRun = runMapper.update(runPatch, Wrappers.<AiRun>lambdaUpdate()
                .eq(AiRun::getId, runId)
                .in(AiRun::getStatus,
                        RunStatus.PENDING.name(),
                        RunStatus.RUNNING.name(),
                        RunStatus.WAITING_HUMAN.name()));
        if (updatedRun == 0) {
            throw new IllegalStateException("运行状态已变化，无法取消，请刷新后重试");
        }

        Set<String> nonTerminalNodes = Set.of(
                NodeStatus.PENDING.name(),
                NodeStatus.READY.name(),
                NodeStatus.RUNNING.name(),
                NodeStatus.WAITING_GATE.name());
        if (nodes != null) {
            for (AiRunNode node : nodes) {
                if (nonTerminalNodes.contains(node.getStatus())) {
                    node.setStatus(NodeStatus.CANCELLED.name());
                    node.setFinishedAt(now);
                    nodeMapper.updateById(node);
                }
            }
        }

        if (gateMapper != null && gateService != null) {
            List<AiGate> pendingGates = gateMapper.selectList(Wrappers.<AiGate>lambdaQuery()
                    .eq(AiGate::getRunId, runId)
                    .eq(AiGate::getStatus, AiGateService.STATUS_PENDING));
            if (pendingGates != null) {
                for (AiGate gate : pendingGates) {
                    gateService.expire(gate.getId());
                }
            }
        }

        run.setStatus(RunStatus.CANCELLED.name());
        run.setSummary(runPatch.getSummary());
        run.setLeaseOwner(null);
        run.setLeaseExpiresAt(null);
        run.setFinishedAt(now);
        run.setUpdatedAt(now);
        log.info("run={} 已由用户 {} 取消（remoteRunId={}, remoteConfirmed={}）",
                runId, actorUserId, remoteRunId, remoteConfirmed);
        return run;
    }

    /**
     * 只读核对 CODE_TASK 远端执行状态并按事实收敛（兼容 pi-runner 与历史 LoopForge）；严禁自动重派或重跑。
     */
    public AiRun reconcileRun(Long runId) {
        if (runId == null) {
            throw new IllegalArgumentException("runId 不能为空");
        }
        AiRun run = runMapper.selectById(runId);
        if (run == null) {
            throw new IllegalArgumentException("run 不存在：" + runId);
        }
        if (!KIND_CODE_TASK.equals(run.getKind())) {
            throw new IllegalArgumentException("仅 CODE_TASK 支持远端状态核对");
        }
        if (RunStatus.SUCCEEDED.name().equals(run.getStatus())
                || RunStatus.CANCELLED.name().equals(run.getStatus())) {
            return run;
        }

        List<AiRunNode> nodes = listNodes(runId);
        AiRunNode contextNode = findNode(nodes, NODE_CONTEXT_PACK);
        AiRunNode codeExecNode = findNode(nodes, NODE_CODE_EXEC);
        AiInvocation dispatchInv = findLatestDispatchInvocation(runId);
        String remoteRunId = extractRemoteRunId(codeExecNode, dispatchInv);
        boolean legacyLoopForge = isLegacyLoopForge(codeExecNode, dispatchInv);

        if (!StringUtils.hasText(remoteRunId)) {
            String msg = "未找到远端 runnerRunId / loopforgeRunId，无法自动核对远端状态，请人工复核";
            if (codeExecNode != null && !NodeStatus.SUCCEEDED.name().equals(codeExecNode.getStatus())
                    && !NodeStatus.CANCELLED.name().equals(codeExecNode.getStatus())) {
                markNodeUnknown(codeExecNode, msg);
            }
            finishRun(run, RunStatus.PARTIAL, msg);
            return run;
        }

        if (legacyLoopForge) {
            return reconcileLegacyLoopForgeRun(run, contextNode, codeExecNode, dispatchInv, remoteRunId);
        }
        return reconcilePiRunnerRun(run, contextNode, codeExecNode, dispatchInv, remoteRunId);
    }

    private AiRun reconcilePiRunnerRun(AiRun run, AiRunNode contextNode, AiRunNode codeExecNode,
                                       AiInvocation dispatchInv, String remoteRunId) {
        LocalDateTime now = LocalDateTime.now();
        if (piRunnerClient == null) {
            String msg = "未配置 pi-runner 客户端，无法核对远端状态（runnerRunId=" + remoteRunId + "）";
            if (codeExecNode != null && !NodeStatus.SUCCEEDED.name().equals(codeExecNode.getStatus())
                    && !NodeStatus.CANCELLED.name().equals(codeExecNode.getStatus())) {
                markNodeUnknown(codeExecNode, msg);
            }
            finishRun(run, RunStatus.PARTIAL, msg);
            return run;
        }

        PiRunnerClient.RunStatusResult remote;
        try {
            remote = piRunnerClient.getRun(remoteRunId);
        } catch (Exception e) {
            String reason = sanitizeErrorMessage(e.getMessage());
            String msg = "远端状态核对失败（runnerRunId=" + remoteRunId + "），保持未知等待复核："
                    + (StringUtils.hasText(reason) ? reason : e.getClass().getSimpleName());
            if (codeExecNode != null && !NodeStatus.SUCCEEDED.name().equals(codeExecNode.getStatus())
                    && !NodeStatus.CANCELLED.name().equals(codeExecNode.getStatus())) {
                markNodeUnknown(codeExecNode, msg);
            }
            finishRun(run, RunStatus.PARTIAL, msg);
            return run;
        }

        String rawStatus = remote == null || !StringUtils.hasText(remote.status())
                ? "unknown" : remote.status().strip();
        String normalized = rawStatus.toLowerCase(Locale.ROOT);

        JsonNode meta = codeExecNode == null ? objectMapper.createObjectNode() : readJson(codeExecNode.getInputJson());
        JsonNode contextOut = contextNode == null ? objectMapper.createObjectNode() : readJson(contextNode.getOutputJson());
        long repoId = meta.path("repoId").asLong(0L);
        String title = meta.path("title").asText("云端编码任务 " + run.getRunNo());
        String workBranch = StringUtils.hasText(remote != null ? remote.workBranch() : null)
                ? remote.workBranch()
                : meta.path("workBranch").asText("ai/" + run.getRunNo());
        List<Long> factIds = extractLongList(contextOut.path("factIds"));
        String resultJson = buildPiRunnerReconcileResultJson(remoteRunId, workBranch, remote, normalized);

        String mrUrl = remote == null ? null : blankToNull(remote.mrUrl());
        String commitSha = remote == null ? null : blankToNull(remote.commitSha());
        String testSummary = remote == null ? null : blankToNull(remote.testSummary());
        String diffSummary = remote == null ? null : sanitizeText(remote.diffSummary(), MAX_DIFF_SUMMARY_CHARS);
        String logsTail = remote == null ? null : sanitizeText(remote.logsTail(), MAX_LOGS_TAIL_CHARS);
        String errRaw = remote == null ? null : remote.errorMessage();

        return convergeReconcileOutcome(run, codeExecNode, dispatchInv, repoId, title, workBranch, factIds,
                remoteRunId, rawStatus, normalized, resultJson, mrUrl, commitSha, testSummary,
                diffSummary, logsTail, null, errRaw, "pi-runner", now);
    }

    private AiRun reconcileLegacyLoopForgeRun(AiRun run, AiRunNode contextNode, AiRunNode codeExecNode,
                                              AiInvocation dispatchInv, String remoteRunId) {
        LocalDateTime now = LocalDateTime.now();
        if (loopForgeClient == null) {
            String msg = "未配置 LoopForge 客户端，无法核对远端状态（runId=" + remoteRunId + "）";
            if (codeExecNode != null && !NodeStatus.SUCCEEDED.name().equals(codeExecNode.getStatus())
                    && !NodeStatus.CANCELLED.name().equals(codeExecNode.getStatus())) {
                markNodeUnknown(codeExecNode, msg);
            }
            finishRun(run, RunStatus.PARTIAL, msg);
            return run;
        }

        LoopForgeClient.RunStatusResult remote;
        try {
            remote = loopForgeClient.getRun(remoteRunId);
        } catch (Exception e) {
            String reason = sanitizeErrorMessage(e.getMessage());
            String msg = "远端状态核对失败（runId=" + remoteRunId + "），保持未知等待复核："
                    + (StringUtils.hasText(reason) ? reason : e.getClass().getSimpleName());
            if (codeExecNode != null && !NodeStatus.SUCCEEDED.name().equals(codeExecNode.getStatus())
                    && !NodeStatus.CANCELLED.name().equals(codeExecNode.getStatus())) {
                markNodeUnknown(codeExecNode, msg);
            }
            finishRun(run, RunStatus.PARTIAL, msg);
            return run;
        }

        String rawStatus = remote == null || !StringUtils.hasText(remote.status())
                ? "unknown" : remote.status().strip();
        String normalized = rawStatus.toLowerCase(Locale.ROOT);

        JsonNode meta = codeExecNode == null ? objectMapper.createObjectNode() : readJson(codeExecNode.getInputJson());
        JsonNode contextOut = contextNode == null ? objectMapper.createObjectNode() : readJson(contextNode.getOutputJson());
        long repoId = meta.path("repoId").asLong(0L);
        String title = meta.path("title").asText("云端编码任务 " + run.getRunNo());
        String workBranch = StringUtils.hasText(remote != null ? remote.workBranch() : null)
                ? remote.workBranch()
                : meta.path("workBranch").asText("ai/" + run.getRunNo());
        List<Long> factIds = extractLongList(contextOut.path("factIds"));
        String resultJson = buildReconcileResultJson(remoteRunId, workBranch, remote, normalized);

        String mrUrl = remote == null ? null : blankToNull(remote.mrUrl());
        String commitSha = remote == null ? null : blankToNull(remote.commitSha());
        String testSummary = remote == null ? null : blankToNull(remote.testSummary());
        String summary = remote == null ? null : blankToNull(remote.summary());
        String errRaw = remote == null ? null :
                (StringUtils.hasText(remote.errorMessage()) ? remote.errorMessage() : remote.summary());

        return convergeReconcileOutcome(run, codeExecNode, dispatchInv, repoId, title, workBranch, factIds,
                remoteRunId, rawStatus, normalized, resultJson, mrUrl, commitSha, testSummary,
                null, null, summary, errRaw, "LoopForge", now);
    }

    private AiRun convergeReconcileOutcome(AiRun run, AiRunNode codeExecNode, AiInvocation dispatchInv,
                                           long repoId, String title, String workBranch, List<Long> factIds,
                                           String remoteRunId, String rawStatus, String normalized,
                                           String resultJson, String mrUrl, String commitSha,
                                           String testSummary, String diffSummary, String logsTail,
                                           String summary, String errRaw, String runnerLabel,
                                           LocalDateTime now) {
        if ("succeeded".equals(normalized) || "completed".equals(normalized)) {
            if (dispatchInv != null && !"SUCCEEDED".equals(dispatchInv.getStatus())) {
                dispatchInv.setStatus("SUCCEEDED");
                dispatchInv.setErrorCode(null);
                dispatchInv.setResultJson(resultJson);
                dispatchInv.setFinishedAt(now);
                invocationMapper.updateById(dispatchInv);
            }
            ensurePatchArtifactForReconcile(run, codeExecNode, repoId, title, workBranch, factIds,
                    mrUrl, commitSha, testSummary, diffSummary, logsTail, summary);
            if (codeExecNode != null) {
                codeExecNode.setErrorCode(null);
                codeExecNode.setErrorMessage(null);
                markNodeSucceeded(codeExecNode, resultJson);
            }
            String runSummary = StringUtils.hasText(mrUrl)
                    ? "经远端核对已确认完成，Draft PR/MR：" + mrUrl
                    : "经远端核对已确认完成，工作分支：" + workBranch;
            finishRun(run, RunStatus.SUCCEEDED, runSummary);
            return run;
        }

        if ("failed".equals(normalized) || "error".equals(normalized)) {
            String err = StringUtils.hasText(errRaw)
                    ? sanitizeErrorMessage(errRaw)
                    : "远端 " + runnerLabel + " 执行失败（runId=" + remoteRunId + "）";
            if (dispatchInv != null && !"FAILED".equals(dispatchInv.getStatus())) {
                dispatchInv.setStatus("FAILED");
                dispatchInv.setErrorCode("REMOTE_FAILED");
                dispatchInv.setResultJson(resultJson);
                dispatchInv.setFinishedAt(now);
                invocationMapper.updateById(dispatchInv);
            }
            if (codeExecNode != null) {
                markNodeFailed(codeExecNode, "REMOTE_FAILED", err);
            }
            finishRun(run, RunStatus.FAILED, "经远端核对已失败：" + err);
            return run;
        }

        if ("cancelled".equals(normalized) || "canceled".equals(normalized)) {
            if (dispatchInv != null && !"SUCCEEDED".equals(dispatchInv.getStatus())) {
                dispatchInv.setStatus("FAILED");
                dispatchInv.setErrorCode("REMOTE_CANCELLED");
                dispatchInv.setResultJson(resultJson);
                dispatchInv.setFinishedAt(now);
                invocationMapper.updateById(dispatchInv);
            }
            if (codeExecNode != null && !NodeStatus.SUCCEEDED.name().equals(codeExecNode.getStatus())) {
                codeExecNode.setStatus(NodeStatus.CANCELLED.name());
                codeExecNode.setFinishedAt(now);
                nodeMapper.updateById(codeExecNode);
            }
            finishRun(run, RunStatus.CANCELLED, "经远端核对已取消（runId=" + remoteRunId + "）");
            return run;
        }

        // 远端仍在运行/排队/等待：保持 RUNNING 或 PARTIAL，仅刷新摘要
        RunStatus keepStatus = RunStatus.RUNNING.name().equals(run.getStatus())
                ? RunStatus.RUNNING : RunStatus.PARTIAL;
        run.setStatus(keepStatus.name());
        run.setSummary(truncate("远端仍在执行（status=" + rawStatus + "，runId=" + remoteRunId + "），请稍后再核对", 950));
        run.setUpdatedAt(now);
        runMapper.updateById(run);
        return run;
    }

    // ==================== 内部执行逻辑 ====================

    private AiRun executeCodeExec(AiRun run, AiRunNode codeExecNode, ProjectGitRepo repo,
                                  String title, String goal, String planContent,
                                  String workBranch, List<Long> factIds, boolean recoverableOnGuardrail) {
        // 临界区：磁盘检查 + code_exec 并发计数 + 原子 CAS 抢占 code_exec 节点，消除 TOCTOU 与并发重入
        boolean claimed;
        synchronized (execGuardLock) {
            try {
                checkExecutionGuardrails(codeExecNode.getId());
            } catch (IllegalStateException e) {
                if (recoverableOnGuardrail) {
                    // 审批通过后因磁盘/并发暂不可执行：保留可恢复状态，不永久标 FAILED
                    run.setSummary("暂缓启动编码（可恢复）：" + e.getMessage());
                    run.setUpdatedAt(LocalDateTime.now());
                    runMapper.updateById(run);
                    throw e;
                }
                markNodeFailed(codeExecNode, "GUARDRAIL_REJECTED", e.getMessage());
                finishRun(run, RunStatus.FAILED, e.getMessage());
                throw e;
            }
            claimed = tryClaimCodeExecNode(run, codeExecNode);
        }
        if (!claimed) {
            log.info("CODE_TASK runId={} code_exec 节点已被其他线程抢占或已完成，幂等返回", run.getId());
            return run;
        }

        // 幂等键：防崩溃重跑重复派发 pi-runner 或重复建 MR
        String actionKey = sha256(run.getProjectId() + ":" + repo.getId() + ":"
                + run.getId() + ":" + workBranch + ":" + TOOL_PI_RUNNER_DISPATCH);
        AiInvocation existing = findInvocationByKey(run.getId(), actionKey);
        if (existing != null) {
            return handleExistingInvocation(run, codeExecNode, existing);
        }

        // 校验 pi-runner 必要配置（不再要求 loopforgeProjectId / loopforgeRepositoryId）
        String configError = validateCodeRunnerConfig(repo);
        if (configError != null) {
            markNodeFailed(codeExecNode, "PI_RUNNER_CONFIG_MISSING", configError);
            finishRun(run, RunStatus.FAILED, configError);
            return run;
        }

        String baseBranch = StringUtils.hasText(repo.getDefaultBranch()) ? repo.getDefaultBranch() : "main";
        String gitPlatform = PiRunnerExecutor.detectGitPlatform(repo.getRepoUrl());
        Map<String, Object> argsMap = new LinkedHashMap<>();
        argsMap.put("repoId", repo.getId());
        argsMap.put("repoUrl", repo.getRepoUrl());
        argsMap.put("gitPlatform", gitPlatform);
        argsMap.put("workBranch", workBranch);
        argsMap.put("baseBranch", baseBranch);
        if (StringUtils.hasText(repo.getWorkDir())) {
            argsMap.put("workDir", repo.getWorkDir());
        }
        if (StringUtils.hasText(repo.getTestCommand())) {
            argsMap.put("testCommand", repo.getTestCommand());
        }

        // 前置写 ai_invocation（必须早于任何副作用），显式捕获 DuplicateKeyException 走幂等回读
        AiInvocation invocation = new AiInvocation();
        invocation.setRunId(run.getId());
        invocation.setNodeId(codeExecNode.getId());
        invocation.setAttempt(codeExecNode.getAttempt());
        invocation.setCallId("pr-" + run.getId() + "-" + codeExecNode.getAttempt());
        invocation.setLogicalActionKey(actionKey);
        invocation.setToolName(TOOL_PI_RUNNER_DISPATCH);
        invocation.setArgsJson(writeJson(argsMap));
        invocation.setStatus("STARTED");
        invocation.setStartedAt(LocalDateTime.now());
        try {
            invocationMapper.insert(invocation);
        } catch (DuplicateKeyException dup) {
            AiInvocation raced = findInvocationByKey(run.getId(), actionKey);
            if (raced != null) {
                return handleExistingInvocation(run, codeExecNode, raced);
            }
            throw dup;
        }

        AgentExecutor executor = executorRegistry.require(PiRunnerExecutor.KIND);
        Map<String, String> env = new LinkedHashMap<>();
        env.put("repoUrl", repo.getRepoUrl());
        env.put("baseBranch", baseBranch);
        env.put("workBranch", workBranch);
        env.put("title", title);
        if (StringUtils.hasText(repo.getWorkDir())) {
            env.put("workDir", repo.getWorkDir());
        }
        if (StringUtils.hasText(repo.getTestCommand())) {
            env.put("testCommand", repo.getTestCommand());
        }
        if (StringUtils.hasText(repo.getCredentialRef())) {
            env.put("credentialRef", repo.getCredentialRef());
        }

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

        StringBuffer capturedText = new StringBuffer();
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
            long timeoutSec = Math.max(10L, piRunnerProperties.getTimeoutSeconds());
            // 外层等待加 30 秒缓冲，确保内层 PiRunnerExecutor 先优雅超时并完整回传 runnerRunId JSON
            outcome = handle.await(Duration.ofSeconds(timeoutSec + 30L));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            outcome = AgentExecutor.ExecOutcome.UNKNOWN;
            finishSummary.set("等待 pi-runner 编码结果被中断，请核对实际状态");
        } catch (Exception e) {
            outcome = AgentExecutor.ExecOutcome.FAILED;
            finishSummary.set("pi-runner 调用异常：" + sanitizeErrorMessage(e.getMessage()));
        }

        String rawOutput = capturedText.toString();
        String safeOutput = StringUtils.hasText(rawOutput) ? sanitizeOutputJson(rawOutput) : "";
        JsonNode resultJson = readJson(safeOutput);

        if (outcome == AgentExecutor.ExecOutcome.OK) {
            String resultBranch = StringUtils.hasText(resultJson.path("branch").asText(null))
                    ? resultJson.path("branch").asText() : workBranch;
            String mrUrl = blankToNull(resultJson.path("mrUrl").asText(null));
            String commitSha = blankToNull(resultJson.path("commitSha").asText(null));
            String testSummary = blankToNull(resultJson.path("testSummary").asText(null));
            String diffSummary = blankToNull(resultJson.path("diffSummary").asText(null));
            String logsTail = blankToNull(resultJson.path("logsTail").asText(null));

            invocation.setStatus("SUCCEEDED");
            invocation.setResultJson(StringUtils.hasText(safeOutput) ? safeOutput : "{}");
            invocation.setFinishedAt(LocalDateTime.now());
            invocationMapper.updateById(invocation);

            String patchContent = buildPatchArtifactContent(title, resultBranch, mrUrl, commitSha,
                    testSummary, diffSummary, logsTail, finishSummary.get());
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

            markNodeSucceeded(codeExecNode, StringUtils.hasText(safeOutput) ? safeOutput : "{}");
            String runSummary = StringUtils.hasText(mrUrl)
                    ? "编码已完成，Draft PR/MR：" + mrUrl
                    : "编码已完成，工作分支：" + resultBranch;
            finishRun(run, RunStatus.SUCCEEDED, runSummary);
            return run;
        }

        if (outcome == AgentExecutor.ExecOutcome.UNKNOWN) {
            invocation.setStatus("UNKNOWN");
            invocation.setResultJson(StringUtils.hasText(safeOutput) ? safeOutput : null);
            invocation.setFinishedAt(LocalDateTime.now());
            invocationMapper.updateById(invocation);

            String msg = StringUtils.hasText(finishSummary.get())
                    ? finishSummary.get() : "编码结果未知，请核对 pi-runner 实际分支与 MR 状态";
            markNodeUnknown(codeExecNode, msg);
            finishRun(run, RunStatus.PARTIAL, msg);
            return run;
        }

        invocation.setStatus("FAILED");
        invocation.setErrorCode(outcome.name());
        invocation.setResultJson(StringUtils.hasText(safeOutput) ? safeOutput : null);
        invocation.setFinishedAt(LocalDateTime.now());
        invocationMapper.updateById(invocation);

        String err = StringUtils.hasText(finishSummary.get())
                ? finishSummary.get() : "pi-runner 编码执行失败";
        markNodeFailed(codeExecNode, outcome.name(), err);
        finishRun(run, RunStatus.FAILED, err);
        return run;
    }

    /** 条件 CAS 抢占 code_exec 节点（仅允许从 PENDING/READY 迁到 RUNNING），防并发重入。 */
    private boolean tryClaimCodeExecNode(AiRun run, AiRunNode codeExecNode) {
        LocalDateTime now = LocalDateTime.now();
        int nextAttempt = (codeExecNode.getAttempt() == null ? 0 : codeExecNode.getAttempt()) + 1;
        AiRunNode patch = new AiRunNode();
        patch.setStatus(NodeStatus.RUNNING.name());
        patch.setAttempt(nextAttempt);
        patch.setStartedAt(now);
        patch.setFinishedAt(null);
        patch.setErrorCode(null);
        patch.setErrorMessage(null);
        int rows = nodeMapper.update(patch, Wrappers.<AiRunNode>lambdaUpdate()
                .eq(AiRunNode::getId, codeExecNode.getId())
                .in(AiRunNode::getStatus, NodeStatus.PENDING.name(), NodeStatus.READY.name()));
        if (rows == 0) {
            return false;
        }
        codeExecNode.setStatus(NodeStatus.RUNNING.name());
        codeExecNode.setAttempt(nextAttempt);
        codeExecNode.setStartedAt(now);

        run.setStatus(RunStatus.RUNNING.name());
        run.setEpoch((run.getEpoch() == null ? 0 : run.getEpoch()) + 1);
        run.setLeaseOwner("code-task");
        run.setLeaseExpiresAt(now.plusMinutes(30));
        run.setSummary("方案已通过，正在执行内置 Pi 沙箱编码");
        run.setUpdatedAt(now);
        runMapper.updateById(run);
        return true;
    }

    private AiInvocation findInvocationByKey(Long runId, String actionKey) {
        return invocationMapper.selectOne(Wrappers.<AiInvocation>lambdaQuery()
                .eq(AiInvocation::getRunId, runId)
                .eq(AiInvocation::getLogicalActionKey, actionKey)
                .last("limit 1"));
    }

    private AiRun handleExistingInvocation(AiRun run, AiRunNode codeExecNode, AiInvocation existing) {
        if ("SUCCEEDED".equals(existing.getStatus())) {
            log.info("CODE_TASK runId={} 命中 ai_invocation 幂等记录 id={}，不重复派发编码执行器",
                    run.getId(), existing.getId());
            markNodeSucceeded(codeExecNode, existing.getResultJson());
            finishRun(run, RunStatus.SUCCEEDED, "命中历史执行记录，已复用结果（未重复建 MR）");
            return run;
        }
        if ("STARTED".equals(existing.getStatus()) || "UNKNOWN".equals(existing.getStatus())) {
            String msg = "检测到未决的编码调用记录（invocation #" + existing.getId()
                    + "），请先核对实际分支/MR 状态，禁止重复派发";
            markNodeUnknown(codeExecNode, msg);
            finishRun(run, RunStatus.PARTIAL, msg);
            return run;
        }
        // FAILED 历史记录：不重复碰撞 uk_inv_action，给出清晰冲突原因
        String msg = "该编码动作此前执行失败（invocation #" + existing.getId()
                + "），请核对失败原因后重新发起新任务";
        markNodeFailed(codeExecNode, "INVOCATION_ALREADY_FAILED", msg);
        finishRun(run, RunStatus.FAILED, msg);
        return run;
    }

    private String generatePlanContent(AiRun run, AiRunNode planNode, ProjectGitRepo repo,
                                       String title, String goal, String workBranch,
                                       ProjectContextPackager.ContextBundle bundle) {
        if (executorRegistry == null || !executorRegistry.supports("sidecar")) {
            throw new IllegalStateException("AI 方案生成服务（sidecar）不可用或未注册，请稍后重试");
        }
        AgentExecutor sidecar = executorRegistry.require("sidecar");
        StringBuilder text = new StringBuilder();
        AtomicReference<String> finishSummary = new AtomicReference<>("");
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
        AgentExecutor.ExecHandle handle = null;
        try {
            handle = sidecar.start(req, new AgentExecutor.ExecSink() {
                @Override public void onSession(String id) {}
                @Override public void onText(String delta) { if (delta != null) text.append(delta); }
                @Override public void onThinking(String delta) {}
                @Override public void onToolCall(String c, String t, String a) {}
                @Override public void onToolResult(String c, String r, boolean e) {}
                @Override public void onFinish(AgentExecutor.ExecOutcome o, String s) {
                    if (s != null) {
                        finishSummary.set(s);
                    }
                }
            });
            AgentExecutor.ExecOutcome out = handle.await(Duration.ofSeconds(60));
            if (out != AgentExecutor.ExecOutcome.OK) {
                if (out == AgentExecutor.ExecOutcome.UNKNOWN && handle != null) {
                    handle.cancel();
                }
                log.warn("CODE_TASK runId={} sidecar 方案生成未成功：outcome={}, summary={}",
                        run.getId(), out, finishSummary.get());
                String reason = StringUtils.hasText(finishSummary.get())
                        ? "（" + truncate(finishSummary.get().strip(), 200) + "）"
                        : "";
                throw new IllegalStateException("AI 方案生成服务（sidecar）不可用或超时，请稍后重试" + reason);
            }
            if (!StringUtils.hasText(text.toString())) {
                log.warn("CODE_TASK runId={} sidecar 方案生成返回空文本", run.getId());
                throw new IllegalStateException("AI 方案生成服务（sidecar）返回空内容，请稍后重试");
            }
            return text.toString().strip();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            if (handle != null) {
                handle.cancel();
            }
            throw new IllegalStateException("AI 方案生成服务（sidecar）已中断，请稍后重试", e);
        } catch (IllegalStateException e) {
            throw e;
        } catch (Exception e) {
            if (handle != null) {
                handle.cancel();
            }
            log.warn("CODE_TASK runId={} sidecar 方案生成异常：{}", run.getId(), e.getMessage());
            throw new IllegalStateException("AI 方案生成服务（sidecar）不可用或超时，请稍后重试", e);
        }
    }

    String validateCodeRunnerConfig(ProjectGitRepo repo) {
        if (piRunnerProperties == null || !piRunnerProperties.isEnabled()) {
            return "内置 Pi 编码执行器尚未启用（缺少配置 ai.pi-runner.enabled=true）";
        }
        if (!StringUtils.hasText(piRunnerProperties.getApiToken())) {
            return "pi-runner API Token 未配置（缺少环境变量 AI_PI_RUNNER_API_TOKEN）";
        }
        if (executorRegistry == null || !executorRegistry.supports(PiRunnerExecutor.KIND)) {
            return "未注册 pi-runner 执行器插槽";
        }
        if (aiModelConfigService != null) {
            var opt = aiModelConfigService.defaultModel();
            if (opt.isEmpty()) {
                opt = aiModelConfigService.listAvailableModels().stream().findFirst();
            }
            if (opt.isEmpty()) {
                return "未配置可用的 AI 模型，请在「模型管理」中启用至少一个模型";
            }
            try {
                AiModelConfigService.ModelConfig cfg =
                        aiModelConfigService.resolveModelConfig(opt.get().provider(), opt.get().model());
                if (cfg == null || !StringUtils.hasText(cfg.baseUrl()) || !StringUtils.hasText(cfg.apiKey())) {
                    return "默认 AI 模型缺少接口地址或 API Key，请在「模型管理」补全配置";
                }
            } catch (RuntimeException e) {
                return "默认 AI 模型配置不可用：" + sanitizeErrorMessage(e.getMessage());
            }
        }
        String platform = PiRunnerExecutor.detectGitPlatform(repo.getRepoUrl());
        if (PiRunnerExecutor.PLATFORM_YUNXIAO.equals(platform)) {
            if (yunxiaoConfigService != null) {
                YunxiaoRuntimeConfig yx = yunxiaoConfigService.getRuntimeConfig();
                if (yx == null || !yx.isConfigured()) {
                    return "云效连接器尚未启用或配置不完整，请在「连接器管理」完成云效配置";
                }
            }
        } else if (PiRunnerExecutor.PLATFORM_GITHUB.equals(platform)) {
            String envName = PiRunnerExecutor.normalizeCredentialEnvName(repo.getCredentialRef());
            String envToken = envName == null ? null : blankToNull(envLookup.apply(envName));
            String defaultToken = blankToNull(piRunnerProperties.getGithubToken());
            if (envToken == null && defaultToken == null) {
                String hint = envName != null
                        ? "缺少环境变量 " + envName + " 或 AI_PI_RUNNER_GITHUB_TOKEN"
                        : "缺少环境变量 AI_PI_RUNNER_GITHUB_TOKEN";
                return "GitHub 访问令牌未配置（" + hint + "）";
            }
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
                                                    String diffSummary, String logsTail,
                                                    String summary) {
        StringBuilder sb = new StringBuilder();
        sb.append("## 编码交付摘要\n\n");
        sb.append("- **任务**：").append(title).append("\n");
        sb.append("- **工作分支**：`").append(branch).append("`\n");
        if (StringUtils.hasText(commitSha)) {
            sb.append("- **Commit SHA**：`").append(commitSha).append("`\n");
        }
        if (StringUtils.hasText(mrUrl)) {
            sb.append("- **Draft PR/MR**：").append(mrUrl).append("\n");
        }
        if (StringUtils.hasText(diffSummary)) {
            sb.append("\n### 变更摘要\n\n").append(diffSummary).append("\n");
        }
        if (StringUtils.hasText(testSummary)) {
            sb.append("\n### 单测与验证摘要\n\n").append(testSummary).append("\n");
        }
        if (StringUtils.hasText(logsTail)) {
            sb.append("\n### 执行日志尾部（已脱敏）\n\n```\n")
                    .append(truncate(logsTail, MAX_LOGS_TAIL_CHARS))
                    .append("\n```\n");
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

    private Long resolveGateAssignee(Long projectId, Long ownerUserId) {
        if (projectMapper != null && projectId != null) {
            Project project = projectMapper.selectById(projectId);
            if (project != null && project.getManagerId() != null
                    && !Objects.equals(project.getManagerId(), ownerUserId)) {
                return project.getManagerId();
            }
        }
        return ownerUserId;
    }

    private AiInvocation findLatestDispatchInvocation(Long runId) {
        return invocationMapper.selectOne(Wrappers.<AiInvocation>lambdaQuery()
                .eq(AiInvocation::getRunId, runId)
                .in(AiInvocation::getToolName, DISPATCH_TOOL_NAMES)
                .orderByDesc(AiInvocation::getId)
                .last("limit 1"));
    }

    private boolean isLegacyLoopForge(AiRunNode codeExecNode, AiInvocation dispatchInv) {
        if (dispatchInv != null && TOOL_LOOPFORGE_DISPATCH.equals(dispatchInv.getToolName())) {
            return true;
        }
        if (dispatchInv != null && TOOL_PI_RUNNER_DISPATCH.equals(dispatchInv.getToolName())) {
            return false;
        }
        if (codeExecNode != null && LoopForgeExecutor.KIND.equals(codeExecNode.getExecutorKind())) {
            return true;
        }
        if (codeExecNode != null) {
            JsonNode out = readJson(codeExecNode.getOutputJson());
            if (StringUtils.hasText(out.path("loopforgeRunId").asText(null))) {
                return true;
            }
        }
        return false;
    }

    private String extractRemoteRunId(AiRunNode codeExecNode, AiInvocation dispatchInv) {
        if (codeExecNode != null) {
            JsonNode out = readJson(codeExecNode.getOutputJson());
            String fromOut = blankToNull(out.path("runnerRunId").asText(null));
            if (fromOut == null) {
                fromOut = blankToNull(out.path("loopforgeRunId").asText(null));
            }
            if (fromOut == null) {
                fromOut = blankToNull(out.path("runId").asText(null));
            }
            if (fromOut != null) {
                return fromOut;
            }
            if (StringUtils.hasText(codeExecNode.getExecutorSessionId())) {
                return codeExecNode.getExecutorSessionId().strip();
            }
        }
        if (dispatchInv != null) {
            JsonNode res = readJson(dispatchInv.getResultJson());
            String fromInv = blankToNull(res.path("runnerRunId").asText(null));
            if (fromInv == null) {
                fromInv = blankToNull(res.path("loopforgeRunId").asText(null));
            }
            if (fromInv == null) {
                fromInv = blankToNull(res.path("runId").asText(null));
            }
            if (fromInv != null) {
                return fromInv;
            }
        }
        return null;
    }

    private String buildPiRunnerReconcileResultJson(String remoteRunId, String workBranch,
                                                    PiRunnerClient.RunStatusResult remote,
                                                    String normalizedStatus) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("runnerRunId", remoteRunId);
        if (StringUtils.hasText(workBranch)) {
            map.put("branch", workBranch);
        }
        if (remote != null) {
            if (StringUtils.hasText(remote.mrUrl())) {
                map.put("mrUrl", remote.mrUrl());
            }
            if (StringUtils.hasText(remote.commitSha())) {
                map.put("commitSha", remote.commitSha());
            }
            if (StringUtils.hasText(remote.testSummary())) {
                map.put("testSummary", sanitizeText(remote.testSummary(), MAX_DIFF_SUMMARY_CHARS));
            }
            if (StringUtils.hasText(remote.diffSummary())) {
                map.put("diffSummary", sanitizeText(remote.diffSummary(), MAX_DIFF_SUMMARY_CHARS));
            }
            if (StringUtils.hasText(remote.logsTail())) {
                map.put("logsTail", sanitizeText(remote.logsTail(), MAX_LOGS_TAIL_CHARS));
            }
            if (StringUtils.hasText(remote.errorMessage())) {
                map.put("errorMessage", sanitizeErrorMessage(remote.errorMessage()));
            }
            if (remote.durationMs() != null) {
                map.put("durationMs", remote.durationMs());
            }
        }
        map.put("status", normalizedStatus);
        return writeJson(map);
    }

    private String sanitizeOutputJson(String rawOutput) {
        JsonNode node = readJson(rawOutput);
        if (node == null || !node.isObject()) {
            return sanitizeText(rawOutput, MAX_LOGS_TAIL_CHARS);
        }
        ObjectNode obj = (ObjectNode) node;
        if (obj.has("logsTail") && obj.get("logsTail").isTextual()) {
            obj.put("logsTail", sanitizeText(obj.get("logsTail").asText(), MAX_LOGS_TAIL_CHARS));
        }
        if (obj.has("diffSummary") && obj.get("diffSummary").isTextual()) {
            obj.put("diffSummary", sanitizeText(obj.get("diffSummary").asText(), MAX_DIFF_SUMMARY_CHARS));
        }
        if (obj.has("testSummary") && obj.get("testSummary").isTextual()) {
            obj.put("testSummary", sanitizeText(obj.get("testSummary").asText(), MAX_DIFF_SUMMARY_CHARS));
        }
        if (obj.has("errorMessage") && obj.get("errorMessage").isTextual()) {
            obj.put("errorMessage", sanitizeErrorMessage(obj.get("errorMessage").asText()));
        }
        return writeJson(obj);
    }

    private String buildReconcileResultJson(String remoteRunId, String workBranch,
                                            LoopForgeClient.RunStatusResult remote,
                                            String normalizedStatus) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("loopforgeRunId", remoteRunId);
        if (StringUtils.hasText(workBranch)) {
            map.put("branch", workBranch);
        }
        if (remote != null) {
            if (StringUtils.hasText(remote.mrUrl())) {
                map.put("mrUrl", remote.mrUrl());
            }
            if (StringUtils.hasText(remote.commitSha())) {
                map.put("commitSha", remote.commitSha());
            }
            if (StringUtils.hasText(remote.testSummary())) {
                map.put("testSummary", remote.testSummary());
            }
            if (StringUtils.hasText(remote.logsUrl())) {
                map.put("logsUrl", remote.logsUrl());
            }
            if (remote.durationMs() != null) {
                map.put("durationMs", remote.durationMs());
            }
            if (StringUtils.hasText(remote.checksSummary())) {
                map.put("checksSummary", remote.checksSummary());
            }
        }
        map.put("status", normalizedStatus);
        return writeJson(map);
    }

    private void ensurePatchArtifactForReconcile(AiRun run, AiRunNode codeExecNode,
                                                 long repoId, String title, String workBranch,
                                                 List<Long> factIds,
                                                 String mrUrl, String commitSha,
                                                 String testSummary, String diffSummary,
                                                 String logsTail, String summary) {
        if (artifactService == null) {
            return;
        }
        List<AiArtifact> existing = artifactService.listByRun(run.getId());
        boolean hasPatch = existing != null && existing.stream()
                .anyMatch(a -> AiArtifactService.KIND_PATCH.equalsIgnoreCase(a.getKind()));
        if (hasPatch) {
            return;
        }
        if (factIds == null || factIds.isEmpty()) {
            log.warn("reconcile runId={} 远端已成功但缺少 factIds 证据，跳过自动补建 PATCH 制品", run.getId());
            return;
        }
        String patchContent = buildPatchArtifactContent(title, workBranch, mrUrl, commitSha,
                testSummary, diffSummary, logsTail, summary);
        AiArtifact created = artifactService.create(run.getOwnerUserId(), run.getProjectId(),
                new AiArtifactService.ArtifactCreateRequest(
                        "[代码] " + title,
                        AiArtifactService.KIND_PATCH,
                        patchContent,
                        writeJson(factIds),
                        repoId > 0 ? repoId : null,
                        workBranch,
                        run.getProjectId(),
                        run.getRunNo(),
                        run.getId(),
                        codeExecNode == null ? null : codeExecNode.getId(),
                        codeExecNode == null ? null : codeExecNode.getAttempt(),
                        mrUrl,
                        commitSha,
                        testSummary));
        artifactService.submit(run.getOwnerUserId(), created.getId());
    }

    /** 对外返回的错误信息脱敏并截断，避免泄露 Bearer token 或 apiKey/secret 等凭据。 */
    public static String sanitizeErrorMessage(String raw) {
        return sanitizeText(raw, 500);
    }

    /** 对外返回的文本脱敏并按指定上限截断，统一覆盖 Bearer/Basic/X-Runner-Token/apiKey/token/secret/password/authorization。 */
    public static String sanitizeText(String raw, int maxLength) {
        if (!StringUtils.hasText(raw)) {
            return raw;
        }
        String sanitized = raw.replaceAll("[\\r\\n\\t]+", " ")
                .replaceAll("(?i)Bearer\\s+[A-Za-z0-9._\\-+/=]+", "Bearer ***")
                .replaceAll("(?i)Basic\\s+[A-Za-z0-9._\\-+/=]+", "Basic ***")
                .replaceAll("(?i)(x-runner-token|api[_-]?key|token|secret|password)(\\\\?[\"']?\\s*[:=]\\s*\\\\?[\"']?)[^\\s\"',;}\\\\]+",
                        "$1$2***")
                .replaceAll("(?i)(authorization)(\\\\?[\"']?\\s*[:=]\\s*\\\\?[\"']?)(?!(?:Bearer|Basic)\\s+\\*{3})[^\\s\"',;}\\\\]+",
                        "$1$2***")
                .strip();
        return truncate(sanitized, maxLength);
    }

    private static String truncate(String value, int max) {
        if (value == null || value.length() <= max) {
            return value == null ? "" : value;
        }
        return value.substring(0, max) + "…";
    }
}

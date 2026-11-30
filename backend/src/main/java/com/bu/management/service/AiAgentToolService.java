package com.bu.management.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.bu.management.capability.CapabilityContext;
import com.bu.management.capability.CapabilityDescriptor;
import com.bu.management.capability.CapabilityGateway;
import com.bu.management.capability.CapabilityRegistry;
import com.bu.management.capability.CapabilityResult;
import com.bu.management.capability.CapabilityTextPayload;
import com.bu.management.entity.AiArtifact;
import com.bu.management.entity.AiBrief;
import com.bu.management.entity.Issue;
import com.bu.management.entity.ProjectFact;
import com.bu.management.entity.Requirement;
import com.bu.management.entity.SalesOpportunity;
import com.bu.management.entity.SalesOpportunityFollowUp;
import com.bu.management.entity.Task;
import com.bu.management.entity.WorkLog;
import com.bu.management.mapper.IssueMapper;
import com.bu.management.mapper.RequirementMapper;
import com.bu.management.mapper.TaskMapper;
import com.bu.management.mapper.WorkLogMapper;
import com.bu.management.orchestration.NightToolGuard;
import com.bu.management.vo.AiAgentToolDefinition;
import com.bu.management.vo.AiAgentToolResult;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

/**
 * AI 助手只读工具：查询当前用户的任务/需求/工时/事项。
 * 侧车回调只带 runId，用户身份由控制器在发起运行前注册（runId→userId）。
 * 任何失败都转换为 isError 结果返回给模型，绝不向侧车抛异常。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AiAgentToolService {

    private static final int DEFAULT_LIMIT = 10;
    private static final int MAX_LIMIT = 50;

    /** 商机阶段白名单（与 OpportunityFollowUpParser 一致）。 */
    private static final Set<String> OPPORTUNITY_STAGES = Set.of(
            "初步接触", "需求确认", "方案报价", "商务谈判", "已成交");

    /** 商机跟进清单的默认静默天数。 */
    private static final int DEFAULT_SILENT_DAYS = 7;

    private final TaskMapper taskMapper;
    private final RequirementMapper requirementMapper;
    private final WorkLogMapper workLogMapper;
    private final IssueMapper issueMapper;
    private final ObjectMapper objectMapper;
    private final ConnectorToolService connectorToolService;
    private final GenericConnectorToolService genericConnectorToolService;
    private final EmailActionToolService emailActionToolService;
    private final WeComCliToolService weComCliToolService;
    private final WeeklyReportService weeklyReportService;
    private final JevDecisionService jevDecisionService;
    private final ProjectFactService projectFactService;
    private final ProjectBriefService projectBriefService;
    private final AiArtifactService aiArtifactService;
    private final ProjectFactAccessGuard projectFactAccessGuard;
    private final OpportunityFollowUpService opportunityFollowUpService;

    /** 工具调用前置记录与幂等：编排链路（夜间批）才启用，普通对话不写。 */
    private final com.bu.management.orchestration.AiInvocationService invocationService;

    /** 能力网关：注册表优先路径的唯一执行入口（门禁 / 超时 / 审计都在它里边）。 */
    private final CapabilityGateway capabilityGateway;

    /** 能力注册表：只用来判断「这个工具名有没有被能力化」，命中才走网关。 */
    private final CapabilityRegistry capabilityRegistry;

    /** 夜间批服务端上下文：run/node/attempt/当前身份/项目/节点状态。 */
    private final NightToolGuard nightToolGuard;

    /**
     * 已能力化的工具：只走注册表，旧 switch 不再保留对应分支。
     *
     * <p>保留这份清单是为了「注册表缺失时明确报错」：如果启动期注册表残缺，
     * 这里会返回 CONFIG_ERROR，而不是悄悄落到 connector 兜底上执行错工具。
     */
    private static final Set<String> CAPABILITY_TOOL_NAMES = Set.of(
            "query_my_tasks", "query_my_requirements", "query_my_worklogs", "count_my_issues",
            "weekly_report_facts", "weekly_report_input", "query_my_opportunities",
            "list_opportunity_followups_due", "save_opportunity_followup", "project_facts",
            "save_daily_brief", "save_artifact", "search_knowledge",
            "create_quotation_from_requirement",
            "pending_delivery", "confirm_pending_delivery",
            "confirm_requirement");

    /** 读事实被拒时的统一文案：让模型看到明确拒绝，而不是一个无解释的空列表。 */
    static final String NO_FACT_READ = "无权访问该项目的事实（需项目成员/项目负责人或管理角色）";

    /** 写工具（制品 / 带 projectId 的晨报）被拒时的统一文案。 */
    static final String NO_FACT_WRITE = "无权向该项目写入（需项目成员/负责人或管理角色）";

    /** 夜间批拒绝时只回稳定短文案，不回显工具参数或内部状态。 */
    static final String NIGHT_TOOL_DENIED = "夜间批不允许该工具，已跳过";
    static final String NIGHT_WRITE_DENIED = "夜间批写操作未获授权，已跳过";
    static final String NIGHT_PROJECT_DENIED = "夜间批拒绝跨项目调用，已跳过";

    /**
     * 连接器工具名集合；execute 命中时委托 ConnectorToolService。
     */
    private static final Set<String> CONNECTOR_TOOLS = Set.of(
            "search_my_emails", "read_my_email",
            "query_yunxiao_projects", "query_yunxiao_workitems",
            "query_oa_pending", "query_oa_done", "get_oa_flow",
            "search_yuque_docs", "read_yuque_doc", "query_my_worktime");

    /**
     * 夜间自动化运行可见的工具：项目事实 + 写晨报 + 只读查询。
     * 发信、企微消息、待办、周报写入等对外/改状态的工具一律不下发。
     */
    static final Set<String> AUTOMATION_TOOLS = Set.of(
            "project_facts", "save_daily_brief", "save_artifact",
            "query_my_tasks", "query_my_requirements", "query_my_worklogs", "count_my_issues",
            "weekly_report_facts", "pending_delivery");

    /** 无人值守运行里允许绕过写门禁的工具：只能写给自己看、不触达外部。 */
    static final Set<String> AUTOMATION_SAFE_WRITE_TOOLS = Set.of("save_daily_brief");

    /** 真实编排夜班只下发/接收本项目事实与两个可回退产出。 */
    static final Set<String> ORCHESTRATED_TOOLS =
            Set.of("project_facts", "save_artifact", "save_daily_brief");

    /**
     * 运行期注册表：一次 snapshot 包含身份、消息、无人值守标记和编排来源。
     * 注册/结束只发布或删除这一条记录，避免并发回调看到「有用户但没有编排」的半状态。
     */
    private final ConcurrentHashMap<String, RunRegistration> runRegistrations =
            new ConcurrentHashMap<>();

    /** 一次工具调用归属到哪个 run 的哪个节点第几次尝试。 */
    public record OrchestrationRef(Long aiRunId, Long nodeId, int attempt) {
    }

    private record RunRegistration(Long userId, String userMessage, boolean unattended,
                                   OrchestrationRef orchestration) {
    }

    public void registerRun(String runId, Long userId) {
        registerRun(runId, userId, null);
    }

    public void registerRun(String runId, Long userId, String userMessage) {
        registerRun(runId, userId, userMessage, false);
    }

    /**
     * 注册运行身份；unattended=true 表示「无人在场」（agent-autoloop 夜间任务），
     * 这类运行有独立的工具白名单与门禁策略，见 {@link #AUTOMATION_TOOLS}。
     */
    public void registerRun(String runId, Long userId, String userMessage, boolean unattended) {
        runRegistrations.put(runId, new RunRegistration(
                userId, userMessage, unattended, null));
    }

    /**
     * 编排链路注册：带上 ai_run/节点/attempt，之后的每次工具调用都会先写 ai_invocation
     * （前置记录 + 幂等键），重放时直接返回上次结果。
     */
    public void registerRun(String runId, Long userId, String userMessage, boolean unattended,
                            Long aiRunId, Long nodeId, int attempt) {
        OrchestrationRef ref = aiRunId != null && nodeId != null
                ? new OrchestrationRef(aiRunId, nodeId, attempt) : null;
        runRegistrations.put(runId, new RunRegistration(userId, userMessage, unattended, ref));
    }

    public void completeRun(String runId) {
        runRegistrations.remove(runId);
    }

    /**
     * 工具定义；parameters 为 JSON Schema 对象。
     */
    public List<AiAgentToolDefinition> definitions() {
        return definitions(null);
    }

    /** 可按 Jev 意图决策收窄工具集；decision 为空则返回全量。 */
    public List<AiAgentToolDefinition> definitions(JevDecisionService.IntentDecision decision) {
        List<AiAgentToolDefinition> defs = new ArrayList<>();
        defs.add(new AiAgentToolDefinition("query_my_tasks", "查询当前登录用户的任务列表，可按状态过滤",
                objectSchema(Map.of(
                        "status", stringProperty("任务状态过滤，如 待开始/进行中/已完成"),
                        "limit", integerProperty("返回条数上限，默认 10，最大 50")))));
        defs.add(new AiAgentToolDefinition("query_my_requirements", "查询当前登录用户负责的需求列表，可按状态过滤",
                objectSchema(Map.of(
                        "status", stringProperty("需求状态过滤"),
                        "limit", integerProperty("返回条数上限，默认 10，最大 50")))));
        defs.add(new AiAgentToolDefinition("query_my_worklogs", "查询当前登录用户的工时记录，可按日期范围过滤（YYYY-MM-DD）",
                objectSchema(Map.of(
                        "dateFrom", stringProperty("起始日期 YYYY-MM-DD"),
                        "dateTo", stringProperty("结束日期 YYYY-MM-DD"),
                        "limit", integerProperty("返回条数上限，默认 10，最大 50")))));
        defs.add(new AiAgentToolDefinition("count_my_issues", "统计当前登录用户负责的事项数量，可按状态过滤",
                objectSchema(Map.of(
                        "status", stringProperty("事项状态过滤")))));
        defs.add(new AiAgentToolDefinition("weekly_report_facts",
                "查询本周周报自动采集的事实（大事儿进度 + 财务数据 + 上周计划闭环）",
                objectSchema(Map.of(
                        "weekStart", stringProperty("本周周一 YYYY-MM-DD，可选，默认本周一")))));
        defs.add(new AiAgentToolDefinition("weekly_report_input",
                "将对话中的内容写入本周周报草稿（企微智能总结或补充信息）",
                objectSchema(Map.of(
                        "wecomSummary", stringProperty("企微智能总结内容，可选"),
                        "manualNotes", stringProperty("人为补充信息，可选")))));
        defs.add(new AiAgentToolDefinition("project_facts",
                "读取某个项目的统一事实（会议/邮件/云效工作项/大事儿），每条带出处，只能看到当前用户有权看的",
                objectSchema(Map.of(
                        "projectId", integerProperty("项目 ID，必填"),
                        "types", stringProperty("来源过滤，逗号分隔：MEETING,EMAIL,WORKITEM,KEY_MATTER，可选"),
                        "sinceDays", integerProperty("回看天数，默认 3，最大 30"),
                        "limit", integerProperty("返回条数上限，默认 10，最大 50")))));
        defs.add(new AiAgentToolDefinition("save_daily_brief",
                "把今天该做的事写成当前用户的晨报（夜间跑完汇总用），一人一天一份，重复写入覆盖",
                objectSchema(Map.of(
                        "content", stringProperty("晨报正文 JSON 字符串：{\"items\":[{\"title\",\"why\",\"links\"}]}"),
                        "projectId", integerProperty("项目 ID，可选；不传写跨项目总晨报"),
                        "briefDate", stringProperty("晨报日期 YYYY-MM-DD，可选，默认今天；夜间为「明天」准备时必传明天"),
                        "taskId", stringProperty("agent-autoloop 任务号，可选，用于回溯")))));
        defs.add(new AiAgentToolDefinition("save_artifact",
                "把夜间产出的制品（方案/补丁说明/修复说明/审查意见处理/清单）存成待评审草稿；"
                        + "必须挂证据（project_fact.id 列表），无证据的制品不进评审队列",
                objectSchema(Map.of(
                        "projectId", integerProperty("项目 ID，必填"),
                        "title", stringProperty("制品标题，必填"),
                        "kind", stringProperty("制品类型，必填：PLAN/PATCH/FIX_NOTE/REVIEW_FIX/CHECKLIST"),
                        "content", stringProperty("制品正文（方案正文/补丁说明/diff 摘要），必填"),
                        "evidence", stringProperty("证据 JSON 数组字符串：project_fact.id 列表，如 [12,15]，必填"),
                        "taskId", stringProperty("agent-autoloop 任务号，可选，用于回溯")))));
        defs.add(new AiAgentToolDefinition("query_my_opportunities",
                "查询当前登录用户负责的商机，可按销售阶段和「超过几天没跟进」筛选；"
                        + "回答「我手上哪些商机该跟进了」用这个",
                objectSchema(Map.of(
                        "stage", stringProperty("销售阶段过滤：初步接触/需求确认/方案报价/商务谈判/已成交，可选"),
                        "silentDays", integerProperty("只看超过 N 天没跟进的商机，可选（例如 7）"),
                        "limit", integerProperty("返回条数上限，默认 10，最大 50")))));
        defs.add(new AiAgentToolDefinition("list_opportunity_followups_due",
                "列出当前登录用户的商机跟进清单：今日待跟进、已逾期（带逾期天数）、长期未跟进；"
                        + "逾期项直接告诉用户逾期了几天",
                objectSchema(Map.of(
                        "range", stringProperty("清单范围：today/overdue/silent/all，默认 all"),
                        "silentDays", integerProperty("silent 口径的静默天数，默认 7"),
                        "limit", integerProperty("返回条数上限，默认 10，最大 50")))));
        defs.add(new AiAgentToolDefinition("save_opportunity_followup",
                "给某个商机补一条跟进记录（聊了什么 + 阶段/概率/下次跟进时间），会同步刷新商机的阶段、"
                        + "成交概率与下次跟进时间。写操作：正文必须先给用户确认再调用；"
                        + "商机用上一步查询结果里的 opportunityId 指定",
                objectSchema(Map.of(
                        "opportunityId", integerProperty("商机 ID（必填，取自 query_my_opportunities 的返回）"),
                        "content", stringProperty("跟进内容，必填"),
                        "stage", stringProperty("推进到的阶段，可选：初步接触/需求确认/方案报价/商务谈判/已成交"),
                        "probability", integerProperty("成交概率 0-100，可选"),
                        "nextFollowUp", stringProperty("下次跟进时间，可选：明天 / 周三 15:00 / 2026-11-12 09:30")))));
        defs.add(new AiAgentToolDefinition("create_quotation_from_requirement",
                "把一条需求直接出一份可编辑的 DRAFT 报价（客户/联系人/交期/有效期按需求与策略自动带出，"
                        + "金额走标准定价引擎）。写操作：默认 dryRun=true 只试算，必须先把策略、行项数、"
                        + "首年含税总额讲给用户、得到明确同意后把 dryRun 设为 false 才落库；无人值守运行只允许试算",
                objectSchema(Map.of(
                        "requirementId", integerProperty("需求 ID，必填（取自 query_my_requirements 的返回）"),
                        "policyId", integerProperty("报价策略 ID，可选；不传则取生效中的最新已发布策略"),
                        "dryRun", booleanProperty("true=只试算不落库（默认）；false=真生成 DRAFT 报价")))));
        defs.add(new AiAgentToolDefinition("pending_delivery",
                "查询本月/指定月份的待确认交付合同（合同号、客户、金额、负责人、是否逾期）。"
                        + "只读；需要落确认时先 dryRun 试算、经用户同意后调 confirm_pending_delivery",
                objectSchema(Map.of(
                        "month", stringProperty("月份 YYYY-MM，默认当前月；传 all 看全年")))));
        defs.add(new AiAgentToolDefinition("confirm_pending_delivery",
                "按确定性规则把待交付合同落成确认（计入项目利润预估）。写操作：默认 dryRun=true 只试算，"
                        + "必须先把清单讲给用户、得到同意后把 dryRun 与 confirm 都设为 true 才落库；"
                        + "只给 dryRun=false、不给 confirm=true 一律当试算，无人值守运行只允许试算",
                objectSchema(Map.of(
                        "year", integerProperty("年份，可选，默认当年"),
                        "dryRun", booleanProperty("true=只试算不落库（默认）；false=真落确认"),
                        "confirm", booleanProperty("落库确认位：缺省视为 false，必须显式传 true 才落库")))));
        defs.add(new AiAgentToolDefinition("confirm_requirement",
                "按确定性规则把「待确认」的需求落成确认（需求进入开发中并排队云效交接）。写操作："
                        + "默认 dryRun=true 只试算，必须先把清单（哪些产品需求能自动确认、哪些仍需人工）讲给用户、"
                        + "得到明确同意后把 dryRun 与 confirm 都设为 true 才落库；项目需求的确认语义是客户书面签字，"
                        + "系统永远不自动确认，只会出现在需人工清单里；无人值守运行只允许试算",
                objectSchema(Map.of(
                        "dryRun", booleanProperty("true=只试算不落库（默认）；false=真落确认"),
                        "confirm", booleanProperty("落库确认位：缺省视为 false，必须显式传 true 才落库")))));
        defs.add(new AiAgentToolDefinition("search_knowledge",
                "检索合拍知识库（产品能力、标准方案、成功案例、报价与交付口径）。回答这类问题前先用它检索，不要凭常识编造",
                objectSchema(Map.of(
                        "query", stringProperty("检索关键词，例如「会员通 交付周期」"),
                        "limit", integerProperty("返回条数，默认 5，最大 10，可选"),
                        "projectId", integerProperty("当前项目 ID，可选；传了就只在该项目与公司级范围内召回")))));
        defs.addAll(connectorToolService.definitions());
        defs.addAll(genericConnectorToolService.definitions());
        defs.addAll(emailActionToolService.definitions());
        defs.addAll(weComCliToolService.definitions());
        return jevDecisionService.filterTools(decision, defs);
    }

    /**
     * 夜间无人值守运行下发的工具白名单（代码护栏，不依赖提示词）。
     * 与 {@link #execute} 里的运行时校验是双保险：即使侧车硬调白名单外的工具也会被拒。
     */
    public List<AiAgentToolDefinition> automationDefinitions() {
        return definitions(null).stream()
                .filter(tool -> AUTOMATION_TOOLS.contains(tool.name()))
                .toList();
    }

    /** 真实编排夜班使用的窄清单；无编排旧自动化仍用 {@link #automationDefinitions()}。 */
    public List<AiAgentToolDefinition> orchestratedDefinitions() {
        return definitions(null).stream()
                .filter(tool -> ORCHESTRATED_TOOLS.contains(tool.name()))
                .toList();
    }

    /**
     * 执行工具；未知 runId/未知工具/参数错误均返回 isError 结果，不抛异常。
     */
    /**
     * 工具入口：编排链路先落前置记录再执行，命中幂等键则回放上次结果。
     *
     * <p>顺序不能反：先执行后记录的话，进程死在两者之间就再也说不清「到底写没写」。
     */
    public AiAgentToolResult execute(String runId, String toolName, String argsJson) {
        return execute(runId, toolName, argsJson, null);
    }

    /**
     * 带执行器真实 toolCallId 的入口。旧 Sidecar 未传时生成兼容 ID，但身份/项目/节点
     * 仍由服务端注册上下文绑定；调用 ID 过长直接拒绝，不静默截断数据库字段。
     */
    public AiAgentToolResult execute(String runId, String toolName, String argsJson,
                                     String toolCallId) {
        // 只读一次快照：注册/结束是单条记录的一次发布/删除，不允许中途回退到旧运行。
        RunRegistration registration = runRegistrations.get(runId);
        if (registration == null) {
            return new AiAgentToolResult("无效或已过期的运行 ID", true);
        }
        OrchestrationRef ref = registration.orchestration();
        NightToolGuard.Decision nightDecision = null;
        if (ref != null) {
            try {
                nightDecision = nightToolGuard.validate(ref.aiRunId(), ref.nodeId(), ref.attempt(),
                        registration.userId());
            } catch (RuntimeException e) {
                log.warn("夜间批工具调用上下文校验异常：run={}, node={}, attempt={}, user={}",
                        ref.aiRunId(), ref.nodeId(), ref.attempt(), registration.userId());
                return new AiAgentToolResult(NightToolGuard.DENIED, true);
            }
            if (!nightDecision.allowed()) {
                log.warn("夜间批工具调用上下文拒绝：run={}, node={}, attempt={}, user={}, reason={}",
                        ref.aiRunId(), ref.nodeId(), ref.attempt(), registration.userId(),
                        nightDecision.reason());
                return new AiAgentToolResult(NightToolGuard.DENIED, true);
            }
        }
        if (ref == null) {
            return executeTool(runId, toolName, argsJson, registration, null);
        }
        if (!ORCHESTRATED_TOOLS.contains(toolName)) {
            return new AiAgentToolResult(NIGHT_TOOL_DENIED, true);
        }
        JsonNode nightArgs = parseArguments(argsJson);
        if (nightArgs == null) {
            return new AiAgentToolResult("工具参数格式无效", true);
        }
        // 回放前先做本次项目/节点/工具边界校验；project_facts 还会跳过旧回放，走网关新鲜读。
        AiAgentToolResult preDenied = validateNightToolCall(toolName, nightArgs, nightDecision);
        if (preDenied != null) {
            return preDenied;
        }
        if ("project_facts".equals(toolName)) {
            return executeTool(runId, toolName, argsJson, registration, nightDecision);
        }
        String callId = normalizeCallId(toolCallId);
        if (callId == null) {
            return new AiAgentToolResult("工具调用 ID 超过数据库边界，已拒绝执行", true);
        }
        String businessIntent = nightBusinessIntent(toolName, nightArgs, nightDecision);
        com.bu.management.orchestration.AiInvocationService.BeginCall beginCall =
                new com.bu.management.orchestration.AiInvocationService.BeginCall(
                        ref.aiRunId(), ref.nodeId(), ref.attempt(), callId, toolName,
                        argsJson, registration.userId(), nightDecision.projectId(),
                        businessIntent, nightDecision.approvalVersion(),
                        nightDecision.approvalFromAttempt(), nightDecision.approvalFromRework(),
                        StringUtils.hasText(toolCallId));
        com.bu.management.orchestration.AiInvocationService.BeginResult begin =
                invocationService.begin(beginCall);
        if (begin.blocked()) {
            return new AiAgentToolResult("同一业务动作结果未知或调用标识冲突，需先核对后再重试", true);
        }
        if (begin.replayable()) {
            AiAgentToolResult replay = replayOf(begin.invocation(), toolName, argsJson,
                    registration.userId(), nightDecision.briefDate());
            if (!replay.isError()) {
                try {
                    invocationService.recordReplayAlias(beginCall, begin.invocation());
                } catch (RuntimeException e) {
                    log.warn("成功回放关联登记失败 invocation={}：{}",
                            begin.invocation().getId(), e.getMessage());
                }
            }
            return replay;
        }
        if (begin.inFlight()) {
            return new AiAgentToolResult("同一动作正在执行中（命中幂等键），请稍后再试", true);
        }
        AiAgentToolResult result;
        try {
            result = executeTool(runId, toolName, argsJson, registration, nightDecision);
        } catch (RuntimeException e) {
            invocationService.fail(begin.invocation().getId(), "EXCEPTION",
                    "{\"message\":\"" + escapeForJson(e.getMessage()) + "\"}");
            throw e;
        }
        String contentSha256 = null;
        if ("save_daily_brief".equals(toolName) && !result.isError()) {
            JsonNode args = parseArguments(argsJson);
            String content = args == null ? null : args.path("content").asText(null);
            if (StringUtils.hasText(content)) {
                contentSha256 = ProjectBriefService.contentSha256(content);
            }
        }
        String payload = "{\"content\":\"" + escapeForJson(result.content())
                + "\",\"isError\":" + result.isError()
                + (contentSha256 == null ? "" : ",\"contentSha256\":\"" + contentSha256 + "\"")
                + "}";
        if (result.isError()) {
            invocationService.fail(begin.invocation().getId(), "TOOL_ERROR", payload);
        } else {
            invocationService.succeed(begin.invocation().getId(), payload);
        }
        return result;
    }

    /**
     * 回放上次结果前核对真实产物。旧版本只留下 content 文本，不能仅凭非空文本
     * 就宣称成功；save_artifact/save_daily_brief 必须能在本用户项目下找到对应行，
     * 正文/日期/指纹一致，否则返回可解释的待核对错误且不执行 handler。
     */
    private AiAgentToolResult replayOf(com.bu.management.entity.AiInvocation invocation,
                                        String toolName, String argsJson, Long userId,
                                        LocalDate approvedBriefDate) {
        com.bu.management.entity.AiInvocation source =
                invocationService.replaySource(invocation);
        if (source == null) {
            return new AiAgentToolResult("上次调用关联的原始回执无法核对，需先核对后再重试", true);
        }
        String raw = source.getResultJson();
        if (!StringUtils.hasText(raw)) {
            return new AiAgentToolResult("上次调用回执为空，需先核对后再重试", true);
        }
        try {
            JsonNode node = objectMapper.readTree(raw);
            String content = node.path("content").asText("");
            boolean isError = node.path("isError").asBoolean(false);
            if (isError) {
                return new AiAgentToolResult(StringUtils.hasText(content) ? content : raw, true);
            }
            JsonNode originalArgs = parseArguments(source.getArgsJson());
            if ("save_artifact".equals(toolName)) {
                if (!artifactReceiptMatches(content, originalArgs, userId)) {
                    return new AiAgentToolResult("上次制品回执无法与真实制品核对，需先核对后再重试", true);
                }
            } else if ("save_daily_brief".equals(toolName)) {
                if (!briefReceiptMatches(content, node, originalArgs, userId,
                        approvedBriefDate)) {
                    return new AiAgentToolResult("上次晨报回执无法与真实晨报核对，需先核对后再重试", true);
                }
            }
            return new AiAgentToolResult(StringUtils.hasText(content) ? content : raw, false);
        } catch (Exception e) {
            return new AiAgentToolResult("上次调用回执无法核对，需先核对后再重试", true);
        }
    }

    private boolean artifactReceiptMatches(String content, JsonNode args, Long userId) {
        if (args == null || !StringUtils.hasText(content)) {
            return false;
        }
        // 只认 SaveArtifactCapability 的固定成功回执形状，不能从任意文本里捞 id。
        java.util.regex.Matcher receipt = java.util.regex.Pattern.compile(
                "^制品已入评审队列（id=(\\d+)，kind=([A-Z_]+)，状态 ([A-Z_]+)）$")
                .matcher(content);
        if (!receipt.find()) {
            return false;
        }
        String receiptKind = receipt.group(2);
        String originalKind = args.path("kind").asText("").strip()
                .toUpperCase(java.util.Locale.ROOT);
        String originalTitle = args.path("title").asText("").strip();
        try {
            AiArtifact artifact = aiArtifactService.get(Long.parseLong(receipt.group(1)));
            return artifact != null
                    && userId != null && userId.equals(artifact.getOwnerUserId())
                    && Long.valueOf(args.path("projectId").asLong(0)).equals(artifact.getProjectId())
                    && originalKind.equals(receiptKind)
                    && originalKind.equals(artifact.getKind())
                    && originalTitle.equals(artifact.getTitle() == null
                            ? "" : artifact.getTitle().strip());
        } catch (Exception e) {
            return false;
        }
    }

    private boolean briefReceiptMatches(String content, JsonNode result, JsonNode args,
                                          Long userId, LocalDate approvedBriefDate) {
        if (args == null || !StringUtils.hasText(content)) {
            return false;
        }
        java.util.regex.Matcher receipt = java.util.regex.Pattern.compile(
                "^晨报已保存（id=(\\d+)，日期 (\\d{4}-\\d{2}-\\d{2})）$")
                .matcher(content);
        if (!receipt.find()) {
            return false;
        }
        AiBrief brief = projectBriefService.get(Long.parseLong(receipt.group(1)));
        if (brief == null || userId == null || !userId.equals(brief.getUserId())
                || !Long.valueOf(args.path("projectId").asLong(0)).equals(brief.getProjectId())) {
            return false;
        }
        String contentHash = result.path("contentSha256").asText("");
        if (StringUtils.hasText(contentHash)
                && !contentHash.equals(ProjectBriefService.contentSha256(brief.getContent()))) {
            return false;
        }
        if (!brief.getBriefDate().toString().equals(receipt.group(2))
                || !brief.getBriefDate().equals(approvedBriefDate)) {
            return false;
        }
        // 旧成功回执可能是旧正文版本；候选重试换文案不能据此判定旧成果无效。
        return true;
    }

    private JsonNode parseArguments(String argsJson) {
        try {
            JsonNode args = StringUtils.hasText(argsJson)
                    ? objectMapper.readTree(argsJson) : objectMapper.createObjectNode();
            return args != null && args.isObject() ? args : objectMapper.createObjectNode();
        } catch (Exception e) {
            return null;
        }
    }

    private static String escapeForJson(String text) {
        if (text == null) {
            return "";
        }
        return text.replace("\\", "\\\\").replace("\"", "'")
                .replace("\n", " ").replace("\r", " ");
    }

    /** 真实 ID 原样保留大小写；仅对空白缺省生成兼容 ID，超长拒绝而非截断。 */
    private String normalizeCallId(String toolCallId) {
        if (!StringUtils.hasText(toolCallId)) {
            return "c-" + java.util.UUID.randomUUID();
        }
        String value = toolCallId.strip();
        return value.length() <= 64 ? value : null;
    }

    /** 业务对象只取服务端已核实的项目/日期或工具契约中的稳定标识，不取正文/证据/审批文案。 */
    private String nightBusinessIntent(String toolName, JsonNode args,
                                       NightToolGuard.Decision decision) {
        return invocationService.businessSlot(toolName, args.toString(),
                decision.projectId(), decision.briefDate());
    }

    private AiAgentToolResult executeTool(String runId, String toolName, String argsJson,
                                          RunRegistration registration,
                                          NightToolGuard.Decision nightDecision) {
        Long userId = registration.userId();
        if (userId == null) {
            return new AiAgentToolResult("无效或已过期的运行 ID", true);
        }
        OrchestrationRef ref = registration.orchestration();
        try {
            JsonNode args = StringUtils.hasText(argsJson)
                    ? objectMapper.readTree(argsJson) : objectMapper.createObjectNode();
            if (args == null || !args.isObject()) {
                args = objectMapper.createObjectNode();
            }
            boolean unattended = registration.unattended();
            boolean orchestrated = ref != null;
            if (orchestrated) {
                if (!ORCHESTRATED_TOOLS.contains(toolName)) {
                    return new AiAgentToolResult(NIGHT_TOOL_DENIED, true);
                }
                AiAgentToolResult denied = validateNightToolCall(toolName, args, nightDecision);
                if (denied != null) {
                    return denied;
                }
            } else if (unattended && !AUTOMATION_TOOLS.contains(toolName)) {
                return new AiAgentToolResult("夜间无人值守运行不允许调用该工具：" + toolName, true);
            }
            // 日间与旧自动化保留原门禁；夜间批只由能力网关判断一次，且要求 ready+allow。
            if (!orchestrated && (!unattended || !AUTOMATION_SAFE_WRITE_TOOLS.contains(toolName))) {
                JevDecisionService.WriteGate gate = jevDecisionService.gateWrite(
                        toolName, registration.userMessage(), args.toString());
                if (!gate.allow()) {
                    return new AiAgentToolResult(gate.reason(), true);
                }
            }
            // 能力化工具只走注册表：命中就进网关（门禁 / 超时 / 审计），没命中直接报配置错误。
            // 旧 switch 对应分支已删除，不存在「注册表坏了就退回旧实现」的隐式回退。
            if (capabilityRegistry.find(toolName).isPresent()) {
                CapabilityContext context = orchestrated
                        ? CapabilityContext.orchestrated(userId, runId, unattended,
                                new CapabilityContext.NightExecution(ref.aiRunId(), ref.nodeId(),
                                        ref.attempt(), nightDecision.nodeKey(),
                                        nightDecision.bizDate(), nightDecision.briefDate()))
                        : CapabilityContext.agent(userId, runId, unattended);
                CapabilityResult result = capabilityGateway.invoke(toolName, args, context);
                if (!result.ok()) {
                    return new AiAgentToolResult(result.errorMessage(), true);
                }
                return new AiAgentToolResult(CapabilityTextPayload.unwrap(result.dataJson()), false);
            }
            if (CAPABILITY_TOOL_NAMES.contains(toolName)) {
                log.error("能力未注册，拒绝执行：tool={}（检查启动期能力扫描是否完整）", toolName);
                return new AiAgentToolResult("能力未注册（CONFIG_ERROR）：" + toolName, true);
            }
            return switch (toolName) {
                default -> connectorToolService.handles(toolName)
                        ? connectorToolService.execute(userId, toolName, args)
                        : emailActionToolService.handles(toolName)
                        ? emailActionToolService.execute(userId, toolName, args)
                        : weComCliToolService.handles(toolName)
                        ? weComCliToolService.execute(userId, toolName, args)
                        : genericConnectorToolService.execute(toolName, args);
            };
        } catch (Exception e) {
            log.warn("AI 工具执行失败: tool={}, error={}", toolName, e.getMessage());
            return new AiAgentToolResult("工具执行失败：" + e.getMessage(), true);
        }
    }

    /** 夜间批工具边界：写操作只允许 draft→save_artifact、brief→save_daily_brief。 */
    private AiAgentToolResult validateNightToolCall(String toolName, JsonNode args,
                                                    NightToolGuard.Decision decision) {
        long projectId = args.path("projectId").asLong(0);
        if ("project_facts".equals(toolName)) {
            return projectId == decision.projectId() ? null
                    : new AiAgentToolResult(NIGHT_PROJECT_DENIED, true);
        }
        if ("save_artifact".equals(toolName)) {
            if (!"draft".equals(decision.nodeKey())) {
                return new AiAgentToolResult(NIGHT_WRITE_DENIED, true);
            }
            return projectId == decision.projectId() ? null
                    : new AiAgentToolResult(NIGHT_PROJECT_DENIED, true);
        }
        if ("save_daily_brief".equals(toolName)) {
            if (!"brief".equals(decision.nodeKey())) {
                return new AiAgentToolResult(NIGHT_WRITE_DENIED, true);
            }
            if (projectId != decision.projectId()) {
                return new AiAgentToolResult(NIGHT_PROJECT_DENIED, true);
            }
            // 晨报日期由服务端按持久化 run.bizDate 核准，模型传的日期只用于核对，不能自行改期。
            if (decision.briefDate() == null) {
                return new AiAgentToolResult(NIGHT_WRITE_DENIED, true);
            }
            String rawBriefDate = textArg(args, "briefDate");
            if (!StringUtils.hasText(rawBriefDate)) {
                // 省略日期时由能力实现填充服务端核准日期；写了就必须与核准日期一致。
                return null;
            }
            try {
                return decision.briefDate().equals(LocalDate.parse(rawBriefDate.strip())) ? null
                        : new AiAgentToolResult(NIGHT_WRITE_DENIED, true);
            } catch (DateTimeParseException e) {
                return new AiAgentToolResult(NIGHT_WRITE_DENIED, true);
            }
        }
        if (isWriteTool(toolName)) {
            return new AiAgentToolResult(NIGHT_WRITE_DENIED, true);
        }
        return null;
    }

    private boolean isWriteTool(String toolName) {
        if (jevDecisionService.isWriteTool(toolName)) {
            return true;
        }
        return capabilityRegistry.find(toolName)
                .map(CapabilityDescriptor::isWrite)
                .orElse(false);
    }

    private AiAgentToolResult queryMyTasks(Long userId, JsonNode args) {
        LambdaQueryWrapper<Task> query = new LambdaQueryWrapper<Task>()
                .eq(Task::getAssigneeId, userId)
                .orderByDesc(Task::getId);
        String status = textArg(args, "status");
        if (StringUtils.hasText(status)) {
            query.eq(Task::getStatus, status);
        }
        List<Task> tasks = taskMapper.selectList(query.last("LIMIT " + limit(args)));
        List<Map<String, Object>> rows = new ArrayList<>();
        for (Task task : tasks) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("title", task.getTitle());
            row.put("taskType", task.getTaskType());
            row.put("status", task.getStatus());
            row.put("estimatedHours", task.getEstimatedHours());
            row.put("actualHours", task.getActualHours());
            row.put("startDate", task.getStartDate());
            row.put("endDate", task.getEndDate());
            rows.add(row);
        }
        return new AiAgentToolResult(render(userId, "任务", rows), false);
    }

    /**
     * 「我的需求」：只返回当前登录用户<b>本人创建</b>的需求。
     *
     * <p>需求实体上没有负责人字段（只有 creatorId，和 Task 的 assigneeId 不是一回事），
     * 所以口径只能落到 creatorId，不能退化成全量。userId 缺失时直接返回空结果——
     * 绝不因为条件缺省就退回「按 status + id 倒序」的全系统查询，那等于把别人的
     * 需求标题/优先级/日期暴露给任意用户。
     */
    private AiAgentToolResult queryMyRequirements(Long userId, JsonNode args) {
        if (userId == null) {
            return new AiAgentToolResult("缺少当前用户上下文，未返回任何需求（我的需求仅限本人创建）", false);
        }
        LambdaQueryWrapper<Requirement> query = new LambdaQueryWrapper<Requirement>()
                .eq(Requirement::getCreatorId, userId)
                .orderByDesc(Requirement::getId);
        String status = textArg(args, "status");
        if (StringUtils.hasText(status)) {
            query.eq(Requirement::getStatus, status);
        }
        List<Requirement> requirements = requirementMapper.selectList(query.last("LIMIT " + limit(args)));
        List<Map<String, Object>> rows = new ArrayList<>();
        for (Requirement requirement : requirements) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("reqNo", requirement.getReqNo());
            row.put("title", requirement.getTitle());
            row.put("status", requirement.getStatus());
            row.put("priority", requirement.getPriority());
            row.put("expectedOnlineDate", requirement.getExpectedOnlineDate());
            row.put("actualOnlineDate", requirement.getActualOnlineDate());
            rows.add(row);
        }
        return new AiAgentToolResult(render(userId, "需求", rows), false);
    }

    private AiAgentToolResult queryMyWorklogs(Long userId, JsonNode args) {
        LambdaQueryWrapper<WorkLog> query = new LambdaQueryWrapper<WorkLog>()
                .eq(WorkLog::getUserId, userId)
                .orderByDesc(WorkLog::getWorkDate);
        String dateFrom = textArg(args, "dateFrom");
        String dateTo = textArg(args, "dateTo");
        try {
            if (StringUtils.hasText(dateFrom)) {
                query.ge(WorkLog::getWorkDate, LocalDate.parse(dateFrom));
            }
            if (StringUtils.hasText(dateTo)) {
                query.le(WorkLog::getWorkDate, LocalDate.parse(dateTo));
            }
        } catch (DateTimeParseException e) {
            return new AiAgentToolResult("日期格式无效，请使用 YYYY-MM-DD", true);
        }
        List<WorkLog> workLogs = workLogMapper.selectList(query.last("LIMIT " + limit(args)));
        List<Map<String, Object>> rows = new ArrayList<>();
        for (WorkLog workLog : workLogs) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("workDate", workLog.getWorkDate());
            row.put("hours", workLog.getHours());
            row.put("workContent", workLog.getWorkContent());
            row.put("taskId", workLog.getTaskId());
            rows.add(row);
        }
        return new AiAgentToolResult(render(userId, "工时", rows), false);
    }

    private AiAgentToolResult countMyIssues(Long userId, JsonNode args) {
        LambdaQueryWrapper<Issue> query = new LambdaQueryWrapper<Issue>()
                .eq(Issue::getAssigneeId, userId);
        String status = textArg(args, "status");
        if (StringUtils.hasText(status)) {
            query.eq(Issue::getStatus, status);
        }
        Long count = issueMapper.selectCount(query);
        String scope = StringUtils.hasText(status) ? "（状态：" + status + "）" : "";
        return new AiAgentToolResult("当前用户（ID=" + userId + "）共有 " + count + " 条事项" + scope, false);
    }

    /**
     * 项目事实：先判项目准入（projectId 是模型给的，不可信），再按策略过滤可见性；
     * 正文只给摘要，原文不进上下文。准入不通过返回 error 结果，空结果给一句提示。
     */
    private AiAgentToolResult projectFacts(Long userId, JsonNode args) {
        long projectId = args.path("projectId").asLong(0);
        if (projectId <= 0) {
            return new AiAgentToolResult("缺少 projectId", true);
        }
        if (!projectFactAccessGuard.canRead(userId, projectId)) {
            log.warn("AI 工具 project_facts 拒绝：用户 {} 对项目 {} 无读权限", userId, projectId);
            return new AiAgentToolResult(NO_FACT_READ, true);
        }
        List<String> types = new ArrayList<>();
        String raw = textArg(args, "types");
        if (StringUtils.hasText(raw)) {
            for (String part : raw.split(",")) {
                if (StringUtils.hasText(part)) {
                    types.add(part.strip().toUpperCase());
                }
            }
        }
        int days = Math.min(Math.max(args.path("sinceDays").asInt(3), 1), 30);
        List<ProjectFact> facts = projectFactService.queryForAgent(userId, projectId, types,
                LocalDateTime.now().minusDays(days), limit(args));
        List<Map<String, Object>> rows = new ArrayList<>();
        for (ProjectFact fact : facts) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("factId", fact.getId());
            row.put("source", fact.getSourceType());
            row.put("ref", fact.getSourceRef());
            row.put("happenedAt", fact.getHappenedAt());
            row.put("title", fact.getTitle());
            row.put("digest", fact.getDigest());
            row.put("visibility", fact.getVisibility());
            rows.add(row);
        }
        try {
            if (rows.isEmpty()) {
                return new AiAgentToolResult(objectMapper.writeValueAsString(Map.of(
                        "facts", rows,
                        "hint", "该项目在指定时间/类型范围内没有对当前用户可见的事实；"
                                + "不要猜测，换项目/放宽 sinceDays 或让用户补充材料")), false);
            }
            return new AiAgentToolResult(objectMapper.writeValueAsString(Map.of("facts", rows)), false);
        } catch (Exception e) {
            return new AiAgentToolResult("项目事实序列化失败：" + e.getMessage(), true);
        }
    }

    /**
     * 写晨报：只写当前用户自己那份；重复写覆盖当天，不会刷屏。
     *
     * <p>briefDate 可显式指定：夜间规则 22:00 写的是「明天」的晨报，
     * 次日 07:30 推送按 brief_date=当天 精确匹配——两边必须落在同一天，否则永远推空。
     */
    private AiAgentToolResult saveDailyBrief(Long userId, JsonNode args) {
        String content = textArg(args, "content");
        if (!StringUtils.hasText(content)) {
            return new AiAgentToolResult("content 不能为空", true);
        }
        LocalDate briefDate = null;
        String rawDate = textArg(args, "briefDate");
        if (StringUtils.hasText(rawDate)) {
            try {
                briefDate = LocalDate.parse(rawDate.strip());
            } catch (DateTimeParseException e) {
                return new AiAgentToolResult("briefDate 格式无效，应为 YYYY-MM-DD", true);
            }
        }
        if (briefDate == null) {
            // 旧工具入口也不能用于夜间默认日期；真实白天入口由 capability 保持原「今天」语义。
            return new AiAgentToolResult("briefDate 不能为空", true);
        }
        try {
            long projectId = args.path("projectId").asLong(0);
            if (projectId > 0 && !projectFactAccessGuard.canWrite(userId, projectId)) {
                log.warn("AI 工具 save_daily_brief 拒绝：用户 {} 对项目 {} 无写权限", userId, projectId);
                return new AiAgentToolResult(NO_FACT_WRITE, true);
            }
            Long id = projectBriefService.saveForNight(userId, projectId <= 0 ? null : projectId,
                    briefDate, content, textArg(args, "taskId"));
            return new AiAgentToolResult("晨报已保存（id=" + id + "，日期 " + briefDate + "）", false);
        } catch (ProjectBriefService.BriefDeliveredException e) {
            return new AiAgentToolResult(e.getMessage(), true);
        } catch (Exception e) {
            return new AiAgentToolResult("晨报保存失败：" + e.getMessage(), true);
        }
    }

    /**
     * 写制品：夜间产出的方案/补丁落库后立刻自己送审（DRAFT → IN_REVIEW），白天人只做评审。
     * evidence 必须给全 project_fact.id，无证据的制品不允许入队（无证据不派活的下半句）。
     * 自动送审失败不回退工具结果：制品仍是草稿，白天人可手动提交。
     */
    private AiAgentToolResult saveArtifact(Long userId, JsonNode args) {
        long projectId = args.path("projectId").asLong(0);
        if (projectId <= 0) {
            return new AiAgentToolResult("缺少 projectId", true);
        }
        if (!projectFactAccessGuard.canWrite(userId, projectId)) {
            log.warn("AI 工具 save_artifact 拒绝：用户 {} 对项目 {} 无写权限", userId, projectId);
            return new AiAgentToolResult(NO_FACT_WRITE, true);
        }
        String title = textArg(args, "title");
        String kind = textArg(args, "kind");
        String content = textArg(args, "content");
        String evidence = textArg(args, "evidence");
        if (!StringUtils.hasText(title)) {
            return new AiAgentToolResult("title 不能为空", true);
        }
        if (!StringUtils.hasText(kind)) {
            return new AiAgentToolResult("kind 不能为空（PLAN/PATCH/FIX_NOTE/REVIEW_FIX/CHECKLIST）", true);
        }
        if (!StringUtils.hasText(content)) {
            return new AiAgentToolResult("content 不能为空", true);
        }
        if (!StringUtils.hasText(evidence)) {
            return new AiAgentToolResult(AiArtifactService.EVIDENCE_REQUIRED, true);
        }
        try {
            AiArtifact artifact = aiArtifactService.create(userId, projectId,
                    new AiArtifactService.ArtifactCreateRequest(title, kind, content, evidence,
                            null, null, projectId, textArg(args, "taskId")));
            String status = artifact.getStatus();
            try {
                AiArtifact submitted = aiArtifactService.submit(userId, artifact.getId());
                if (submitted != null && submitted.getStatus() != null) {
                    status = submitted.getStatus();
                }
            } catch (Exception e) {
                log.warn("制品 {} 自动送审失败，保留草稿待人工提交：{}", artifact.getId(), e.getMessage());
            }
            return new AiAgentToolResult("制品已入评审队列（id=" + artifact.getId()
                    + "，kind=" + artifact.getKind() + "，状态 " + status + "）", false);
        } catch (IllegalArgumentException e) {
            return new AiAgentToolResult(e.getMessage(), true);
        } catch (Exception e) {
            return new AiAgentToolResult("制品保存失败：" + e.getMessage(), true);
        }
    }

    // ==================== 商机跟进工具 ====================

    /**
     * 我的商机：只返回负责人是当前用户的商机，阶段/静默天数可选。
     * 输出里带商机名与客户，id 只用于后续 save_opportunity_followup。
     */
    private AiAgentToolResult queryMyOpportunities(Long userId, JsonNode args) {
        String stage = textArg(args, "stage");
        if (StringUtils.hasText(stage) && !OPPORTUNITY_STAGES.contains(stage.strip())) {
            return new AiAgentToolResult("stage 只能是：" + String.join("/", OPPORTUNITY_STAGES), true);
        }
        Integer silentDays = intArg(args, "silentDays");
        try {
            List<SalesOpportunity> opportunities = opportunityFollowUpService.mine(
                    userId, stage, silentDays, limit(args));
            List<Map<String, Object>> rows = opportunityRows(opportunities);
            if (rows.isEmpty()) {
                return new AiAgentToolResult("当前用户名下没有符合条件的商机"
                        + (StringUtils.hasText(stage) ? "（阶段：" + stage.strip() + "）" : "")
                        + (silentDays != null ? "（超过 " + silentDays + " 天没有跟进）" : "")
                        + "；不要猜测，可以让用户确认负责人口径", false);
            }
            return new AiAgentToolResult(render(userId, "商机", rows), false);
        } catch (Exception e) {
            return new AiAgentToolResult("商机查询失败：" + e.getMessage(), true);
        }
    }

    /**
     * 跟进清单：今日 / 逾期 / 静默三个桶，桶标签进每一行。
     * 复用 {@link OpportunityFollowUpService} 的三个查询，再按归属人收窄到「我的」。
     */
    private AiAgentToolResult listOpportunityFollowupsDue(Long userId, JsonNode args) {
        String rawRange = textArg(args, "range");
        String range = StringUtils.hasText(rawRange) ? rawRange.strip().toLowerCase() : "all";
        if (!List.of("today", "overdue", "silent", "all").contains(range)) {
            return new AiAgentToolResult("range 只能是 today/overdue/silent/all", true);
        }
        Integer silentDays = intArg(args, "silentDays");
        int days = silentDays == null ? DEFAULT_SILENT_DAYS : Math.max(1, silentDays);
        LocalDate today = LocalDate.now();
        int cap = limit(args);
        List<Map<String, Object>> rows = new ArrayList<>();
        List<Long> seen = new ArrayList<>();
        try {
            if ("today".equals(range) || "all".equals(range)) {
                appendDueRows(rows, seen, "今日待跟进",
                        opportunityFollowUpService.dueToday(today), userId, today, cap);
            }
            if ("overdue".equals(range) || "all".equals(range)) {
                appendDueRows(rows, seen, "已逾期",
                        opportunityFollowUpService.overdue(today), userId, today, cap);
            }
            if ("silent".equals(range) || "all".equals(range)) {
                appendDueRows(rows, seen, "长期未跟进",
                        opportunityFollowUpService.silent(days), userId, today, cap);
            }
            if (rows.isEmpty()) {
                return new AiAgentToolResult("当前用户名下没有" + rangeLabel(range) + "的商机", false);
            }
            return new AiAgentToolResult(render(userId, "商机跟进清单", rows), false);
        } catch (Exception e) {
            return new AiAgentToolResult("跟进清单查询失败：" + e.getMessage(), true);
        }
    }

    /**
     * 写跟进：手工补一条记录并刷新商机快照。
     * 阶段推进的报价前置条件由 Service 的同一套守卫把守，违反文案原样回给模型，不静默失败。
     */
    private AiAgentToolResult saveOpportunityFollowup(Long userId, JsonNode args) {
        long opportunityId = args.path("opportunityId").asLong(0);
        if (opportunityId <= 0) {
            return new AiAgentToolResult("缺少 opportunityId（先用 query_my_opportunities 查到要记的商机）", true);
        }
        String content = textArg(args, "content");
        if (!StringUtils.hasText(content)) {
            return new AiAgentToolResult("content 不能为空（这条跟进聊了什么）", true);
        }
        String stage = textArg(args, "stage");
        if (StringUtils.hasText(stage) && !OPPORTUNITY_STAGES.contains(stage.strip())) {
            return new AiAgentToolResult("stage 只能是：" + String.join("/", OPPORTUNITY_STAGES), true);
        }
        Integer probability = intArg(args, "probability");
        if (probability != null && (probability < 0 || probability > 100)) {
            return new AiAgentToolResult("probability 必须是 0-100 的整数", true);
        }
        LocalDateTime nextAt = null;
        String nextText = textArg(args, "nextFollowUp");
        if (StringUtils.hasText(nextText)) {
            nextAt = OpportunityFollowUpParser.parseNextFollowUp(nextText, LocalDate.now());
            if (nextAt == null) {
                return new AiAgentToolResult(
                        "下次跟进时间解析不出（可写「明天」「周三 15:00」「2026-11-12 09:30」），请先跟用户确认", true);
            }
        }
        try {
            SalesOpportunityFollowUp saved = opportunityFollowUpService.recordManualFollowUp(
                    opportunityId, userId, stage, probability, content, nextAt);
            SalesOpportunity opportunity = opportunityFollowUpService.get(opportunityId);
            return new AiAgentToolResult("已记入商机「" + opportunity.getName() + "」的跟进：阶段 "
                    + saved.getStatus() + "，概率 " + saved.getProbability()
                    + (StringUtils.hasText(saved.getNextFollowUp()) ? "，下次跟进 " + saved.getNextFollowUp() : ""),
                    false);
        } catch (Exception e) {
            // 阶段守卫等业务异常原样回给模型，不吞成通用失败
            return new AiAgentToolResult(StringUtils.hasText(e.getMessage())
                    ? e.getMessage() : "跟进记录保存失败", true);
        }
    }

    /** 按归属人收窄后追加一批商机行；同一商机只入第一个命中的桶。 */
    private void appendDueRows(List<Map<String, Object>> rows, List<Long> seen, String bucket,
                               List<SalesOpportunity> opportunities, Long userId, LocalDate today, int cap) {
        if (opportunities == null) {
            return;
        }
        for (SalesOpportunity opportunity : opportunities) {
            if (rows.size() >= cap) {
                return;
            }
            if (!opportunityFollowUpService.ownedBy(opportunity, userId) || seen.contains(opportunity.getId())) {
                continue;
            }
            seen.add(opportunity.getId());
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("bucket", bucket);
            row.putAll(opportunityRow(opportunity));
            long overdueDays = opportunityFollowUpService.overdueDays(opportunity, today);
            if (overdueDays > 0) {
                row.put("overdueDays", "逾期 " + overdueDays + " 天");
            }
            rows.add(row);
        }
    }

    private List<Map<String, Object>> opportunityRows(List<SalesOpportunity> opportunities) {
        List<Map<String, Object>> rows = new ArrayList<>();
        if (opportunities == null) {
            return rows;
        }
        LocalDate today = LocalDate.now();
        for (SalesOpportunity opportunity : opportunities) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.putAll(opportunityRow(opportunity));
            long overdueDays = opportunityFollowUpService.overdueDays(opportunity, today);
            if (overdueDays > 0) {
                row.put("overdueDays", "逾期 " + overdueDays + " 天");
            }
            rows.add(row);
        }
        return rows;
    }

    /** 一行商机：名称/客户/阶段/概率/下次跟进；不含金额与毛利。 */
    private Map<String, Object> opportunityRow(SalesOpportunity opportunity) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("opportunityId", opportunity.getId());
        row.put("name", opportunity.getName());
        row.put("customer", opportunity.getCustomer());
        row.put("stage", opportunity.getStatus());
        row.put("probability", opportunity.getProbability());
        row.put("nextFollowUpAt", opportunity.getNextFollowUpAt());
        row.put("lastFollowUpAt", opportunity.getLastFollowUpAt());
        return row;
    }

    private String rangeLabel(String range) {
        return switch (range) {
            case "today" -> "今日待跟进";
            case "overdue" -> "已逾期";
            case "silent" -> "长期未跟进";
            default -> "跟进中";
        };
    }

    private Integer intArg(JsonNode args, String name) {
        JsonNode node = args.path(name);
        return node.canConvertToInt() ? node.asInt() : null;
    }

    private String textArg(JsonNode args, String name) {
        JsonNode node = args.path(name);
        return node.isTextual() ? node.asText() : null;
    }

    private AiAgentToolResult weeklyReportFacts(JsonNode args) {
        try {
            LocalDate weekStart = parseWeekStart(textArg(args, "weekStart"));
            Map<String, Object> facts = weeklyReportService.collectFacts(weekStart);
            return new AiAgentToolResult(objectMapper.writeValueAsString(facts), false);
        } catch (DateTimeParseException | IllegalArgumentException e) {
            return new AiAgentToolResult("weekStart 格式无效，应为周一日期 YYYY-MM-DD", true);
        } catch (Exception e) {
            return new AiAgentToolResult("周报事实采集失败：" + e.getMessage(), true);
        }
    }

    private AiAgentToolResult weeklyReportInput(JsonNode args) {
        String wecomSummary = textArg(args, "wecomSummary");
        String manualNotes = textArg(args, "manualNotes");
        if (!StringUtils.hasText(wecomSummary) && !StringUtils.hasText(manualNotes)) {
            return new AiAgentToolResult("请提供 wecomSummary 或 manualNotes 至少一项", true);
        }
        try {
            LocalDate weekStart = parseWeekStart(textArg(args, "weekStart"));
            var report = weeklyReportService.getOrCreate(weekStart);
            weeklyReportService.saveInputs(report.getId(), wecomSummary, manualNotes, null);
            return new AiAgentToolResult("已写入本周（" + weekStart + "）周报草稿："
                    + (StringUtils.hasText(wecomSummary) ? "企微智能总结 " : "")
                    + (StringUtils.hasText(manualNotes) ? "补充信息" : ""), false);
        } catch (Exception e) {
            return new AiAgentToolResult("写入周报失败：" + e.getMessage(), true);
        }
    }

    private LocalDate parseWeekStart(String value) {
        if (!StringUtils.hasText(value)) {
            return LocalDate.now().with(java.time.DayOfWeek.MONDAY);
        }
        LocalDate date = LocalDate.parse(value);
        if (date.getDayOfWeek() != java.time.DayOfWeek.MONDAY) {
            throw new IllegalArgumentException("weekStart 必须是周一");
        }
        return date;
    }

    private int limit(JsonNode args) {
        JsonNode node = args.path("limit");
        if (!node.canConvertToInt()) {
            return DEFAULT_LIMIT;
        }
        return Math.min(Math.max(node.asInt(), 1), MAX_LIMIT);
    }

    private String render(Long userId, String label, List<Map<String, Object>> rows) {
        if (rows.isEmpty()) {
            return "当前用户（ID=" + userId + "）暂无符合条件的" + label + "记录";
        }
        StringBuilder sb = new StringBuilder("当前用户（ID=" + userId + "）的" + label + "，共 "
                + rows.size() + " 条：");
        for (Map<String, Object> row : rows) {
            sb.append("\n- ");
            boolean first = true;
            for (Map.Entry<String, Object> entry : row.entrySet()) {
                Object value = entry.getValue();
                if (value == null) {
                    continue;
                }
                if (!first) {
                    sb.append("，");
                }
                sb.append(entry.getKey()).append("=").append(value);
                first = false;
            }
        }
        return sb.toString();
    }

    private JsonNode objectSchema(Map<String, JsonNode> properties) {
        var schema = objectMapper.createObjectNode();
        schema.put("type", "object");
        var props = schema.putObject("properties");
        properties.forEach(props::set);
        return schema;
    }

    private JsonNode stringProperty(String description) {
        var node = objectMapper.createObjectNode();
        node.put("type", "string");
        node.put("description", description);
        return node;
    }

    private JsonNode integerProperty(String description) {
        var node = objectMapper.createObjectNode();
        node.put("type", "integer");
        node.put("description", description);
        return node;
    }

    private JsonNode booleanProperty(String description) {
        var node = objectMapper.createObjectNode();
        node.put("type", "boolean");
        node.put("description", description);
        return node;
    }
}

package com.bu.management.orchestration;

import com.bu.management.entity.AiInvocation;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

/**
 * 幂等与未知结果：工具调用的前置记录、逻辑动作键、恢复扫描。
 *
 * <p>「结果未知」不是一个装饰状态，而是这笔调用唯一诚实的描述：进程可能崩在
 * 记录之后、副作用之前，也可能崩在副作用之后、结果之前。系统无法区分，
 * 所以只能把它标成 {@link InvocationStatus#UNKNOWN}，并要求下一步先核对业务真实状态，
 * 而不是重发——重发才是重复写入的来源。
 *
 * <p>新幂等键由服务端核实的 run/node/身份/项目、业务对象和批准版本决定；
 * 工具参数正文、attempt 和 callId 不扩大授权。旧算法的行会被对账识别，不能因换 key 重做。
 *
 * @author BU Team
 * @since 2026-11-21
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AiInvocationService {

    private static final Set<String> STARTED = Set.of(InvocationStatus.STARTED.name());

    private static final Set<String> NOT_FINISHED = Set.of(
            InvocationStatus.STARTED.name(), InvocationStatus.UNKNOWN.name());

    /**
     * 一次 begin 的入参。新调用携带服务端核实的 identity/project/businessIntent/approvalVersion；
     * 旧的六参构造保留给日间兼容和既有单测。
     */
    public record BeginCall(Long runId, Long nodeId, int attempt, String callId,
                            String toolName, String argsJson,
                            Long userId, Long projectId, String businessIntent,
                            String approvalVersion, Integer approvalFromAttempt,
                            Integer approvalFromRework, boolean transportIdProvided) {
        public BeginCall(Long runId, Long nodeId, int attempt, String callId,
                         String toolName, String argsJson) {
            this(runId, nodeId, attempt, callId, toolName, argsJson,
                    null, null, null, null, null, null, false);
        }

        public BeginCall(Long runId, Long nodeId, int attempt, String callId,
                         String toolName, String argsJson, Long userId, Long projectId,
                         String businessIntent, String approvalVersion) {
            this(runId, nodeId, attempt, callId, toolName, argsJson,
                    userId, projectId, businessIntent, approvalVersion, null, null, false);
        }

        public BeginCall(Long runId, Long nodeId, int attempt, String callId,
                         String toolName, String argsJson, Long userId, Long projectId,
                         String businessIntent, String approvalVersion,
                         boolean transportIdProvided) {
            this(runId, nodeId, attempt, callId, toolName, argsJson,
                    userId, projectId, businessIntent, approvalVersion, null, null,
                    transportIdProvided);
        }
    }

    /** begin 的结果：新执行、可回放、在途，或待核对（不可执行）。 */
    public record BeginResult(AiInvocation invocation, boolean replayable, boolean inFlight,
                              boolean blocked) {
        public BeginResult(AiInvocation invocation, boolean replayable, boolean inFlight) {
            this(invocation, replayable, inFlight, false);
        }
    }

    private record LegacyLookup(AiInvocation invocation, boolean conflict) {
    }

    private final InvocationStore store;

    private final ObjectMapper objectMapper;

    /**
     * 写入前置记录；副作用必须发生在它之后。
     *
     * <p>命中同一 {@code logical_action_key} 时：已有终态 → 可回放（不再执行）；
     * 仍是 STARTED → 视为同一动作在途，调用方应等待或标记未知，不得并行再发一次。
     */
    public BeginResult begin(BeginCall call) {
        boolean stableIntent = hasStableIntent(call);
        String key = stableIntent ? logicalActionKey(call)
                : logicalActionKey(call.toolName(), call.argsJson(), call.attempt());

        // 先按实际 call_id 槽位确认身份：A 换成 B 的业务意图时，不能因为 B 已有 action key
        // 就直接回放 B 的结果。大小写不同也在这里阻断。
        AiInvocation callSlot = store.findByCallSlot(
                call.runId(), call.nodeId(), call.attempt(), call.callId());
        if (callSlot != null) {
            return fromCallSlot(call, callSlot, key, stableIntent);
        }

        if (stableIntent && hasUnresolvedBusinessScope(call)) {
            return new BeginResult(null, false, false, true);
        }
        AiInvocation existing = store.findByActionKey(call.runId(), key);
        if (existing == null && stableIntent && legacyAllowed(call)) {
            LegacyLookup legacy = findLegacyEquivalent(call);
            if (legacy.conflict()) {
                return new BeginResult(null, false, false, true);
            }
            existing = legacy.invocation();
        }
        if (existing != null) {
            return replayOrInFlight(existing);
        }
        AiInvocation row = new AiInvocation();
        row.setRunId(call.runId());
        row.setNodeId(call.nodeId());
        row.setAttempt(call.attempt());
        row.setCallId(call.callId());
        row.setLogicalActionKey(key);
        row.setToolName(call.toolName());
        row.setArgsJson(canonicalJson(call.argsJson()));
        row.setStatus(InvocationStatus.STARTED.name());
        row.setStartedAt(LocalDateTime.now());
        try {
            store.insert(row);
        } catch (DuplicateKeyException e) {
            // 并发下两个 worker 同时发起同一动作：后到的一方按已有记录处理。
            AiInvocation slot = store.findByCallSlot(
                    call.runId(), call.nodeId(), call.attempt(), call.callId());
            if (slot != null) {
                return fromCallSlot(call, slot, key, stableIntent);
            }

            if (stableIntent && hasUnresolvedBusinessScope(call)) {
                return new BeginResult(null, false, false, true);
            }
            AiInvocation raced = store.findByActionKey(call.runId(), key);
            if (raced == null && stableIntent && legacyAllowed(call)) {
                LegacyLookup legacy = findLegacyEquivalent(call);
                if (legacy.conflict()) {
                    return new BeginResult(null, false, false, true);
                }
                raced = legacy.invocation();
            }
            if (raced != null) {
                return replayOrInFlight(raced);
            }
            throw e;
        }
        return new BeginResult(row, false, false);
    }

    /** 记录成功结果；只有 STARTED 能改，重复提交影响 0 行即报错。 */
    public AiInvocation succeed(Long invocationId, String resultJson) {
        return transition(invocationId, STARTED, InvocationStatus.SUCCEEDED, resultJson, null);
    }

    /** 记录失败结果（业务明确失败，不是未知）。 */
    public AiInvocation fail(Long invocationId, String errorCode, String resultJson) {
        return transition(invocationId, STARTED, InvocationStatus.FAILED, resultJson, errorCode);
    }

    /** 核对后确认已生效但没记下结果：补写结果，状态记为 REPLAYED（可回放，不重发）。 */
    public AiInvocation resolveUnknownAsSucceeded(Long invocationId, String observedResultJson) {
        AiInvocation row = require(invocationId);
        if (InvocationStatus.SUCCEEDED.name().equals(row.getStatus())) {
            return row;
        }
        return transition(invocationId, NOT_FINISHED, InvocationStatus.REPLAYED,
                observedResultJson, null);
    }

    /** 核对后确认业务侧未生效：标记失败，允许下一轮重试。 */
    public AiInvocation resolveUnknownAsNotApplied(Long invocationId, String reason) {
        return transition(invocationId, NOT_FINISHED, InvocationStatus.FAILED, reason, "NOT_APPLIED");
    }

    /**
     * 恢复扫描：把「开始了但长时间没有结果」的调用标成 UNKNOWN。
     *
     * <p>只看 STARTED：终态不该被这条扫描碰到。返回被标记的行，调用方据此把节点置 UNKNOWN
     * 并在运行面提示「需要核对」。
     */
    public List<AiInvocation> markStaleAsUnknown(Duration olderThan) {
        LocalDateTime threshold = LocalDateTime.now().minus(olderThan);
        List<AiInvocation> stale = store.listStartedBefore(threshold);
        List<AiInvocation> marked = new ArrayList<>();
        for (AiInvocation row : stale) {
            AiInvocation patch = new AiInvocation();
            patch.setStatus(InvocationStatus.UNKNOWN.name());
            int rows = store.updateIfStatusIn(row.getId(), STARTED, patch);
            if (rows > 0) {
                row.setStatus(InvocationStatus.UNKNOWN.name());
                marked.add(row);
            }
        }
        if (!marked.isEmpty()) {
            log.warn("恢复扫描：{} 次调用结果未知，需核对后再决定重试", marked.size());
        }
        return marked;
    }

    public AiInvocation require(Long invocationId) {
        AiInvocation row = store.findById(invocationId);
        if (row == null) {
            throw new IllegalArgumentException("调用记录不存在：" + invocationId);
        }
        return row;
    }

    /**
     * 工具契约里的稳定业务槽位。用于新调用和旧行对账：晨报按用户/项目/核准日期，
     * 制品夜间节点只按项目/业务输出类型；正文、证据、标题/类别文案、JSON 排版变化
     * 都不扩大成新意图。projectId/briefDate 为空时才从旧 args 解析，供旧算法记录兼容。
     */
    public String businessSlot(String toolName, String argsJson, Long projectId,
                               LocalDate briefDate) {
        JsonNode args = parseArgs(argsJson);
        Long pid = projectId != null ? projectId : args.path("projectId").asLong(0);
        LocalDate date = briefDate != null ? briefDate : argsBriefDate(args);
        return renderBusinessSlot(toolName, pid, date);
    }

    /** 旧行对账：旧 args 有日期就用旧日期（写错不能被兜底掩盖），缺省才用服务端核准日期。 */
    private String legacyBusinessSlot(String toolName, String argsJson, Long fallbackProject,
                                      LocalDate fallbackBriefDate) {
        JsonNode args = parseArgs(argsJson);
        Long pid = args.path("projectId").asLong(0);
        if (pid == null || pid <= 0) {
            pid = fallbackProject;
        }
        LocalDate date = argsBriefDate(args);
        if (date == null && "save_daily_brief".equals(toolName)) {
            date = fallbackBriefDate;
        }
        return renderBusinessSlot(toolName, pid, date);
    }

    private JsonNode parseArgs(String argsJson) {
        try {
            JsonNode args = StringUtils.hasText(argsJson)
                    ? objectMapper.readTree(argsJson) : objectMapper.createObjectNode();
            return args != null && args.isObject() ? args : objectMapper.createObjectNode();
        } catch (Exception e) {
            return objectMapper.createObjectNode();
        }
    }

    private LocalDate argsBriefDate(JsonNode args) {
        String raw = args.path("briefDate").asText("");
        try {
            return StringUtils.hasText(raw) ? LocalDate.parse(raw.strip()) : null;
        } catch (Exception e) {
            return null;
        }
    }

    private LocalDate callBriefDate(BeginCall call) {
        try {
            JsonNode intent = StringUtils.hasText(call.businessIntent())
                    ? objectMapper.readTree(call.businessIntent()) : null;
            String raw = intent == null ? "" : intent.path("briefDate").asText("");
            return StringUtils.hasText(raw) ? LocalDate.parse(raw) : null;
        } catch (Exception e) {
            return null;
        }
    }

    private String renderBusinessSlot(String toolName, Long projectId, LocalDate briefDate) {
        ObjectNode slot = objectMapper.createObjectNode();
        slot.put("tool", toolName);
        slot.put("projectId", projectId == null ? 0 : projectId);
        if ("save_daily_brief".equals(toolName)) {
            slot.put("briefDate", briefDate == null ? "" : briefDate.toString());
        }
        return canonicalJson(slot.toString());
    }

    private boolean legacyAllowed(BeginCall call) {
        // 无批准时旧终态可回放；有 retry 时只可能认领“该 retry 之后已执行”的旧终态。
        return "none".equals(call.approvalVersion())
                || call.approvalFromAttempt() != null;
    }

    private boolean legacyRowAllowed(BeginCall call, AiInvocation row) {
        if ("none".equals(call.approvalVersion())) {
            return true;
        }
        // gate snapshot 是可核实边界：早于/等于 requestedAttempt 的旧成功属于旧版本，
        // 不能遮蔽本次批准；之后固化的旧行才说明同一批准版本已执行过。
        return call.approvalFromAttempt() != null && row.getAttempt() != null
                && row.getAttempt() > call.approvalFromAttempt();
    }

    private boolean legacyEquivalentMatches(AiInvocation row, BeginCall call) {
        if (!legacyAllowed(call) || !legacyRowAllowed(call, row)
                || row.getAttempt() == null || row.getLogicalActionKey() == null) {
            return false;
        }
        String legacy = logicalActionKey(row.getToolName(), row.getArgsJson(), row.getAttempt());
        return legacy.equals(row.getLogicalActionKey())
                && legacyBusinessSlot(row.getToolName(), row.getArgsJson(),
                        call.projectId(), callBriefDate(call)).equals(call.businessIntent());
    }

    private LegacyLookup findLegacyEquivalent(BeginCall call) {
        AiInvocation matched = null;
        boolean conflict = false;
        List<AiInvocation> rows = store.listByRunNodeTool(
                call.runId(), call.nodeId(), call.toolName());
        for (AiInvocation row : rows) {
            if (row.getAttempt() == null || row.getLogicalActionKey() == null) {
                continue;
            }
            String legacy = logicalActionKey(row.getToolName(), row.getArgsJson(), row.getAttempt());
            if (!legacy.equals(row.getLogicalActionKey())
                    || !legacyRowAllowed(call, row)) {
                continue;
            }
            JsonNode oldArgs = parseArgs(row.getArgsJson());
            LocalDate oldDate = argsBriefDate(oldArgs);
            LocalDate approvedDate = callBriefDate(call);
            if ("save_daily_brief".equals(row.getToolName())
                    && oldDate != null && approvedDate != null && !oldDate.equals(approvedDate)) {
                // 旧证据明确写了另一天：不能兜底成当前批准日，也不能直接重写。
                conflict = true;
                continue;
            }
            String slot = legacyBusinessSlot(row.getToolName(), row.getArgsJson(),
                    call.projectId(), approvedDate);
            if (!slot.equals(call.businessIntent())) {
                continue;
            }
            InvocationStatus status = InvocationStatus.valueOf(row.getStatus());
            if (status == InvocationStatus.STARTED || status == InvocationStatus.UNKNOWN) {
                // 同槽只要有一个未决，就不能被另一个成功行遮蔽。
                return new LegacyLookup(row, false);
            }
            if (matched == null) {
                matched = row;
            }
        }
        return new LegacyLookup(matched, conflict);
    }

    /**
     * 稳定业务意图键：run/node/身份/项目 + 工具 + 服务端可核实的业务对象 + 批准版本。
     * 不包含 attempt、callId、完整参数或模型文案。
     */
    public String logicalActionKey(BeginCall call) {
        String raw = "v2|run=" + call.runId()
                + "|node=" + call.nodeId()
                + "|user=" + call.userId()
                + "|project=" + call.projectId()
                + "|tool=" + call.toolName()
                + "|intent=" + call.businessIntent()
                + "|approval=" + call.approvalVersion();
        return sha256(raw);
    }

    private boolean hasStableIntent(BeginCall call) {
        return call.userId() != null && call.projectId() != null
                && StringUtils.hasText(call.businessIntent())
                && StringUtils.hasText(call.approvalVersion());
    }

    private String sha256(String raw) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            StringBuilder hex = new StringBuilder(64);
            for (byte b : digest.digest(raw.getBytes(StandardCharsets.UTF_8))) {
                hex.append(String.format("%02x", b));
            }
            return hex.toString();
        } catch (Exception e) {
            throw new IllegalStateException("无法计算幂等键：" + e.getMessage(), e);
        }
    }

    /**
     * 逻辑动作键：工具名 + 规范化参数 + 该节点的 attempt。
     *
     * <p>带上 attempt 是必须的：同一 attempt 内重复调用同一动作要合并（防止模型一次里写两遍），
     * 但跨 attempt 的重试是「人决定再来一次」，必须有新的键，否则核对后确认未生效的调用
     * 会因为旧键仍在而被永久挡住。
     */
    public String logicalActionKey(String toolName, String argsJson, int attempt) {
        return sha256(toolName + "|" + canonicalJson(argsJson) + "|a" + attempt);
    }

    /** 规范化 JSON：对象 key 排序、去掉空白，保证「同样的动作」哈希一致。 */
    public String canonicalJson(String json) {
        if (!StringUtils.hasText(json)) {
            return "{}";
        }
        try {
            JsonNode node = objectMapper.readTree(json);
            return objectMapper.writeValueAsString(sort(node));
        } catch (Exception e) {
            // 解析不了就把原文当字符串键，宁可不合并也不要抛错打断调用
            return "raw:" + json.strip();
        }
    }

    private JsonNode sort(JsonNode node) {
        if (node instanceof ObjectNode obj) {
            Map<String, JsonNode> sorted = new TreeMap<>();
            Iterator<Map.Entry<String, JsonNode>> it = obj.fields();
            while (it.hasNext()) {
                Map.Entry<String, JsonNode> e = it.next();
                sorted.put(e.getKey(), sort(e.getValue()));
            }
            ObjectNode out = objectMapper.createObjectNode();
            sorted.forEach(out::set);
            return out;
        }
        if (node instanceof ArrayNode arr) {
            ArrayNode out = objectMapper.createArrayNode();
            arr.forEach(item -> out.add(sort(item)));
            return out;
        }
        return node;
    }

    /**
     * 成功回放须绑定到实际调用槽。旧请求没有传输端 ID，同次 attempt 的原行已经足够；
     * 跨 attempt 则记录服务端兼容 ID，确保编排能将成功回放归入本次尝试。
     */
    public boolean recordReplayAlias(BeginCall call, AiInvocation existing, AiInvocation source) {
        String key = logicalActionKey(call);
        LocalDate approvedDate = callBriefDate(call);
        if (source == null || source.getId() == null || !sourceMatches(call, source, key)
                || !writeScopeMatches(source, call.projectId(), approvedDate)) {
            return false;
        }
        if (sameCallSlot(call, existing)
                || (!call.transportIdProvided() && Objects.equals(call.attempt(), source.getAttempt()))) {
            return true;
        }

        AiInvocation alias = new AiInvocation();
        alias.setRunId(call.runId());
        alias.setNodeId(call.nodeId());
        alias.setAttempt(call.attempt());
        alias.setCallId(call.callId());
        alias.setLogicalActionKey(replayAliasKey(alias, source.getId()));
        alias.setToolName(call.toolName());
        alias.setArgsJson(canonicalJson(call.argsJson()));
        alias.setStatus(InvocationStatus.REPLAYED.name());
        alias.setResultJson(source.getResultJson());
        alias.setStartedAt(LocalDateTime.now());
        alias.setFinishedAt(alias.getStartedAt());
        alias.setReplayedFrom(source.getId());
        try {
            store.insert(alias);
            return alias.getId() != null;
        } catch (DuplicateKeyException e) {
            AiInvocation winner = store.findByCallSlot(
                    call.runId(), call.nodeId(), call.attempt(), call.callId());
            if (!sameCallSlot(call, winner) || winner.getId() == null
                    || !InvocationStatus.REPLAYED.name().equals(winner.getStatus())
                    || !source.getId().equals(winner.getReplayedFrom())
                    || !alias.getLogicalActionKey().equals(winner.getLogicalActionKey())) {
                return false;
            }
            return writeScopeMatches(winner, call.projectId(), approvedDate);
        }
    }

    private String replayAliasKey(AiInvocation alias, Long sourceId) {
        return sha256("replay|run=" + alias.getRunId() + "|node=" + alias.getNodeId()
                + "|attempt=" + alias.getAttempt() + "|call=" + alias.getCallId()
                + "|from=" + sourceId);
    }

    /** 回放与节点收尾须确认原始成功调用属于当前授权的业务动作和返工版本。 */
    public AiInvocation confirmedWriteSource(BeginCall call, AiInvocation row) {
        if (!hasStableIntent(call) || row == null
                || !Objects.equals(call.runId(), row.getRunId())
                || !Objects.equals(call.nodeId(), row.getNodeId())
                || !Objects.equals(call.toolName(), row.getToolName())) {
            return null;
        }
        AiInvocation source = resolveWriteSource(row, call.projectId(), callBriefDate(call));
        return source != null && sourceMatches(call, source, logicalActionKey(call)) ? source : null;
    }

    /** 回放链只在同一 run/node/tool、项目及核准日期内查找。 */
    private AiInvocation resolveWriteSource(AiInvocation row, Long projectId, LocalDate approvedDate) {
        AiInvocation current = row;
        for (int depth = 0; current != null && depth <= 4; depth++) {
            if (!writeScopeMatches(current, projectId, approvedDate)) {
                return null;
            }
            if (InvocationStatus.SUCCEEDED.name().equals(current.getStatus())) {
                return current.getReplayedFrom() == null ? current : null;
            }
            Long from = current.getReplayedFrom();
            if (!InvocationStatus.REPLAYED.name().equals(current.getStatus()) || from == null
                    || !replayAliasKey(current, from).equals(current.getLogicalActionKey())) {
                return null;
            }
            AiInvocation source = store.findById(from);
            if (source == null || !from.equals(source.getId())
                    || !Objects.equals(row.getRunId(), source.getRunId())
                    || !Objects.equals(row.getNodeId(), source.getNodeId())
                    || !Objects.equals(row.getToolName(), source.getToolName())) {
                return null;
            }
            current = source;
        }
        return null;
    }

    private boolean writeScopeMatches(AiInvocation row, Long projectId, LocalDate approvedDate) {
        JsonNode args = parseArgs(row.getArgsJson());
        if (projectId == null || projectId <= 0 || projectId != args.path("projectId").asLong(0)) {
            return false;
        }
        if (!"save_daily_brief".equals(row.getToolName())) {
            return true;
        }
        JsonNode date = args.path("briefDate");
        // 旧调用可省略日期；显式填写的日期必须与本次授权相同。
        return approvedDate != null && (date.isMissingNode() || date.isNull()
                || (date.isTextual() && (!StringUtils.hasText(date.textValue())
                        || approvedDate.equals(argsBriefDate(args)))));
    }

    private boolean sameCallSlot(BeginCall call, AiInvocation row) {
        return row != null && Objects.equals(call.runId(), row.getRunId())
                && Objects.equals(call.nodeId(), row.getNodeId())
                && Objects.equals(call.attempt(), row.getAttempt())
                && call.callId().equals(row.getCallId()) && call.toolName().equals(row.getToolName());
    }

    private boolean sourceMatches(BeginCall call, AiInvocation row, String key) {
        return Objects.equals(call.runId(), row.getRunId())
                && Objects.equals(call.nodeId(), row.getNodeId())
                && call.toolName().equals(row.getToolName())
                && (key.equals(row.getLogicalActionKey()) || legacyEquivalentMatches(row, call));
    }

    private boolean isTerminal(String status) {
        return InvocationStatus.SUCCEEDED.name().equals(status)
                || InvocationStatus.FAILED.name().equals(status)
                || InvocationStatus.REPLAYED.name().equals(status);
    }

    /** 已批返工不等于旧副作用已核清：同一业务范围存在任何 STARTED/UNKNOWN 都先闭合。 */
    private boolean hasUnresolvedBusinessScope(BeginCall call) {
        for (AiInvocation row : store.listByRunNodeTool(
                call.runId(), call.nodeId(), call.toolName())) {
            if (!(InvocationStatus.STARTED.name().equals(row.getStatus())
                    || InvocationStatus.UNKNOWN.name().equals(row.getStatus()))) {
                continue;
            }
            if (businessScopeMatches(row, call)) {
                return true;
            }
        }
        return false;
    }

    private boolean businessScopeMatches(AiInvocation row, BeginCall call) {
        if (!call.toolName().equals(row.getToolName())) {
            return false;
        }
        JsonNode args = parseArgs(row.getArgsJson());
        Long project = args.path("projectId").asLong(0);
        if (project == null || project <= 0) {
            project = call.projectId();
        }
        if (!java.util.Objects.equals(project, call.projectId())) {
            return false;
        }
        LocalDate approved = callBriefDate(call);
        LocalDate oldDate = argsBriefDate(args);
        if ("save_daily_brief".equals(call.toolName())
                && oldDate != null && approved != null && !oldDate.equals(approved)) {
            // 同节点同项目的旧未决晨报日期冲突：宁可闭合待核对，不能借当前批准日重写。
            return true;
        }
        LocalDate date = "save_daily_brief".equals(call.toolName())
                ? (oldDate != null ? oldDate : approved) : null;
        return renderBusinessSlot(call.toolName(), project, date).equals(call.businessIntent());
    }

    /** 同一实际 call ID 必须匹配当前授权，或指向该授权的原始成功行。 */
    private boolean callSlotMatches(BeginCall call, AiInvocation slot, String key,
                                    boolean stableIntent) {
        if (!sameCallSlot(call, slot)) {
            return false;
        }
        if (slot.getReplayedFrom() == null) {
            return key.equals(slot.getLogicalActionKey())
                    || (stableIntent && legacyEquivalentMatches(slot, call));
        }
        return stableIntent && confirmedWriteSource(call, slot) != null;
    }

    private BeginResult fromCallSlot(BeginCall call, AiInvocation slot, String key,
                                     boolean stableIntent) {
        if (!callSlotMatches(call, slot, key, stableIntent)
                || (stableIntent && isTerminal(slot.getStatus()) && hasUnresolvedBusinessScope(call))) {
            return new BeginResult(slot, false, false, true);
        }
        return replayOrInFlight(slot);
    }

    private BeginResult replayOrInFlight(AiInvocation existing) {
        InvocationStatus status = InvocationStatus.valueOf(existing.getStatus());
        if (status == InvocationStatus.STARTED) {
            return new BeginResult(existing, false, true);
        }
        if (status == InvocationStatus.UNKNOWN) {
            // 未知不是成功回执：即使 result_json 为空也不能回放成“已使用上次结果”。
            return new BeginResult(existing, false, false, true);
        }
        if (!StringUtils.hasText(existing.getResultJson())) {
            // 旧行即使标签是 SUCCEEDED，没有可信回执也不能伪造成功；零重写，待核对。
            return new BeginResult(existing, false, false, true);
        }
        return new BeginResult(existing, true, false);
    }

    private AiInvocation transition(Long invocationId, Set<String> expected, InvocationStatus target,
                                    String resultJson, String errorCode) {
        require(invocationId);
        AiInvocation patch = new AiInvocation();
        patch.setStatus(target.name());
        patch.setResultJson(resultJson);
        patch.setErrorCode(errorCode);
        patch.setFinishedAt(LocalDateTime.now());
        int rows = store.updateIfStatusIn(invocationId, expected, patch);
        if (rows == 0) {
            throw new IllegalStateException("调用状态已变更，拒绝重复提交：" + invocationId);
        }
        return require(invocationId);
    }
}

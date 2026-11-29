package com.bu.management.service;

import com.bu.management.entity.AiBrief;
import com.bu.management.entity.AiRun;
import com.bu.management.entity.AiRunNode;
import com.bu.management.entity.User;
import com.bu.management.mapper.AiBriefMapper;
import com.bu.management.mapper.AiRunMapper;
import com.bu.management.mapper.AiRunNodeMapper;
import com.bu.management.mapper.UserMapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

/**
 * 休息日顺延的夜间晨报：只补最近一段休息日到今天之间的可信夜间转化。
 *
 * <p>可信来源不是 brief 的正文或模型自报字段，而是同一夜间 run 的 brief 节点：
 * {@code input_json.briefDate} 证明核准日期，成功节点的 {@code output_json.briefId}
 * 指向服务端按成功 save_daily_brief 回查到的确切行。只在今天确为工作日时补发；
 * 范围限制在「上一个工作日之后到昨天」，不会批量扫历史未送达行。
 * 发送仍复用 {@link ProjectBriefPushService#pushOne(AiBrief)}，沿用原 brief id 和通道。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ProjectBriefCarryoverService {

    private static final String NIGHT_BATCH = "NIGHT_BATCH";

    private static final String BRIEF_NODE = "brief";

    private static final String SUCCEEDED = "SUCCEEDED";

    private static final int MAX_GAP_DAYS = 370;

    private final AiRunNodeMapper nodeMapper;

    private final AiRunMapper runMapper;

    private final AiBriefMapper briefMapper;

    private final UserMapper userMapper;

    private final WorklogComplianceService worklogComplianceService;

    private final ProjectFactAccessGuard projectFactAccessGuard;

    private final ProjectBriefPushService pushService;

    private final ObjectMapper objectMapper;

    /** 补发最近休息段内、夜间核准且仍未送达的晨报；返回成功条数。 */
    public int pushCarriedOver(LocalDate today) {
        if (today == null || !worklogComplianceService.isWorkday(today)) {
            return 0;
        }
        LocalDate gapStart = restGapStart(today);
        if (gapStart == null || !gapStart.isBefore(today)) {
            return 0;
        }
        List<AiRunNode> nodes = nodeMapper.selectNightBriefNodesBetween(
                gapStart.toString(), today.toString());
        if (nodes == null || nodes.isEmpty()) {
            return 0;
        }
        List<CarryCandidate> candidates = new ArrayList<>();
        Set<Long> seen = new HashSet<>();
        for (AiRunNode node : nodes) {
            LocalDate briefDate = readBriefDate(node.getInputJson(), node.getId());
            if (briefDate == null || briefDate.isBefore(gapStart) || !briefDate.isBefore(today)) {
                continue;
            }
            Long briefId = readBriefId(node.getOutputJson(), node.getId());
            String briefSha256 = readBriefSha256(node.getOutputJson(), node.getId());
            if (briefId == null || briefSha256 == null) {
                continue;
            }
            AiRun run = runMapper.selectById(node.getRunId());
            if (!trustedNightRun(run)) {
                continue;
            }
            // 只认本夜班节点 output_json 里精确记录的服务端 briefId，不按同日重新查行。
            AiBrief brief = briefMapper.selectById(briefId);
            if (brief == null
                    || !Objects.equals(brief.getUserId(), run.getOwnerUserId())
                    || !Objects.equals(brief.getProjectId(), run.getProjectId())
                    || !Objects.equals(brief.getBriefDate(), briefDate)
                    || brief.getDeliveredAt() != null
                    || !briefSha256.equals(ProjectBriefService.contentSha256(brief.getContent()))) {
                continue;
            }
            if (!canStillReceive(run.getOwnerUserId(), run.getProjectId())) {
                continue;
            }
            if (seen.add(brief.getId())) {
                candidates.add(new CarryCandidate(brief, briefSha256));
            }
        }
        candidates.sort(Comparator.comparing((CarryCandidate c) -> c.brief().getBriefDate())
                .thenComparing(c -> c.brief().getId()));
        int sent = 0;
        for (CarryCandidate candidate : candidates) {
            try {
                if (pushService.pushOne(candidate.brief(), candidate.briefSha256())) {
                    sent++;
                }
            } catch (Exception e) {
                log.warn("顺延晨报推送失败: briefId={}, error={}",
                        candidate.brief().getId(), e.getMessage());
            }
        }
        return sent;
    }

    /** 上一个工作日之后的第一天；昨天就是工作日时返回今天，表示没有休息段。 */
    private LocalDate restGapStart(LocalDate today) {
        LocalDate cursor = today.minusDays(1);
        for (int i = 0; i < MAX_GAP_DAYS; i++) {
            if (worklogComplianceService.isWorkday(cursor)) {
                return cursor.plusDays(1);
            }
            cursor = cursor.minusDays(1);
        }
        log.warn("无法在合理范围内找到休息段前的工作日: today={}", today);
        return null;
    }

    private boolean trustedNightRun(AiRun run) {
        return run != null
                && NIGHT_BATCH.equals(run.getKind())
                && run.getProjectId() != null
                && run.getOwnerUserId() != null
                && (SUCCEEDED.equals(run.getStatus()) || "PARTIAL".equals(run.getStatus()));
    }

    /** 用户仍启用且仍能读原项目；失权/跨项目不补发。 */
    private boolean canStillReceive(Long userId, Long projectId) {
        User user = userMapper.selectById(userId);
        return user != null
                && Integer.valueOf(1).equals(user.getStatus())
                && projectFactAccessGuard.canRead(userId, projectId);
    }

    private LocalDate readBriefDate(String inputJson, Long nodeId) {
        if (!StringUtils.hasText(inputJson)) {
            return null;
        }
        try {
            JsonNode root = objectMapper.readTree(inputJson);
            String value = root == null ? "" : root.path("briefDate").asText("");
            return StringUtils.hasText(value) ? LocalDate.parse(value) : null;
        } catch (Exception e) {
            log.warn("夜间晨报节点日期记录无效，跳过顺延: nodeId={}", nodeId);
            return null;
        }
    }

    private Long readBriefId(String outputJson, Long nodeId) {
        if (!StringUtils.hasText(outputJson)) {
            return null;
        }
        try {
            JsonNode root = objectMapper.readTree(outputJson);
            long id = root == null ? 0L : root.path("briefId").asLong(0L);
            return id > 0 ? id : null;
        } catch (Exception e) {
            log.warn("夜间晨报节点输出无效，跳过顺延: nodeId={}", nodeId);
            return null;
        }
    }

    private String readBriefSha256(String outputJson, Long nodeId) {
        if (!StringUtils.hasText(outputJson)) {
            return null;
        }
        try {
            JsonNode root = objectMapper.readTree(outputJson);
            String value = root == null ? "" : root.path("briefSha256").asText("");
            return StringUtils.hasText(value) ? value.toLowerCase(java.util.Locale.ROOT) : null;
        } catch (Exception e) {
            log.warn("夜间晨报节点正文指纹无效，跳过顺延: nodeId={}", nodeId);
            return null;
        }
    }

    private record CarryCandidate(AiBrief brief, String briefSha256) {
    }
}

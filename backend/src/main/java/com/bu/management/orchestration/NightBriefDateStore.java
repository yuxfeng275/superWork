package com.bu.management.orchestration;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.bu.management.entity.AiRunNode;
import com.bu.management.mapper.AiRunNodeMapper;
import com.bu.management.service.WorklogComplianceService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.LocalDate;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

/**
 * 一次夜间 run 的晨报日期只核准一次，并落在既有 {@code ai_run_node.input_json}。
 *
 * <p>这里只复用已有节点字段，不新增表或状态机：首轮在租约内写入，后续回调、
 * 网关终验和恢复都读同一个值。日历中途变化不会改写已经核准的日期；新建 run
 * 才会按新日历重新计算。老节点没有该字段时，在租约内补写一次并继续。
 */
@Service
@RequiredArgsConstructor
public class NightBriefDateStore {

    static final String BRIEF_NODE_KEY = "brief";

    private static final String FIELD = "briefDate";

    private final AiRunNodeMapper nodeMapper;

    private final WorklogComplianceService worklogComplianceService;

    private final ObjectMapper objectMapper;

    /**
     * 读取或首次写入本次 run 的核准晨报日期；只允许 NightBatchService 在租约内调用。
     *
     * @param runId   持久化 run
     * @param bizDate 持久化 run.bizDate
     * @param epoch   本次领取的 run 代次；旧代不得改核准日期
     */
    LocalDate ensure(Long runId, LocalDate bizDate, int epoch) {
        if (runId == null || bizDate == null) {
            throw new IllegalArgumentException("runId/bizDate 不能为空");
        }
        AiRunNode briefNode = findBriefNode(runId);
        LocalDate persisted = readDate(briefNode.getInputJson());
        if (persisted != null) {
            return persisted;
        }
        LocalDate approved = worklogComplianceService.nextWorkday(bizDate);
        String payload = writeDate(approved);
        AiRunNode patch = new AiRunNode();
        patch.setId(briefNode.getId());
        patch.setInputJson(payload);
        var update = Wrappers.<AiRunNode>lambdaUpdate()
                .eq(AiRunNode::getId, briefNode.getId())
                .and(wrapper -> wrapper.isNull(AiRunNode::getInputJson)
                        .or().eq(AiRunNode::getInputJson, ""))
                // 旧代即使还拿着旧节点 epoch 也不能改核准日期：同一 SQL 证明 run 仍为本代有效租约。
                .apply("EXISTS (SELECT 1 FROM ai_run r WHERE r.id = {0} AND r.epoch = {1} "
                                + "AND r.status = 'RUNNING' AND r.lease_expires_at IS NOT NULL "
                                + "AND r.lease_expires_at > {2})",
                        runId, epoch, java.time.LocalDateTime.now());
        if (briefNode.getEpoch() == null) {
            update.isNull(AiRunNode::getEpoch);
        } else {
            update.eq(AiRunNode::getEpoch, briefNode.getEpoch());
        }
        int rows = nodeMapper.update(patch, update);
        if (rows == 1) {
            return approved;
        }
        // 并发回调抢先写入：回读赢家，保证同一 run 只有一个日期。
        AiRunNode raced = nodeMapper.selectById(briefNode.getId());
        LocalDate racedDate = raced == null ? null : readDate(raced.getInputJson());
        if (racedDate != null) {
            return racedDate;
        }
        throw new IllegalStateException("夜间晨报日期未落库：" + runId);
    }

    /** 纯读：guard/gateway 只能确认已核准日期，不能写节点或重新查日历。 */
    public LocalDate require(Long runId) {
        if (runId == null) {
            throw new IllegalArgumentException("runId 不能为空");
        }
        AiRunNode briefNode = findBriefNode(runId);
        LocalDate persisted = readDate(briefNode.getInputJson());
        if (persisted == null) {
            throw new IllegalStateException("夜间晨报日期未核准：" + runId);
        }
        return persisted;
    }

    private AiRunNode findBriefNode(Long runId) {
        AiRunNode node = nodeMapper.selectOne(Wrappers.<AiRunNode>lambdaQuery()
                .eq(AiRunNode::getRunId, runId)
                .eq(AiRunNode::getNodeKey, BRIEF_NODE_KEY)
                .last("limit 1"));
        if (node == null) {
            throw new IllegalStateException("夜间批缺少晨报节点：" + runId);
        }
        return node;
    }

    private LocalDate readDate(String inputJson) {
        if (!StringUtils.hasText(inputJson)) {
            return null;
        }
        try {
            JsonNode root = objectMapper.readTree(inputJson);
            String value = root == null ? "" : root.path(FIELD).asText("");
            return StringUtils.hasText(value) ? LocalDate.parse(value) : null;
        } catch (Exception e) {
            throw new IllegalStateException("夜间晨报日期记录无效：" + runIdHint(inputJson), e);
        }
    }

    private String writeDate(LocalDate date) {
        try {
            return objectMapper.createObjectNode().put(FIELD, date.toString()).toString();
        } catch (Exception e) {
            throw new IllegalStateException("夜间晨报日期序列化失败", e);
        }
    }

    private static String runIdHint(String inputJson) {
        // 不把节点正文写进日志；只保留稳定错误类别。
        return StringUtils.hasText(inputJson) ? "inputJson" : "empty";
    }
}

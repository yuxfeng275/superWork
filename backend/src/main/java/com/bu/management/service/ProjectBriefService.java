package com.bu.management.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.bu.management.entity.AiBrief;
import com.bu.management.mapper.AiBriefMapper;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.HexFormat;
import java.util.List;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

/**
 * 每人每日晨报：夜间产出汇总后的收件箱。
 *
 * <p>口径（方案 §5.4）：一人一份、不群发；(user_id, brief_date, project_id) 唯一，
 * 夜间重复生成只覆盖当天那条，不会给同一个人发多条；已送达行由夜间专用写入拒绝。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ProjectBriefService {

    private final AiBriefMapper briefMapper;

    /** 正文版本指纹：只由服务端在真实保存/受信调用记录中使用，不作为模型输入。 */
    public static String contentSha256(String content) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(
                    digest.digest((content == null ? "" : content).getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException("晨报正文摘要计算失败", e);
        }
    }

    /** 夜间编排写入时，已分发晨报不能再被覆盖。 */
    public static class BriefDeliveredException extends IllegalStateException {
        public BriefDeliveredException() {
            super("晨报已分发，夜间批不再覆盖");
        }
    }

    /** 写入（或覆盖）某人某天某项目的晨报；返回行 id。 */
    @Transactional
    public Long save(Long userId, Long projectId, LocalDate briefDate, String content, String sourceTask) {
        Long pid = projectId == null ? 0L : projectId;
        LocalDate date = briefDate == null ? LocalDate.now() : briefDate;
        validate(userId, content);
        LocalDateTime now = LocalDateTime.now();
        AiBrief existing = find(userId, pid, date);
        if (existing == null) {
            AiBrief brief = new AiBrief();
            brief.setUserId(userId);
            brief.setProjectId(pid);
            brief.setBriefDate(date);
            brief.setContent(content);
            brief.setSourceTask(sourceTask);
            brief.setCreatedAt(now);
            brief.setUpdatedAt(now);
            briefMapper.insert(brief);
            return brief.getId();
        }
        existing.setContent(content);
        existing.setSourceTask(sourceTask);
        existing.setUpdatedAt(now);
        briefMapper.updateById(existing);
        return existing.getId();
    }

    /**
     * 夜间编排专用：数据库更新本身带 {@code delivered_at IS NULL} 条件。
     *
     * <p>只改 {@link #save} 的调用点不够：节点预检与模型写入之间可能刚好完成分发，
     * 所以更新必须原子拒绝已送达行。插入命中唯一键时用当前读回读赢家行，
     * 已送达则抛 {@link BriefDeliveredException}，正文、时间和送达信息都不动。
     *
     * <p>两个真实工具入口（本服务的 capability 实现与 AiAgentToolService 旧实现）
     * 调用这里时都没有外层事务；本方法自建 READ_COMMITTED 事务，避免 MySQL REPEATABLE READ
     * 在唯一键冲突后仍读到旧快照。真实晨报分发入口不走这个夜间专用方法。
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Long saveForNight(Long userId, Long projectId, LocalDate briefDate, String content,
                             String sourceTask) {
        Long pid = projectId == null ? 0L : projectId;
        if (briefDate == null) {
            throw new IllegalArgumentException("夜间晨报缺少核准日期");
        }
        LocalDate date = briefDate;
        validate(userId, content);
        LocalDateTime now = LocalDateTime.now();
        AiBrief existing = find(userId, pid, date);
        if (existing == null) {
            AiBrief brief = new AiBrief();
            brief.setUserId(userId);
            brief.setProjectId(pid);
            brief.setBriefDate(date);
            brief.setContent(content);
            brief.setSourceTask(sourceTask);
            brief.setCreatedAt(now);
            brief.setUpdatedAt(now);
            try {
                briefMapper.insert(brief);
                return brief.getId();
            } catch (DuplicateKeyException e) {
                // MySQL REPEATABLE READ 下普通回读可能仍是旧快照，必须当前读赢家行。
                AiBrief raced = briefMapper.selectByUniqueForUpdate(userId, pid, date);
                if (raced == null) {
                    throw e;
                }
                return updateUndelivered(raced, content, sourceTask, now);
            }
        }
        return updateUndelivered(existing, content, sourceTask, now);
    }

    private Long updateUndelivered(AiBrief existing, String content, String sourceTask,
                                   LocalDateTime now) {
        if (existing.getDeliveredAt() != null) {
            throw new BriefDeliveredException();
        }
        AiBrief patch = new AiBrief();
        patch.setContent(content);
        if (sourceTask != null) {
            patch.setSourceTask(sourceTask);
        }
        patch.setUpdatedAt(now);
        int rows = briefMapper.update(patch, Wrappers.<AiBrief>lambdaUpdate()
                .eq(AiBrief::getId, existing.getId())
                .isNull(AiBrief::getDeliveredAt));
        if (rows == 1) {
            return existing.getId();
        }
        AiBrief current = briefMapper.selectByIdForUpdate(existing.getId());
        if (current == null) {
            throw new IllegalStateException("晨报写入失败：目标行已不存在");
        }
        if (current.getDeliveredAt() != null) {
            throw new BriefDeliveredException();
        }
        throw new IllegalStateException("晨报写入失败：目标行已被并发修改");
    }

    private void validate(Long userId, String content) {
        if (userId == null) {
            throw new IllegalArgumentException("userId 不能为空");
        }
        if (!StringUtils.hasText(content)) {
            throw new IllegalArgumentException("晨报内容不能为空");
        }
    }

    private AiBrief find(Long userId, Long projectId, LocalDate date) {
        return briefMapper.selectOne(new LambdaQueryWrapper<AiBrief>()
                .eq(AiBrief::getUserId, userId)
                .eq(AiBrief::getBriefDate, date)
                .eq(AiBrief::getProjectId, projectId)
                .last("limit 1"));
    }

    /** 按 id 取晨报，用于核对已持久化回执，不向模型暴露其他成员数据。 */
    public AiBrief get(Long id) {
        return id == null ? null : briefMapper.selectById(id);
    }

    /** 某人某天的晨报（含跨项目总晨报）。 */
    public List<AiBrief> listByDate(Long userId, LocalDate date) {
        LocalDate target = date == null ? LocalDate.now() : date;
        return briefMapper.selectList(new LambdaQueryWrapper<AiBrief>()
                .eq(AiBrief::getUserId, userId)
                .eq(AiBrief::getBriefDate, target)
                .orderByAsc(AiBrief::getProjectId));
    }

    /** 标记送达（企微/站内），只写一次。 */
    public void markDelivered(Long briefId) {
        markDelivered(briefId, null);
    }

    /** 条件标记送达：只有 delivered_at 仍为空时才写，返回是否由本次写入。 */
    public boolean markDeliveredIfUndelivered(Long briefId, String channel) {
        if (briefId == null) {
            return false;
        }
        LocalDateTime now = LocalDateTime.now();
        AiBrief patch = new AiBrief();
        patch.setDeliveredAt(now);
        patch.setDeliveryChannel(channel);
        patch.setUpdatedAt(now);
        return briefMapper.update(patch, Wrappers.<AiBrief>lambdaUpdate()
                .eq(AiBrief::getId, briefId)
                .isNull(AiBrief::getDeliveredAt)) == 1;
    }

    /** 标记送达并记录通道；已送达的行不覆盖（避免站内先到、外部后到时改口径）。 */
    public void markDelivered(Long briefId, String channel) {
        AiBrief brief = briefMapper.selectById(briefId);
        if (brief == null || brief.getDeliveredAt() != null) {
            return;
        }
        brief.setDeliveredAt(LocalDateTime.now());
        brief.setDeliveryChannel(channel);
        brief.setUpdatedAt(LocalDateTime.now());
        briefMapper.updateById(brief);
    }
}

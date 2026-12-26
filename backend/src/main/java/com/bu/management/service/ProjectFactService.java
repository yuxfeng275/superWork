package com.bu.management.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.bu.management.config.ProjectContextProperties;
import com.bu.management.entity.BuKeyMatter;
import com.bu.management.entity.EmailMessage;
import com.bu.management.entity.Meeting;
import com.bu.management.entity.Project;
import com.bu.management.entity.ProjectFact;
import com.bu.management.entity.YunxiaoWorkitemCache;
import com.bu.management.mapper.BuKeyMatterMapper;
import com.bu.management.mapper.EmailMessageMapper;
import com.bu.management.mapper.MeetingMapper;
import com.bu.management.mapper.ProjectFactMapper;
import com.bu.management.mapper.ProjectMapper;
import com.bu.management.mapper.YunxiaoWorkitemCacheMapper;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

/**
 * 项目事实层：把「已经进系统」的信息按项目归一成一条条可溯源的事实。
 *
 * <p>约束（见 docs/project-agent-loop-plan.md §5.1）：
 * <ul>
 *   <li>只抄不改：每条事实都带 source_type + source_ref，能点回原始会议/邮件/工作项；</li>
 *   <li>幂等：dedupe_hash = sha256(source_type|source_ref)，重复汇入只更新不新增；</li>
 *   <li>会话语义：会议沿用「上传人可见」的既有口径，其余按项目可见；</li>
 *   <li>体量受控：单源每次最多拉 maxSourceRows 行，首次汇入不会被历史数据拖垮。</li>
 * </ul>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ProjectFactService {

    public static final String SOURCE_MEETING = "MEETING";
    public static final String SOURCE_EMAIL = "EMAIL";
    public static final String SOURCE_WORKITEM = "WORKITEM";
    public static final String SOURCE_KEY_MATTER = "KEY_MATTER";

    /** 手工投递来源：本机文件上传、补充说明、聊天记录导出（见 ProjectFactIntakeController）。 */
    public static final String SOURCE_FILE_UPLOAD = "FILE_UPLOAD";
    public static final String SOURCE_NOTE = "NOTE";
    public static final String SOURCE_CHAT_EXPORT = "CHAT_EXPORT";

    /** 制品采纳后的回流来源（不参与系统内汇入，只由 AiArtifactService 写入）。 */
    public static final String SOURCE_ARTIFACT = "ARTIFACT";

    public static final String VISIBILITY_PROJECT = "PROJECT";
    public static final String VISIBILITY_COMPANY = "PRIVATE_COMPANY";
    public static final String VISIBILITY_OWNER = "OWNER";

    private static final int MAX_TITLE = 300;
    private static final int MAX_DIGEST = 1000;
    private static final int DEFAULT_LIMIT = 100;
    private static final int MAX_LIMIT = 500;
    /** 低质阈值：body 空且 digest 短于该长度就算低质（只有标题的空壳）。 */
    private static final int LOW_QUALITY_DIGEST_MIN = 40;

    private final ProjectFactMapper factMapper;
    private final ProjectMapper projectMapper;
    private final MeetingMapper meetingMapper;
    private final EmailMessageMapper emailMessageMapper;
    private final YunxiaoWorkitemCacheMapper workitemCacheMapper;
    private final BuKeyMatterMapper keyMatterMapper;
    private final ProjectContextProperties properties;
    private final ProjectFactPolicy factPolicy;
    /** 入库前脉络：五类敏感数据在这里就被换成占位符，原文绝不落库。 */
    private final FactRedactionService redactionService;
    /** 会议自动归属：上传时没认领项目的会议先在这里找唯一确定的项目，只查不写。 */
    private final MeetingProjectAttributionService meetingAttributionService;

    /** 公司域名白名单（逗号分隔），空则来信一律按项目可见（不猜）。 */
    @Value("${email.company-domains:}")
    private String companyDomains;

    /** 单个项目的一次汇入；返回新增或更新的条数。 */
    @Transactional
    public int ingestProject(Long projectId, LocalDateTime since) {
        if (projectId == null) {
            return 0;
        }
        int changed = 0;
        changed += ingestMeetings(projectId, since, null, true);
        changed += ingestEmails(projectId, since, null);
        changed += ingestWorkitems(projectId, since, null);
        changed += ingestKeyMatters(projectId, since, null);
        return changed;
    }

    /**
     * 巡检专用：严格限定已归属项目 + [since, until) 窗口。
     *
     * <p>不读取/推断全局未归属会议，也不更新其它项目的归属；四种来源都在排序和 LIMIT
     * 之前把实际发生时刻的上界推到 SQL，补跑不会被窗口之后的 200 条挤掉。
     */
    @Transactional
    public int ingestProjectWindow(Long projectId, LocalDateTime since, LocalDateTime until) {
        if (projectId == null || since == null || until == null || !since.isBefore(until)) {
            return 0;
        }
        int changed = 0;
        changed += ingestMeetings(projectId, since, until, false);
        changed += ingestEmails(projectId, since, until);
        changed += ingestWorkitems(projectId, since, until);
        changed += ingestKeyMatters(projectId, since, until);
        return changed;
    }

    /** 全部项目的一次汇入（定时任务用）；返回新增或更新的条数。 */
    public int ingestAllSince(LocalDateTime since) {
        List<Project> projects = projectMapper.selectList(new LambdaQueryWrapper<Project>()
                .select(Project::getId));
        int changed = 0;
        for (Project project : projects) {
            try {
                changed += ingestProject(project.getId(), since);
            } catch (Exception e) {
                // 单个项目汇入失败不影响其它项目
                log.warn("项目 {} 事实汇入失败: {}", project.getId(), e.getMessage());
            }
        }
        return changed;
    }

    /** 供 autoloop 读取的项目上下文；types 为空表示全部来源。 */
    public List<ProjectFact> query(Long projectId, List<String> types, LocalDateTime since, int limit) {
        return query(projectId, types, since, limit, 0);
    }

    /**
     * 分页取事实：排序口径与上面完全一致（happened_at 倒序），额外跳过前 offset 条。
     *
     * <p>汇总要算全量数字，必须靠它一页页翻。排序再加 id 倒序兜底：只有 happened_at 一个排序键时，
     * 同一时刻的多条事实在翻页之间顺序不稳定，limit/offset 会重复或漏行，分页统计出来的总量就是错的。
     * offset 小于 0 按 0 处理（SQL 里负 offset 直接报错）。
     */
    public List<ProjectFact> query(Long projectId, List<String> types, LocalDateTime since, int limit,
            int offset) {
        int size = limit <= 0 ? DEFAULT_LIMIT : Math.min(limit, MAX_LIMIT);
        LambdaQueryWrapper<ProjectFact> wrapper = new LambdaQueryWrapper<ProjectFact>()
                .eq(ProjectFact::getProjectId, projectId)
                .orderByDesc(ProjectFact::getHappenedAt)
                .orderByDesc(ProjectFact::getId)
                .last("limit " + size + " offset " + Math.max(offset, 0));
        if (types != null && !types.isEmpty()) {
            wrapper.in(ProjectFact::getSourceType, types);
        }
        if (since != null) {
            wrapper.ge(ProjectFact::getHappenedAt, since);
        }
        return factMapper.selectList(wrapper);
    }

    /**
     * 供 AI 工具读取：先判项目准入，再按 {@link ProjectFactPolicy} 过滤可见性。
     *
     * <p>这里的 projectId 是模型给的，绝不能信：非成员换个 ID 就能读到别人的项目事实。
     * 准入不通过直接返回空列表（工具路径要好读，不抛异常）；
     * 可见性口径与网页列表同一份实现，不再在 SQL 里另拼一套条件。
     */
    public List<ProjectFact> queryForAgent(Long userId, Long projectId, List<String> types,
            LocalDateTime since, int limit) {
        return query(userId, projectId, types, since, null, limit, 0, false);
    }

    /** 同上，并带排他上界：夜间补跑不吸收业务日之后的项目事实。 */
    public List<ProjectFact> queryForAgent(Long userId, Long projectId, List<String> types,
            LocalDateTime since, LocalDateTime until, int limit) {
        return query(userId, projectId, types, since, until, limit, 0, false);
    }

    /**
     * 夜间项目评审专用：project_facts 回调与夜间批事实预检共用同一份可分享文件事实口径。
     *
     * <p>文件事实只有文件与事实本身都是 PROJECT 才进入夜间候选，避免 OWNER/PRIVATE_COMPANY
     * 的文件内容被自动带进将进入项目评审的制品；其他来源仍按当前用户的既有可见性读取。
     */
    public List<ProjectFact> queryForNightProject(Long userId, Long projectId, List<String> types,
            LocalDateTime since, int limit) {
        return query(userId, projectId, types, since, null, limit, 0, true);
    }

    /**
     * 夜间证据窗口：下界与上界都由持久化业务日计算，排他上界用于排除业务日之后的新事实。
     */
    public List<ProjectFact> queryForNightProject(Long userId, Long projectId, List<String> types,
            LocalDateTime since, LocalDateTime until, int limit) {
        return query(userId, projectId, types, since, until, limit, 0, true);
    }

    /** 夜间预检/交接共用的候选：先走可见性，再取项目级可用的非私有项。 */
    public List<ProjectFact> queryForNightUsable(Long userId, Long projectId,
            LocalDateTime since, LocalDateTime until, int limit) {
        return queryForNightUsable(userId, projectId, null, since, until, limit);
    }

    /**
     * 同上并保留工具 types/limit 合同；先按页取原始事实再过滤，避免前置私有项
     * 占满固定 LIMIT 后误判为“没有可用资料”。
     */
    public List<ProjectFact> queryForNightUsable(Long userId, Long projectId, List<String> types,
            LocalDateTime since, LocalDateTime until, int limit) {
        if (!factPolicy.canRead(userId, projectId)) {
            return List.of();
        }
        int target = limit <= 0 ? DEFAULT_LIMIT : Math.min(limit, MAX_LIMIT);
        int pageSize = Math.min(Math.max(target, 100), MAX_LIMIT);
        List<ProjectFact> usable = new ArrayList<>();
        int offset = 0;
        while (usable.size() < target) {
            // 下一页大小必须以“原始页”为准；可见性过滤后的结果变小不代表数据已查完。
            List<ProjectFact> raw = queryRawPage(projectId, types, since, until, pageSize, offset);
            if (raw.isEmpty()) {
                break;
            }
            List<ProjectFact> visible = factPolicy.visibleForNightProject(
                    userId, projectId, raw);
            usable.addAll(factPolicy.nightUsable(visible));
            if (raw.size() < pageSize) {
                break;
            }
            offset += pageSize;
        }
        return usable.size() > target ? new ArrayList<>(usable.subList(0, target)) : usable;
    }

    /** 同窗口内是否存在任意当前用户可见的夜间事实；用于区分“无资料”和“仅不可共享资料”。 */
    public boolean hasVisibleNightFacts(Long userId, Long projectId,
            LocalDateTime since, LocalDateTime until) {
        if (!factPolicy.canRead(userId, projectId)) {
            return false;
        }
        int pageSize = 100;
        int offset = 0;
        while (true) {
            List<ProjectFact> raw = queryRawPage(projectId, null, since, until, pageSize, offset);
            if (raw.isEmpty()) {
                return false;
            }
            if (!factPolicy.visibleForNightProject(userId, projectId, raw).isEmpty()) {
                return true;
            }
            if (raw.size() < pageSize) {
                return false;
            }
            offset += pageSize;
        }
    }

    /** 原始事实页：不加用户可见性过滤，由调用方按 ProjectFactPolicy 统一过滤。 */
    private List<ProjectFact> queryRawPage(Long projectId, List<String> types,
            LocalDateTime since, LocalDateTime until, int limit, int offset) {
        int size = limit <= 0 ? DEFAULT_LIMIT : Math.min(limit, MAX_LIMIT);
        LambdaQueryWrapper<ProjectFact> wrapper = new LambdaQueryWrapper<ProjectFact>()
                .eq(ProjectFact::getProjectId, projectId)
                .orderByDesc(ProjectFact::getHappenedAt)
                .orderByDesc(ProjectFact::getId)
                .last("limit " + size + " offset " + Math.max(offset, 0));
        if (types != null && !types.isEmpty()) {
            wrapper.in(ProjectFact::getSourceType, types);
        }
        if (since != null) {
            wrapper.ge(ProjectFact::getHappenedAt, since);
        }
        if (until != null) {
            wrapper.lt(ProjectFact::getHappenedAt, until);
        }
        return factMapper.selectList(wrapper);
    }

    /**
     * 内部无成员身份读取：非文件事实保持原语义，文件事实只返回项目可分享的 PROJECT 交集。
     */
    public List<ProjectFact> queryProjectShareable(Long projectId, List<String> types,
            LocalDateTime since, int limit) {
        return factPolicy.visibleProjectShareableFiles(projectId,
                query(projectId, types, since, limit));
    }

    private List<ProjectFact> query(Long userId, Long projectId, List<String> types,
            LocalDateTime since, LocalDateTime until, int limit, int offset,
            boolean projectShareableFileFacts) {
        if (!factPolicy.canRead(userId, projectId)) {
            log.debug("AI 取数拒绝：用户 {} 对项目 {} 无读权限，返回空事实", userId, projectId);
            return List.of();
        }
        int size = limit <= 0 ? DEFAULT_LIMIT : Math.min(limit, MAX_LIMIT);
        LambdaQueryWrapper<ProjectFact> wrapper = new LambdaQueryWrapper<ProjectFact>()
                .eq(ProjectFact::getProjectId, projectId)
                .orderByDesc(ProjectFact::getHappenedAt)
                .orderByDesc(ProjectFact::getId)
                .last("limit " + size + " offset " + Math.max(offset, 0));
        if (types != null && !types.isEmpty()) {
            wrapper.in(ProjectFact::getSourceType, types);
        }
        if (since != null) {
            wrapper.ge(ProjectFact::getHappenedAt, since);
        }
        if (until != null) {
            wrapper.lt(ProjectFact::getHappenedAt, until);
        }
        List<ProjectFact> raw = factMapper.selectList(wrapper);
        return projectShareableFileFacts
                ? factPolicy.visibleForNightProject(userId, projectId, raw)
                : factPolicy.visible(userId, projectId, raw);
    }

    /**
     * 按 ID 回查一条当前用户可见的事实；不存在、跨项目或不可见一律返回 null。
     * 文件事实走同一 ProjectFactPolicy，包含 canonical/legacy 与文件的交集。
     */
    public ProjectFact findVisibleById(Long userId, Long projectId, Long factId) {
        if (projectId == null || factId == null) {
            return null;
        }
        ProjectFact fact = factMapper.selectById(factId);
        if (fact == null || !Objects.equals(fact.getProjectId(), projectId)) {
            return null;
        }
        List<ProjectFact> visible = factPolicy.visible(userId, projectId, List.of(fact));
        return visible.isEmpty() ? null : visible.get(0);
    }

    /** 一次汇入涉及的项目（便于人工确认「皇家项目」绑对了）。 */
    public Set<Long> projectsWithFacts() {
        Set<Long> ids = new LinkedHashSet<>();
        for (ProjectFact fact : factMapper.selectList(new LambdaQueryWrapper<ProjectFact>()
                .select(ProjectFact::getProjectId).last("limit " + MAX_LIMIT))) {
            if (fact.getProjectId() != null) {
                ids.add(fact.getProjectId());
            }
        }
        return ids;
    }

    // ==================== 来源适配器 ====================

    private int ingestMeetings(Long projectId, LocalDateTime since, LocalDateTime until,
                               boolean attributeOrphans) {
        if (attributeOrphans) {
            // 普通半小时汇入保留原行为：没认领项目的会议先按既有规则唯一命中才回写。
            List<Meeting> orphans = meetingMapper.selectList(new LambdaQueryWrapper<Meeting>()
                    .isNull(Meeting::getProjectId)
                    .ge(Meeting::getUpdatedAt, since)
                    .orderByDesc(Meeting::getUpdatedAt)
                    .last("limit " + properties.getMaxSourceRows()));
            for (Meeting orphan : orphans) {
                if (orphan.getProjectId() != null) {
                    continue;
                }
                Long attributed = meetingAttributionService.attribute(orphan);
                if (attributed == null) {
                    continue;
                }
                orphan.setProjectId(attributed);
                meetingMapper.updateById(orphan);
            }
        }

        LambdaQueryWrapper<Meeting> meetingQuery = new LambdaQueryWrapper<Meeting>()
                .eq(Meeting::getProjectId, projectId);
        if (until != null) {
            // 严格窗口按实际 happenedAt（会议日期零点或创建时间）同时收上下界；旧汇入仍看 updatedAt 下界。
            meetingQuery.apply("COALESCE(meeting_date, created_at) >= {0}", since)
                    .apply("COALESCE(meeting_date, created_at) < {0}", until);
        } else {
            meetingQuery.ge(Meeting::getUpdatedAt, since);
        }
        List<Meeting> rows = meetingMapper.selectList(meetingQuery
                .orderByDesc(Meeting::getUpdatedAt)
                .last("limit " + properties.getMaxSourceRows()));
        int changed = 0;
        for (Meeting meeting : rows) {
            LocalDateTime happenedAt = meeting.getMeetingDate() == null
                    ? meeting.getCreatedAt()
                    : meeting.getMeetingDate().atStartOfDay();
            changed += upsert(new FactDraft(
                    projectId,
                    SOURCE_MEETING,
                    "meeting:" + meeting.getId(),
                    meeting.getOwnerUserId(),
                    happenedAt,
                    truncate(meeting.getTitle(), MAX_TITLE),
                    meeting.getSummaryJson(),
                    // 会议 v1 口径：只有上传人可见
                    VISIBILITY_OWNER));
        }
        return changed;
    }

    private int ingestEmails(Long projectId, LocalDateTime since, LocalDateTime until) {
        LambdaQueryWrapper<EmailMessage> query = new LambdaQueryWrapper<EmailMessage>()
                .eq(EmailMessage::getProjectId, projectId);
        if (until != null) {
            query.apply("COALESCE(received_at, created_at) >= {0}", since)
                    .apply("COALESCE(received_at, created_at) < {0}", until);
        } else {
            query.ge(EmailMessage::getReceivedAt, since);
        }
        List<EmailMessage> rows = emailMessageMapper.selectList(query
                .orderByDesc(EmailMessage::getReceivedAt)
                .last("limit " + properties.getMaxSourceRows()));
        // 可见性由发件人域决定：白名单为空一律按项目可见；发件人域不在白名单里的外部来信降级为公司可见。
        Set<String> companyDomainSet = new LinkedHashSet<>();
        if (StringUtils.hasText(companyDomains)) {
            for (String domain : companyDomains.split(",")) {
                String value = domain.trim().toLowerCase(Locale.ROOT);
                if (!value.isEmpty()) {
                    companyDomainSet.add(value);
                }
            }
        }
        int changed = 0;
        for (EmailMessage mail : rows) {
            LocalDateTime happenedAt = mail.getReceivedAt() == null ? mail.getCreatedAt() : mail.getReceivedAt();
            String senderDomain = null;
            if (mail.getSenderAddress() != null) {
                int at = mail.getSenderAddress().lastIndexOf('@');
                if (at >= 0 && at < mail.getSenderAddress().length() - 1) {
                    senderDomain = mail.getSenderAddress().substring(at + 1).trim().toLowerCase(Locale.ROOT);
                }
            }
            // 域无法判定时不猜，按项目可见；确认是外部域才降级
            String visibility = !companyDomainSet.isEmpty()
                    && senderDomain != null
                    && !companyDomainSet.contains(senderDomain)
                    ? VISIBILITY_COMPANY
                    : VISIBILITY_PROJECT;
            changed += upsert(new FactDraft(
                    projectId,
                    SOURCE_EMAIL,
                    "email_message:" + mail.getId(),
                    mail.getOwnerUserId(),
                    happenedAt,
                    truncate(mail.getSubject(), MAX_TITLE),
                    mail.getBodyText(),
                    visibility));
        }
        return changed;
    }

    private int ingestWorkitems(Long projectId, LocalDateTime since, LocalDateTime until) {
        LambdaQueryWrapper<YunxiaoWorkitemCache> query = new LambdaQueryWrapper<YunxiaoWorkitemCache>()
                .eq(YunxiaoWorkitemCache::getProjectId, projectId)
                .eq(YunxiaoWorkitemCache::getActive, 1);
        if (until != null) {
            query.apply("COALESCE(last_synced_at, created_at) >= {0}", since)
                    .apply("COALESCE(last_synced_at, created_at) < {0}", until);
        } else {
            query.ge(YunxiaoWorkitemCache::getLastSyncedAt, since);
        }
        List<YunxiaoWorkitemCache> rows = workitemCacheMapper.selectList(query
                .orderByDesc(YunxiaoWorkitemCache::getLastSyncedAt)
                .last("limit " + properties.getMaxSourceRows()));
        int changed = 0;
        for (YunxiaoWorkitemCache item : rows) {
            LocalDateTime happenedAt = item.getLastSyncedAt() == null
                    ? item.getCreatedAt()
                    : item.getLastSyncedAt();
            changed += upsert(new FactDraft(
                    projectId,
                    SOURCE_WORKITEM,
                    "yunxiao_workitem:" + item.getId(),
                    null,
                    happenedAt,
                    truncate(joinSerial(item.getSerialNumber(), item.getTitle()), MAX_TITLE),
                    item.getRawJson(),
                    VISIBILITY_PROJECT));
        }
        return changed;
    }

    private int ingestKeyMatters(Long projectId, LocalDateTime since, LocalDateTime until) {
        LambdaQueryWrapper<BuKeyMatter> query = new LambdaQueryWrapper<BuKeyMatter>()
                .isNull(BuKeyMatter::getDeletedAt)
                .eq(BuKeyMatter::getProjectId, projectId);
        if (until != null) {
            query.apply("COALESCE(updated_at, created_at) >= {0}", since)
                    .apply("COALESCE(updated_at, created_at) < {0}", until);
        } else {
            query.ge(BuKeyMatter::getUpdatedAt, since);
        }
        List<BuKeyMatter> rows = keyMatterMapper.selectList(query
                .orderByDesc(BuKeyMatter::getUpdatedAt)
                .last("limit " + properties.getMaxSourceRows()));
        int changed = 0;
        for (BuKeyMatter matter : rows) {
            LocalDateTime happenedAt = matter.getUpdatedAt() == null
                    ? matter.getCreatedAt()
                    : matter.getUpdatedAt();
            changed += upsert(new FactDraft(
                    projectId,
                    SOURCE_KEY_MATTER,
                    "bu_key_matter:" + matter.getId(),
                    matter.getOwnerId(),
                    happenedAt,
                    truncate(matter.getTitle(), MAX_TITLE),
                    matter.getDescription(),
                    VISIBILITY_PROJECT));
        }
        return changed;
    }

    // ==================== 落库 ====================

    /**
     * 采纳回流：制品被应用（APPROVED → APPLIED）后写成一条项目事实，采纳即新事实。
     *
     * <p>source_type=ARTIFACT、source_ref=ai_artifact:{id}，按 dedupe_hash 幂等，
     * 重复采纳同一制品只更新不重复；项目可见，不归属到某个具体人。
     */
    @Transactional
    public void recordArtifactFact(Long projectId, Long artifactId, String title, String content) {
        if (projectId == null || artifactId == null) {
            throw new IllegalArgumentException("项目 ID 与制品 ID 不能为空");
        }
        upsert(new FactDraft(
                projectId,
                SOURCE_ARTIFACT,
                "ai_artifact:" + artifactId,
                null,
                LocalDateTime.now(),
                truncate(title, MAX_TITLE),
                content,
                VISIBILITY_PROJECT));
    }

    /**
     * 手工投递入口（文件 / 补充说明 / 聊天记录）：直接写一条事实，按 dedupe_hash 幂等。
     *
     * @param body 可为 null；title 截断到 300 字；visibility 缺省为项目可见
     * @return 新增或更新的条数（0 表示入参不完整被跳过）
     */
    @Transactional
    public int appendManual(Long projectId, String sourceType, String sourceRef, Long actorId,
            LocalDateTime happenedAt, String title, String body, String visibility) {
        return appendManual(projectId, sourceType, sourceRef, actorId, happenedAt, title, body,
                visibility, true);
    }

    /** updateContent=false 时保留已有事实的人写标题/正文，仅用于旧文件无备注重传。 */
    @Transactional
    public int appendManual(Long projectId, String sourceType, String sourceRef, Long actorId,
            LocalDateTime happenedAt, String title, String body, String visibility,
            boolean updateContent) {
        if (projectId == null || !StringUtils.hasText(sourceType) || !StringUtils.hasText(sourceRef)) {
            return 0;
        }
        return upsert(new FactDraft(
                projectId,
                sourceType.strip(),
                sourceRef.strip(),
                actorId,
                happenedAt == null ? LocalDateTime.now() : happenedAt,
                truncate(title, MAX_TITLE),
                body,
                StringUtils.hasText(visibility) ? visibility.strip() : VISIBILITY_PROJECT),
                false, updateContent);
    }

    /** 按来源回读一条事实（投递接口用来把落库结果返回给调用方）。 */
    public ProjectFact find(String sourceType, String sourceRef) {
        if (!StringUtils.hasText(sourceType) || !StringUtils.hasText(sourceRef)) {
            return null;
        }
        return findByHash(dedupeHash(sourceType.strip(), sourceRef.strip()));
    }

    private ProjectFact findByHash(String hash) {
        return factMapper.selectOne(new LambdaQueryWrapper<ProjectFact>()
                .eq(ProjectFact::getDedupeHash, hash)
                .last("limit 1"));
    }

    /**
     * 统一空间的文件投递：把一份文件变成一条 {@code FILE_UPLOAD} 事实。
     *
     * <p>同一文件重复投递时 source_ref 不变（{@code file:<id>}），dedupe_hash 自然命中同一条事实，
     * 只刷新摘要与时间；归属与可见性沿用原投递人（见 {@code upsert} 的 foreignActor 保护）。
     *
     * @param projectId 归属项目
     * @param actorId   投递人（决定归属与可见性）
     * @param fileId    ai_file.id
     * @param filename  原始文件名
     * @param textForDigest 供摘要使用的文本（文件名 + 大小 + 文本开头），不存原文
     * @param happenedAt 投递时间
     * @param visibility PROJECT / PRIVATE_COMPANY / OWNER
     * @return 新增或刷新 1，跳过 0
     */
    public int upsertFileFact(Long projectId, Long actorId, Long fileId, String filename,
                              String textForDigest, LocalDateTime happenedAt, String visibility) {
        return upsertFileFact(projectId, actorId, fileId, filename, textForDigest, happenedAt,
                visibility, true);
    }

    /** 文件事实写入；updateContent=false 时只修对象/可见性，不覆盖已有的人写说明。 */
    public int upsertFileFact(Long projectId, Long actorId, Long fileId, String filename,
                              String textForDigest, LocalDateTime happenedAt, String visibility,
                              boolean updateContent) {
        if (projectId == null || fileId == null) {
            return 0;
        }
        return upsert(new FactDraft(projectId, SOURCE_FILE_UPLOAD, "file:" + fileId, actorId,
                happenedAt, filename, textForDigest,
                visibility == null || visibility.isBlank() ? VISIBILITY_PROJECT : visibility),
                true, updateContent);
    }

    private record FactDraft(Long projectId, String sourceType, String sourceRef, Long actorId,
                             LocalDateTime happenedAt, String title, String body, String visibility) {
    }

    private int upsert(FactDraft draft) {
        return upsert(draft, false, true);
    }

    /**
     * 共享事实 upsert。只有统一文件空间的 {@code file:<id>} 写入允许在唯一键冲突后回读既有行，
     * 其他来源（会议/邮件/旧 appendManual）保持原来的冲突反应，不在这里静默吞掉。
     */
    private int upsert(FactDraft draft, boolean fileFactPath, boolean updateContent) {
        if (!StringUtils.hasText(draft.sourceRef()) || draft.happenedAt() == null) {
            return 0;
        }
        // 先脉络再落库：title / body 都换成脉络后的文本，digest 也基于脉络后的内容，原文绝不入库
        String safeTitle = redactionService.redact(draft.title());
        String safeBody = redactionService.redact(draft.body());
        String hash = dedupeHash(draft.sourceType(), draft.sourceRef());
        String digest = digestOf(safeTitle, safeBody);
        LocalDateTime now = LocalDateTime.now();
        ProjectFact existing = findByHash(hash);
        if (existing == null) {
            ProjectFact fact = new ProjectFact();
            fact.setProjectId(draft.projectId());
            fact.setSourceType(draft.sourceType());
            fact.setSourceRef(draft.sourceRef());
            fact.setActorId(draft.actorId());
            fact.setHappenedAt(draft.happenedAt());
            fact.setTitle(safeTitle);
            fact.setBody(safeBody);
            fact.setDigest(digest);
            fact.setVisibility(draft.visibility());
            fact.setDedupeHash(hash);
            fact.setCreatedAt(now);
            fact.setUpdatedAt(now);
            try {
                return factMapper.insert(fact) > 0 ? 1 : 0;
            } catch (DuplicateKeyException duplicate) {
                if (!fileFactPath) {
                    throw duplicate;
                }
                // 统一文件路径的并发汇入：另一个请求已经插入，回读后按既有行更新。
                existing = findByHash(hash);
                if (existing == null) {
                    throw duplicate;
                }
            }
        }
        // 同 sha256 的来源被第二个人再投一次时，内容可以刷新，但归属与可见性属于原投递人：
        // 无条件改写会把别人的事实“偷”到自己名下，或把项目可见的证据收窄成仅本人可见。
        boolean foreignActor = existing.getActorId() != null
                && !Objects.equals(existing.getActorId(), draft.actorId());
        existing.setProjectId(draft.projectId());
        boolean updateFileContent = updateContent;
        if (!foreignActor && updateFileContent) {
            existing.setActorId(draft.actorId());
            existing.setHappenedAt(draft.happenedAt());
        }
        if (SOURCE_FILE_UPLOAD.equals(existing.getSourceType())) {
            // 文件事实按两次授权中较窄的范围保留；原投递人显式收窄时也真正收窄。
            existing.setVisibility(narrowerFileVisibility(
                    existing.getVisibility(), draft.visibility(), foreignActor));
        } else if (!foreignActor && !fileFactPath) {
            existing.setVisibility(draft.visibility());
        }
        if (updateFileContent) {
            existing.setTitle(safeTitle);
            existing.setBody(safeBody);
            existing.setDigest(digest);
        }
        existing.setUpdatedAt(now);
        if (foreignActor) {
            // 只记项目与来源类型，不记正文内容
            log.debug("事实去重命中他人来源，保留原归属与可见性: projectId={}, sourceType={}",
                    draft.projectId(), draft.sourceType());
        }
        return factMapper.updateById(existing) > 0 ? 1 : 0;
    }

    /**
     * 保留期清理：把到期的原文正文置 null，事实行与 title / digest / source_ref 全部保留。
     *
     * <p>只动传入的 source_types（目前只有 FILE_UPLOAD / CHAT_EXPORT），不会被清理归入其它来源。
     * 已经清过的行（body 为 null 或空串）不重复计入。
     *
     * @param before      时间阀值：happened_at 早于它的才清
     * @param sourceTypes 参与清理的来源类型
     * @return 被清掉正文的条数
     */
    @Transactional
    public int purgeBodies(LocalDateTime before, List<String> sourceTypes) {
        if (before == null || sourceTypes == null || sourceTypes.isEmpty()) {
            return 0;
        }
        LambdaUpdateWrapper<ProjectFact> wrapper = new LambdaUpdateWrapper<ProjectFact>()
                .in(ProjectFact::getSourceType, sourceTypes)
                .lt(ProjectFact::getHappenedAt, before)
                .isNotNull(ProjectFact::getBody)
                .ne(ProjectFact::getBody, "")
                .set(ProjectFact::getBody, null)
                .set(ProjectFact::getUpdatedAt, LocalDateTime.now());
        return factMapper.update(null, wrapper);
    }

    /**
     * 事实质量判定：body 为空且 digest 长度小于 40 视为低质（只有一句话、回查不到任何上下文）。
     *
     * <p>阈值取 40 字：一条能用的摘要至少得交待清楚「推 / 時間 / 干系人」，低于这个长度多半是
     * 只有标题的空壳。body 有内容一律算合格（原文还在，回头能查）。
     *
     * @param fact 事实；null 返回 false
     * @return true = 质量合格
     */
    public boolean qualityOf(ProjectFact fact) {
        if (fact == null) {
            return false;
        }
        boolean bodyEmpty = !StringUtils.hasText(fact.getBody());
        int digestLength = fact.getDigest() == null ? 0 : fact.getDigest().strip().length();
        return !(bodyEmpty && digestLength < LOW_QUALITY_DIGEST_MIN);
    }

    /** 摘要：标题 + 正文前若干字，供模型消费；正文不进提示词。 */
    static String digestOf(String title, String body) {
        String head = StringUtils.hasText(title) ? title.strip() : "";
        String tail = StringUtils.hasText(body) ? body.strip() : "";
        if (tail.isEmpty()) {
            return truncate(head, MAX_DIGEST);
        }
        int room = MAX_DIGEST - head.length() - 3;
        return room <= 0 ? head : head + (head.isEmpty() ? "" : " · ") + tail.substring(0, Math.min(room, tail.length()));
    }

    /**
     * 文件事实更新：取 existing / incoming 中更窄的已知口径。
     *
     * <p>非原投递人不能把更窄的新说明写入既有更宽范围；未知/有歧义则拒绝更新。
     */
    private static String narrowerFileVisibility(String existing, String incoming, boolean foreignActor) {
        String current = ProjectFactPolicy.normalizeFileVisibility(existing);
        String next = ProjectFactPolicy.normalizeFileVisibility(incoming);
        if (current == null || next == null) {
            throw new IllegalArgumentException("无法确认文件可见性");
        }
        int currentRank = fileVisibilityRank(current);
        int nextRank = fileVisibilityRank(next);
        if (foreignActor && nextRank > currentRank) {
            throw new IllegalArgumentException("不能把更窄的文件说明写入既有更宽范围");
        }
        return currentRank >= nextRank ? current : next;
    }

    private static int fileVisibilityRank(String visibility) {
        if (ProjectFactService.VISIBILITY_OWNER.equals(visibility)) {
            return 3;
        }
        if (ProjectFactService.VISIBILITY_COMPANY.equals(visibility)) {
            return 2;
        }
        return 1;
    }

    /** 幂等键：同一源对象（会议/邮件/工作项）反复汇入只更新不新增。 */
    public static String dedupeHash(String sourceType, String sourceRef) {
        try {
            MessageDigest sha256 = MessageDigest.getInstance("SHA-256");
            byte[] raw = (sourceType + "|" + sourceRef).getBytes(StandardCharsets.UTF_8);
            StringBuilder hex = new StringBuilder(64);
            for (byte b : sha256.digest(raw)) {
                hex.append(String.format("%02x", b));
            }
            return hex.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 不可用", e);
        }
    }

    private static String joinSerial(String serial, String title) {
        List<String> parts = new ArrayList<>(2);
        if (StringUtils.hasText(serial)) {
            parts.add(serial.strip());
        }
        if (StringUtils.hasText(title)) {
            parts.add(title.strip());
        }
        return String.join(" ", parts);
    }

    private static String truncate(String value, int max) {
        if (value == null) {
            return null;
        }
        String trimmed = value.strip();
        if (trimmed.length() <= max) {
            return trimmed;
        }
        return trimmed.substring(0, max);
    }
}

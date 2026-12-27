package com.bu.management.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.bu.management.dto.BuKeyMatterRequest;
import com.bu.management.dto.BuKeyMatterWeeklyUpdateRequest;
import com.bu.management.entity.BuKeyMatter;
import com.bu.management.entity.BuKeyMatterParticipant;
import com.bu.management.entity.BuKeyMatterWeeklyUpdate;
import com.bu.management.entity.Project;
import com.bu.management.entity.User;
import com.bu.management.exception.ResourceNotFoundException;
import com.bu.management.mapper.BuKeyMatterMapper;
import com.bu.management.mapper.BuKeyMatterParticipantMapper;
import com.bu.management.mapper.BuKeyMatterWeeklyUpdateMapper;
import com.bu.management.mapper.ProjectMapper;
import com.bu.management.mapper.UserMapper;
import com.bu.management.vo.BuKeyMatterAccessView;
import com.bu.management.vo.BuKeyMatterParticipantView;
import com.bu.management.vo.BuKeyMatterView;
import com.bu.management.vo.BuKeyMatterWeeklyUpdateView;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.time.temporal.TemporalAdjusters;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

@Service
@RequiredArgsConstructor
public class BuKeyMatterService {

    public static final ZoneId SHANGHAI_ZONE = ZoneId.of("Asia/Shanghai");
    public static final int DUE_SOON_WINDOW_DAYS = 7;
    public static final int DEFAULT_DUE_SOON_LEAD_DAYS = 3;

    private static final Set<String> PRIORITIES = Set.of("P0", "P1", "P2");
    private static final Set<String> STATUSES = Set.of(
            "未开始", "推进中", "有风险", "已阻塞", "已完成", "已暂停");
    private static final Set<String> EXCLUDED_REMINDER_STATUSES = Set.of("已完成", "已暂停");

    private static boolean isExcludedReminderStatus(String status) {
        return status != null && EXCLUDED_REMINDER_STATUSES.contains(status);
    }

    private final BuKeyMatterMapper matterMapper;
    private final BuKeyMatterWeeklyUpdateMapper weeklyUpdateMapper;
    private final UserMapper userMapper;
    private final ProjectMapper projectMapper;
    private final BuKeyMatterParticipantMapper participantMapper;
    private final BuKeyMatterAccessService accessService;
    private final EmailActionLinkService emailActionLinkService;
    private final UserTodoService userTodoService;

    @Transactional
    public BuKeyMatter create(BuKeyMatterRequest request, Long userId, String username) {
        accessService.requireCreate(request == null ? null : request.getOwnerId(), userId, username);
        NormalizedMatter normalized = validate(request);
        List<Long> participantIds = normalizeParticipantIds(request);
        validateParticipantIds(participantIds, request.getOwnerId());
        BuKeyMatter matter = new BuKeyMatter();
        apply(matter, request, normalized);
        matter.setCreatedBy(userId);
        matter.setCreatedAt(LocalDateTime.now(SHANGHAI_ZONE));
        matter.setUpdatedAt(LocalDateTime.now(SHANGHAI_ZONE));
        matterMapper.insert(matter);
        syncParticipants(matter.getId(), participantIds);
        return matter;
    }

    public List<BuKeyMatterView> list(String keyword, String status, String priority,
                                      Long ownerId, Long projectId) {
        return list(keyword, parseStatuses(status, null), priority, ownerId, projectId, null, null);
    }

    public record DeletedMatterView(
            Long id,
            String title,
            String projectName,
            String ownerName,
            Long createdBy,
            String createdByName,
            Long deletedBy,
            String deletedByName,
            LocalDateTime deletedAt,
            String deleteReason,
            String priority,
            String status,
            Integer progress,
            LocalDate plannedCompletionDate,
            int weeklyUpdateCount) {
    }

    public record DeadlineReminderItem(
            Long id,
            String title,
            String projectName,
            String priority,
            String status,
            Integer progress,
            LocalDate plannedCompletionDate,
            String category,
            int overdueDays,
            int remainingDays,
            int reminderWindowDays) {
    }

    public static int resolveDueSoonLeadDays(BuKeyMatter matter) {
        if (matter == null) {
            return DEFAULT_DUE_SOON_LEAD_DAYS;
        }
        return resolveDueSoonLeadDays(
                matter.getStartDate(),
                matter.getCreatedAt(),
                matter.getPlannedCompletionDate());
    }

    public static int resolveDueSoonLeadDays(
            LocalDate startDate,
            LocalDateTime createdAt,
            LocalDate plannedCompletionDate) {
        if (plannedCompletionDate == null) {
            return DEFAULT_DUE_SOON_LEAD_DAYS;
        }
        LocalDate effectiveStart = startDate != null
                ? startDate
                : (createdAt != null ? createdAt.toLocalDate() : null);
        if (effectiveStart == null || effectiveStart.isAfter(plannedCompletionDate)) {
            return DEFAULT_DUE_SOON_LEAD_DAYS;
        }
        long cycleDays = ChronoUnit.DAYS.between(effectiveStart, plannedCompletionDate);
        if (cycleDays <= 1) {
            return 0;
        }
        if (cycleDays <= 3) {
            return 1;
        }
        if (cycleDays <= 7) {
            return 2;
        }
        if (cycleDays <= 14) {
            return 3;
        }
        if (cycleDays <= 30) {
            return 5;
        }
        return DUE_SOON_WINDOW_DAYS;
    }

    public record MyDeadlineReminderView(
            LocalDate today,
            int dueSoonWindowDays,
            int overdueCount,
            int dueSoonCount,
            List<DeadlineReminderItem> overdue,
            List<DeadlineReminderItem> dueSoon) {
        public static MyDeadlineReminderView empty(LocalDate today) {
            return new MyDeadlineReminderView(
                    today, DUE_SOON_WINDOW_DAYS, 0, 0, List.of(), List.of());
        }
    }

    public MyDeadlineReminderView getMyDeadlineReminders(Long userId, String username) {
        return getMyDeadlineReminders(userId, username, LocalDate.now(SHANGHAI_ZONE));
    }

    public MyDeadlineReminderView getMyDeadlineReminders(Long userId, String username, LocalDate today) {
        LocalDate baseToday = today == null ? LocalDate.now(SHANGHAI_ZONE) : today;
        BuKeyMatterAccessView access = userId == null ? null : accessService.resolveAccess(userId, username);
        if (access == null || !access.isCanAccess()) {
            return MyDeadlineReminderView.empty(baseToday);
        }
        LocalDate dueSoonEnd = baseToday.plusDays(DUE_SOON_WINDOW_DAYS);
        List<BuKeyMatter> candidates = matterMapper.selectList(
                new LambdaQueryWrapper<BuKeyMatter>()
                        .isNull(BuKeyMatter::getDeletedAt)
                        .eq(BuKeyMatter::getOwnerId, userId)
                        .isNotNull(BuKeyMatter::getPlannedCompletionDate)
                        .le(BuKeyMatter::getPlannedCompletionDate, dueSoonEnd)
                        .notIn(BuKeyMatter::getStatus, EXCLUDED_REMINDER_STATUSES));
        if (candidates == null || candidates.isEmpty()) {
            return MyDeadlineReminderView.empty(baseToday);
        }
        List<BuKeyMatter> eligible = candidates.stream()
                .filter(matter -> {
                    if (matter == null
                            || matter.getDeletedAt() != null
                            || !userId.equals(matter.getOwnerId())
                            || matter.getPlannedCompletionDate() == null
                            || matter.getPlannedCompletionDate().isAfter(dueSoonEnd)
                            || isExcludedReminderStatus(matter.getStatus())) {
                        return false;
                    }
                    LocalDate planned = matter.getPlannedCompletionDate();
                    if (planned.isBefore(baseToday)) {
                        return true;
                    }
                    long remainingDays = ChronoUnit.DAYS.between(baseToday, planned);
                    return remainingDays <= resolveDueSoonLeadDays(matter);
                })
                .toList();
        if (eligible.isEmpty()) {
            return MyDeadlineReminderView.empty(baseToday);
        }
        Map<Long, Project> projectsById = loadProjects(eligible);
        List<DeadlineReminderItem> overdue = new ArrayList<>();
        List<DeadlineReminderItem> dueSoon = new ArrayList<>();
        for (BuKeyMatter matter : eligible) {
            LocalDate planned = matter.getPlannedCompletionDate();
            String projectName = resolveProjectDisplayName(matter.getProjectId(), projectsById);
            int reminderWindowDays = resolveDueSoonLeadDays(matter);
            if (planned.isBefore(baseToday)) {
                int overdueDays = Math.toIntExact(ChronoUnit.DAYS.between(planned, baseToday));
                overdue.add(new DeadlineReminderItem(
                        matter.getId(),
                        matter.getTitle(),
                        projectName,
                        matter.getPriority(),
                        matter.getStatus(),
                        matter.getProgress(),
                        planned,
                        "OVERDUE",
                        overdueDays,
                        0,
                        reminderWindowDays));
            } else {
                int remainingDays = Math.toIntExact(ChronoUnit.DAYS.between(baseToday, planned));
                dueSoon.add(new DeadlineReminderItem(
                        matter.getId(),
                        matter.getTitle(),
                        projectName,
                        matter.getPriority(),
                        matter.getStatus(),
                        matter.getProgress(),
                        planned,
                        "DUE_SOON",
                        0,
                        remainingDays,
                        reminderWindowDays));
            }
        }
        overdue.sort(Comparator
                .comparingInt(DeadlineReminderItem::overdueDays).reversed()
                .thenComparingInt(item -> priorityRank(item.priority()))
                .thenComparing(DeadlineReminderItem::id, Comparator.nullsLast(Long::compareTo)));
        dueSoon.sort(Comparator
                .comparingInt(DeadlineReminderItem::remainingDays)
                .thenComparingInt(item -> priorityRank(item.priority()))
                .thenComparing(DeadlineReminderItem::id, Comparator.nullsLast(Long::compareTo)));
        return new MyDeadlineReminderView(
                baseToday,
                DUE_SOON_WINDOW_DAYS,
                overdue.size(),
                dueSoon.size(),
                List.copyOf(overdue),
                List.copyOf(dueSoon));
    }

    public List<BuKeyMatterView> list(String keyword, List<String> statuses, String priority,
                                      Long ownerId, Long projectId, String sortBy, String sortDir) {
        LambdaQueryWrapper<BuKeyMatter> query = new LambdaQueryWrapper<>();
        query.isNull(BuKeyMatter::getDeletedAt);
        if (StringUtils.hasText(keyword)) {
            String trimmedKeyword = keyword.trim();
            query.and(wrapper -> wrapper.like(BuKeyMatter::getTitle, trimmedKeyword)
                    .or().like(BuKeyMatter::getDescription, trimmedKeyword));
        }
        if (statuses != null && !statuses.isEmpty()) {
            if (statuses.size() == 1) {
                query.eq(BuKeyMatter::getStatus, statuses.get(0));
            } else {
                query.in(BuKeyMatter::getStatus, statuses);
            }
        }
        query.eq(StringUtils.hasText(priority), BuKeyMatter::getPriority, priority)
                .eq(ownerId != null, BuKeyMatter::getOwnerId, ownerId);
        if (projectId != null) {
            if (projectId == 0L) {
                // 哨兵值 0：仅返回未关联项目（project_id IS NULL）的事项
                query.isNull(BuKeyMatter::getProjectId);
            } else {
                List<Project> allProjects = projectMapper.selectList(null);
                Set<Long> projectScope = allProjects.stream()
                        .filter(project -> projectId.equals(project.getId()) || projectId.equals(project.getParentId()))
                        .map(Project::getId)
                        .collect(Collectors.toSet());
                query.in(BuKeyMatter::getProjectId, projectScope);
            }
        }
        query.orderByAsc(BuKeyMatter::getSortOrder)
                .orderByDesc(BuKeyMatter::getUpdatedAt);
        List<BuKeyMatterView> views = new ArrayList<>(buildViews(matterMapper.selectList(query), currentWeekStart()));
        if ("plannedCompletionDate".equalsIgnoreCase(sortBy)) {
            boolean desc = "desc".equalsIgnoreCase(sortDir);
            Comparator<LocalDate> dateComparator = desc ? Comparator.reverseOrder() : Comparator.naturalOrder();
            views.sort(Comparator.comparing(
                    BuKeyMatterView::getPlannedCompletionDate,
                    Comparator.nullsLast(dateComparator)));
        }
        return views;
    }

    public static List<String> parseStatuses(String status, List<String> statuses) {
        LinkedHashSet<String> result = new LinkedHashSet<>();
        if (StringUtils.hasText(status)) {
            for (String part : status.split(",")) {
                if (StringUtils.hasText(part)) {
                    result.add(part.trim());
                }
            }
        }
        if (statuses != null) {
            for (String item : statuses) {
                if (StringUtils.hasText(item)) {
                    for (String part : item.split(",")) {
                        if (StringUtils.hasText(part)) {
                            result.add(part.trim());
                        }
                    }
                }
            }
        }
        return new ArrayList<>(result);
    }

    public BuKeyMatterView get(Long id) {
        return buildViews(List.of(findMatter(id)), currentWeekStart()).get(0);
    }

    @Transactional
    public BuKeyMatter update(Long id, BuKeyMatterRequest request, Long userId, String username) {
        BuKeyMatter matter = findMatterForUpdate(id);
        accessService.requireEdit(matter, userId, username);
        boolean wasCompleted = "已完成".equals(matter.getStatus());
        LocalDateTime originalCompletedAt = matter.getCompletedAt();
        NormalizedMatter normalized = validate(request);
        List<Long> participantIds = normalizeUpdateParticipantIds(matter.getId(), request);
        if (request.getParticipantIds() != null) {
            validateParticipantIds(participantIds, request.getOwnerId());
        }
        apply(matter, request, normalized);
        if ("已完成".equals(normalized.status()) && wasCompleted) {
            matter.setCompletedAt(originalCompletedAt == null ? LocalDateTime.now() : originalCompletedAt);
        }
        matter.setUpdatedAt(LocalDateTime.now());
        matterMapper.updateById(matter);
        syncParticipants(matter.getId(), participantIds);
        if ("已完成".equals(matter.getStatus()) && !wasCompleted) {
            emailActionLinkService.markClosed("KEY_MATTER", matter.getId());
        }
        return matter;
    }

    @Transactional
    public void delete(Long id, String reason, Long userId, String username) {
        BuKeyMatter matter = findMatterForUpdate(id);
        accessService.requireDelete(matter, userId, username);
        String trimmedReason = trimToNull(reason);
        if (trimmedReason != null && trimmedReason.length() > 500) {
            trimmedReason = trimmedReason.substring(0, 500);
        }
        LocalDateTime now = LocalDateTime.now();
        matter.setDeletedAt(now);
        matter.setDeletedBy(userId);
        matter.setDeleteReason(trimmedReason);
        matter.setUpdatedAt(now);
        matterMapper.updateById(matter);
    }

    public List<DeletedMatterView> listDeleted() {
        List<BuKeyMatter> deleted = matterMapper.selectList(
                new LambdaQueryWrapper<BuKeyMatter>()
                        .isNotNull(BuKeyMatter::getDeletedAt)
                        .orderByDesc(BuKeyMatter::getDeletedAt)
                        .last("LIMIT 100"));
        if (deleted == null || deleted.isEmpty()) {
            return List.of();
        }
        Map<Long, User> usersById = loadUsers(deleted);
        Map<Long, Project> projectsById = loadProjects(deleted);
        List<Long> matterIds = deleted.stream().map(BuKeyMatter::getId).toList();
        List<BuKeyMatterWeeklyUpdate> updates = weeklyUpdateMapper.selectList(
                new LambdaQueryWrapper<BuKeyMatterWeeklyUpdate>()
                        .in(BuKeyMatterWeeklyUpdate::getKeyMatterId, matterIds));
        Map<Long, Long> updateCountByMatter = updates == null ? Map.of() : updates.stream()
                .collect(Collectors.groupingBy(BuKeyMatterWeeklyUpdate::getKeyMatterId, Collectors.counting()));
        List<DeletedMatterView> result = new ArrayList<>();
        for (BuKeyMatter matter : deleted) {
            String projectName = resolveProjectDisplayName(matter.getProjectId(), projectsById);
            result.add(new DeletedMatterView(
                    matter.getId(),
                    matter.getTitle(),
                    projectName,
                    displayUserName(usersById.get(matter.getOwnerId())),
                    matter.getCreatedBy(),
                    displayUserName(usersById.get(matter.getCreatedBy())),
                    matter.getDeletedBy(),
                    displayUserName(usersById.get(matter.getDeletedBy())),
                    matter.getDeletedAt(),
                    matter.getDeleteReason(),
                    matter.getPriority(),
                    matter.getStatus(),
                    matter.getProgress(),
                    matter.getPlannedCompletionDate(),
                    updateCountByMatter.getOrDefault(matter.getId(), 0L).intValue()));
        }
        return result;
    }

    @Transactional
    public BuKeyMatterWeeklyUpdate upsertWeeklyUpdate(Long matterId, LocalDate weekStartDate,
                                                       BuKeyMatterWeeklyUpdateRequest request,
                                                       Long userId, String username) {
        validateWeekStart(weekStartDate);
        BuKeyMatter matter = findMatterForUpdate(matterId);
        accessService.requireFeedback(matter, userId, username);
        List<BuKeyMatterWeeklyUpdate> existingUpdates = weeklyUpdateMapper.selectList(
                new LambdaQueryWrapper<BuKeyMatterWeeklyUpdate>()
                        .eq(BuKeyMatterWeeklyUpdate::getKeyMatterId, matterId)
                        .orderByDesc(BuKeyMatterWeeklyUpdate::getWeekStartDate));
        BuKeyMatterWeeklyUpdate update = existingUpdates.stream()
                .filter(item -> weekStartDate.equals(item.getWeekStartDate()))
                .findFirst()
                .orElse(null);
        boolean creating = update == null;
        if (creating && "已完成".equals(matter.getStatus())) {
            throw new RuntimeException("已完成事项无需新增周进展");
        }
        // 状态/进度是可选提交：缺失时回退到该周已有记录或事项当前值，
        // 避免前端清空数字框、或从「已完成」切回其它状态时必然 400。
        String fallbackStatus = update != null && StringUtils.hasText(update.getStatus())
                ? update.getStatus()
                : (StringUtils.hasText(matter.getStatus()) ? matter.getStatus() : "推进中");
        Integer fallbackProgress = update != null && update.getProgress() != null
                ? update.getProgress()
                : (matter.getProgress() != null ? matter.getProgress() : 0);
        NormalizedWeeklyUpdate normalized = validate(request, fallbackStatus, fallbackProgress);
        if (creating) {
            update = new BuKeyMatterWeeklyUpdate();
        }
        LocalDateTime now = LocalDateTime.now();
        update.setKeyMatterId(matterId);
        update.setWeekStartDate(weekStartDate);
        update.setStatus(normalized.status());
        update.setProgress(normalized.progress());
        update.setProgressSummary(request.getProgressSummary().trim());
        update.setIssues(trimToNull(request.getIssues()));
        update.setNextWeekPlan(trimToNull(request.getNextWeekPlan()));
        update.setSupportNeeded(trimToNull(request.getSupportNeeded()));
        update.setUpdatedAt(now);
        if (creating) {
            update.setCreatedBy(userId);
            update.setCreatedAt(now);
            weeklyUpdateMapper.insert(update);
        } else {
            weeklyUpdateMapper.updateById(update);
        }

        if (!"已完成".equals(matter.getStatus())) {
            LocalDate latestWeek = existingUpdates.stream()
                    .map(BuKeyMatterWeeklyUpdate::getWeekStartDate)
                    .filter(date -> date != null)
                    .max(LocalDate::compareTo)
                    .orElse(null);
            if (latestWeek == null || !weekStartDate.isBefore(latestWeek)) {
                synchronizeMatter(matter, normalized.status(), normalized.progress(), now);
                matterMapper.updateById(matter);
            }
        }
        syncWeeklyMentions(matter, update, userId, username);
        return update;
    }

    private void syncWeeklyMentions(BuKeyMatter matter, BuKeyMatterWeeklyUpdate update,
                                    Long userId, String username) {
        if (update.getId() == null) {
            return;
        }
        User actor = userId == null ? null : userMapper.selectById(userId);
        String actorName = actor != null && StringUtils.hasText(actor.getRealName())
                ? actor.getRealName()
                : username;
        userTodoService.syncMentions(
                UserTodoService.SOURCE_KEY_MATTER_WEEKLY,
                update.getId(),
                userId,
                actorName,
                matter.getTitle(),
                "/key-matters?matterId=" + matter.getId(),
                update.getWeekStartDate(),
                Stream.of(
                        update.getProgressSummary(),
                        update.getIssues(),
                        update.getSupportNeeded(),
                        update.getNextWeekPlan())
                        .filter(StringUtils::hasText)
                        .toList());
    }

    @Transactional
    public void deleteWeeklyUpdate(Long matterId, LocalDate weekStartDate,
                                   Long userId, String username) {
        validateWeekStart(weekStartDate);
        BuKeyMatter matter = findMatterForUpdate(matterId);
        accessService.requireFeedback(matter, userId, username);
        weeklyUpdateMapper.delete(new LambdaQueryWrapper<BuKeyMatterWeeklyUpdate>()
                .eq(BuKeyMatterWeeklyUpdate::getKeyMatterId, matterId)
                .eq(BuKeyMatterWeeklyUpdate::getWeekStartDate, weekStartDate));
    }

    public List<BuKeyMatterView> meeting(LocalDate weekStartDate) {
        validateWeekStart(weekStartDate);
        LocalDate weekEndDate = weekStartDate.plusDays(6);
        List<BuKeyMatter> included = matterMapper.selectList(
                        new LambdaQueryWrapper<BuKeyMatter>().isNull(BuKeyMatter::getDeletedAt)).stream()
                .filter(matter -> !"已完成".equals(matter.getStatus())
                        || completedDuring(matter, weekStartDate, weekEndDate))
                .toList();
        List<BuKeyMatterView> views = new ArrayList<>(buildViews(included, weekStartDate));
        views.sort(Comparator
                .comparingInt((BuKeyMatterView matter) -> priorityRank(matter.getPriority()))
                .thenComparingInt(matter -> riskRank(matter.getStatus()))
                .thenComparingInt(matter -> "已完成".equals(matter.getStatus()) ? 1 : 0)
                .thenComparing(BuKeyMatterView::getSortOrder,
                        Comparator.nullsLast(Integer::compareTo))
                .thenComparing(BuKeyMatterView::getPlannedCompletionDate,
                        Comparator.nullsLast(LocalDate::compareTo))
                .thenComparing(BuKeyMatterView::getId));
        return views;
    }

    private NormalizedMatter validate(BuKeyMatterRequest request) {
        if (request == null) {
            throw new RuntimeException("事项信息不能为空");
        }
        if (!StringUtils.hasText(request.getTitle())) {
            throw new RuntimeException("事项标题不能为空");
        }
        if (request.getTitle().trim().length() > 200) {
            throw new RuntimeException("事项标题不能超过200字");
        }
        if (request.getStartDate() == null || request.getPlannedCompletionDate() == null) {
            throw new RuntimeException("开始日期和计划完成日期不能为空");
        }
        if (request.getPlannedCompletionDate().isBefore(request.getStartDate())) {
            throw new RuntimeException("计划完成日期不能早于开始日期");
        }
        User owner = request.getOwnerId() == null ? null : userMapper.selectById(request.getOwnerId());
        if (owner == null || !Integer.valueOf(1).equals(owner.getStatus())) {
            throw new RuntimeException("负责人不存在或已停用");
        }
        if (request.getProjectId() != null) {
            Project project = projectMapper.selectById(request.getProjectId());
            if (project == null) {
                throw new RuntimeException("关联项目不存在");
            }
        }
        String priority = StringUtils.hasText(request.getPriority()) ? request.getPriority() : "P1";
        String status = StringUtils.hasText(request.getStatus()) ? request.getStatus() : "未开始";
        int progress = request.getProgress() == null ? 0 : request.getProgress();
        if (!PRIORITIES.contains(priority)) {
            throw new RuntimeException("不支持的优先级");
        }
        if (!STATUSES.contains(status)) {
            throw new RuntimeException("不支持的事项状态");
        }
        if (progress < 0 || progress > 100) {
            throw new RuntimeException("事项进度必须在0到100之间");
        }
        if ("已完成".equals(status)) {
            progress = 100;
        } else if (progress == 100) {
            throw new RuntimeException("进度达到100%时状态必须为已完成");
        }
        return new NormalizedMatter(priority, status, progress);
    }

    private NormalizedWeeklyUpdate validate(BuKeyMatterWeeklyUpdateRequest request,
                                            String fallbackStatus, Integer fallbackProgress) {
        if (request == null || !StringUtils.hasText(request.getProgressSummary())) {
            throw new RuntimeException("本周进展不能为空");
        }
        String status = StringUtils.hasText(request.getStatus())
                ? request.getStatus().trim() : fallbackStatus;
        if (!STATUSES.contains(status)) {
            throw new RuntimeException("不支持的事项状态");
        }
        int progress = request.getProgress() != null
                ? request.getProgress()
                : (fallbackProgress != null ? fallbackProgress : 0);
        if (progress < 0 || progress > 100) {
            throw new RuntimeException("事项进度必须在0到100之间");
        }
        if ("已完成".equals(status)) {
            progress = 100;
        } else if (progress == 100) {
            // 状态不是「已完成」时把 100% 收敛为 99%：前端从已完成切回其它状态时
            // 进度可能还停在 100，后端不应因此整单 400（与前端联动规则一致）。
            progress = 99;
        }
        return new NormalizedWeeklyUpdate(status, progress);
    }

    private void apply(BuKeyMatter matter, BuKeyMatterRequest request, NormalizedMatter normalized) {
        matter.setTitle(request.getTitle().trim());
        matter.setDescription(StringUtils.hasText(request.getDescription())
                ? request.getDescription().trim() : null);
        matter.setProjectId(request.getProjectId());
        matter.setOwnerId(request.getOwnerId());
        matter.setPriority(normalized.priority());
        matter.setStatus(normalized.status());
        matter.setProgress(normalized.progress());
        matter.setStartDate(request.getStartDate());
        matter.setPlannedCompletionDate(request.getPlannedCompletionDate());
        matter.setSortOrder(request.getSortOrder() == null ? 0 : request.getSortOrder());
        matter.setCompletedAt("已完成".equals(normalized.status()) ? LocalDateTime.now() : null);
    }

    private BuKeyMatter findMatter(Long id) {
        BuKeyMatter matter = id == null ? null : matterMapper.selectById(id);
        if (matter == null || matter.getDeletedAt() != null) {
            throw new ResourceNotFoundException("大事儿不存在");
        }
        return matter;
    }

    private BuKeyMatter findMatterForUpdate(Long id) {
        BuKeyMatter matter = id == null ? null : matterMapper.selectByIdForUpdate(id);
        if (matter == null || matter.getDeletedAt() != null) {
            throw new ResourceNotFoundException("大事儿不存在");
        }
        return matter;
    }

    private List<BuKeyMatterView> buildViews(List<BuKeyMatter> matters, LocalDate selectedWeek) {
        if (matters == null || matters.isEmpty()) {
            return List.of();
        }
        List<Long> matterIds = matters.stream().map(BuKeyMatter::getId).toList();
        List<BuKeyMatterWeeklyUpdate> updates = weeklyUpdateMapper.selectList(
                new LambdaQueryWrapper<BuKeyMatterWeeklyUpdate>()
                        .in(BuKeyMatterWeeklyUpdate::getKeyMatterId, matterIds)
                        .orderByDesc(BuKeyMatterWeeklyUpdate::getWeekStartDate));
        if (updates == null) {
            updates = List.of();
        }
        Map<Long, List<BuKeyMatterWeeklyUpdate>> updatesByMatter = updates.stream()
                .collect(Collectors.groupingBy(BuKeyMatterWeeklyUpdate::getKeyMatterId));
        Map<Long, User> owners = loadUsers(matters);
        Map<Long, Project> projects = loadProjects(matters);
        List<BuKeyMatterParticipant> participantRelations = participantMapper.selectList(
                new LambdaQueryWrapper<BuKeyMatterParticipant>()
                        .in(BuKeyMatterParticipant::getKeyMatterId, matterIds)
                        .orderByAsc(BuKeyMatterParticipant::getId));
        if (participantRelations == null) {
            participantRelations = List.of();
        }
        Map<Long, List<BuKeyMatterParticipant>> participantsByMatter = participantRelations.stream()
                .collect(Collectors.groupingBy(BuKeyMatterParticipant::getKeyMatterId));
        Map<Long, User> participantUsers = loadParticipantUsers(participantRelations);
        LocalDate today = LocalDate.now(SHANGHAI_ZONE);
        List<BuKeyMatterView> views = new ArrayList<>();
        for (BuKeyMatter matter : matters) {
            BuKeyMatterView view = toView(matter);
            view.setParticipants(toParticipantViews(matter.getId(), participantsByMatter, participantUsers));
            User owner = owners.get(matter.getOwnerId());
            if (owner != null) {
                view.setOwnerName(owner.getRealName());
            }
            User creator = owners.get(matter.getCreatedBy());
            if (creator != null) {
                view.setCreatedByName(displayUserName(creator));
            }
            if (matter.getProjectId() != null) {
                Project project = projects.get(matter.getProjectId());
                if (project != null) {
                    Project rootProject = project;
                    while (rootProject.getParentId() != null && projects.containsKey(rootProject.getParentId())) {
                        rootProject = projects.get(rootProject.getParentId());
                    }
                    view.setProjectRootId(rootProject.getId());
                    view.setProjectRootName(rootProject.getName());
                    view.setProjectName(rootProject.getId().equals(project.getId())
                            ? rootProject.getName()
                            : rootProject.getName() + "-" + project.getName());
                }
            }
            List<BuKeyMatterWeeklyUpdateView> weeklyViews = updatesByMatter
                    .getOrDefault(matter.getId(), List.of()).stream()
                    .sorted(Comparator.comparing(BuKeyMatterWeeklyUpdate::getWeekStartDate).reversed())
                    .map(this::toWeeklyView)
                    .toList();
            view.setWeeklyUpdates(new ArrayList<>(weeklyViews));
            view.setLatestUpdate(weeklyViews.isEmpty() ? null : weeklyViews.get(0));
            BuKeyMatterWeeklyUpdateView currentWeekUpdate = weeklyViews.stream()
                    .filter(update -> selectedWeek.equals(update.getWeekStartDate()))
                    .findFirst()
                    .orElse(null);
            view.setCurrentWeekUpdate(currentWeekUpdate);
            view.setCurrentWeekUpdated(currentWeekUpdate != null);
            view.setOverdue(!isExcludedReminderStatus(matter.getStatus())
                    && matter.getPlannedCompletionDate() != null
                    && matter.getPlannedCompletionDate().isBefore(today));
            views.add(view);
        }
        return views;
    }

    private Map<Long, User> loadUsers(List<BuKeyMatter> matters) {
        List<Long> userIds = matters.stream()
                .flatMap(m -> Stream.of(m.getOwnerId(), m.getCreatedBy(), m.getDeletedBy()))
                .filter(java.util.Objects::nonNull)
                .distinct()
                .toList();
        if (userIds.isEmpty()) {
            return Map.of();
        }
        List<User> users = userMapper.selectBatchIds(userIds);
        if (users == null) {
            return Map.of();
        }
        return users.stream().collect(Collectors.toMap(User::getId, user -> user, (a, b) -> a));
    }

    private String displayUserName(User user) {
        if (user == null) {
            return null;
        }
        return StringUtils.hasText(user.getRealName()) ? user.getRealName() : user.getUsername();
    }

    private Map<Long, Project> loadProjects(List<BuKeyMatter> matters) {
        List<Long> projectIds = matters.stream()
                .map(BuKeyMatter::getProjectId)
                .filter(java.util.Objects::nonNull)
                .distinct()
                .toList();
        if (projectIds.isEmpty()) {
            return Map.of();
        }
        Map<Long, Project> result = new java.util.HashMap<>();
        List<Long> pending = new ArrayList<>(projectIds);
        while (!pending.isEmpty()) {
            List<Project> loaded = projectMapper.selectBatchIds(pending);
            if (loaded == null || loaded.isEmpty()) break;
            pending = loaded.stream()
                    .map(Project::getParentId)
                    .filter(java.util.Objects::nonNull)
                    .filter(parentId -> !result.containsKey(parentId))
                    .distinct()
                    .toList();
            loaded.forEach(project -> result.put(project.getId(), project));
        }
        return result;
    }

    private Map<Long, User> loadParticipantUsers(List<BuKeyMatterParticipant> relations) {
        List<Long> userIds = relations.stream()
                .map(BuKeyMatterParticipant::getUserId)
                .filter(Objects::nonNull)
                .distinct()
                .toList();
        if (userIds.isEmpty()) {
            return Map.of();
        }
        List<User> users = userMapper.selectBatchIds(userIds);
        if (users == null) {
            return Map.of();
        }
        return users.stream().collect(Collectors.toMap(User::getId, user -> user));
    }

    private List<BuKeyMatterParticipantView> toParticipantViews(
            Long matterId,
            Map<Long, List<BuKeyMatterParticipant>> participantsByMatter,
            Map<Long, User> participantUsers) {
        List<BuKeyMatterParticipantView> views = new ArrayList<>();
        for (BuKeyMatterParticipant relation : participantsByMatter.getOrDefault(matterId, List.of())) {
            User user = participantUsers.get(relation.getUserId());
            if (user == null) {
                continue;
            }
            BuKeyMatterParticipantView view = new BuKeyMatterParticipantView();
            view.setUserId(user.getId());
            view.setUsername(user.getUsername());
            view.setRealName(user.getRealName());
            views.add(view);
        }
        return views;
    }

    private List<Long> normalizeParticipantIds(BuKeyMatterRequest request) {
        LinkedHashSet<Long> ids = new LinkedHashSet<>();
        if (request.getParticipantIds() != null) {
            request.getParticipantIds().stream()
                    .filter(Objects::nonNull)
                    .forEach(ids::add);
        }
        ids.add(request.getOwnerId());
        return List.copyOf(ids);
    }

    private List<Long> normalizeUpdateParticipantIds(Long matterId, BuKeyMatterRequest request) {
        if (request.getParticipantIds() != null) {
            return normalizeParticipantIds(request);
        }
        LinkedHashSet<Long> ids = new LinkedHashSet<>();
        List<BuKeyMatterParticipant> existingRelations = participantMapper.selectList(
                new LambdaQueryWrapper<BuKeyMatterParticipant>()
                        .eq(BuKeyMatterParticipant::getKeyMatterId, matterId));
        if (existingRelations != null) {
            existingRelations.stream()
                    .map(BuKeyMatterParticipant::getUserId)
                    .filter(Objects::nonNull)
                    .forEach(ids::add);
        }
        ids.add(request.getOwnerId());
        return List.copyOf(ids);
    }

    private void validateParticipantIds(List<Long> participantIds, Long ownerId) {
        List<Long> nonOwnerIds = participantIds.stream()
                .filter(id -> !id.equals(ownerId))
                .distinct()
                .toList();
        if (nonOwnerIds.isEmpty()) {
            return;
        }
        List<User> users = userMapper.selectBatchIds(nonOwnerIds);
        if (users == null) {
            users = List.of();
        }
        Set<Long> activeIds = users.stream()
                .filter(user -> Integer.valueOf(1).equals(user.getStatus()))
                .map(User::getId)
                .collect(Collectors.toSet());
        for (Long id : nonOwnerIds) {
            if (!activeIds.contains(id)) {
                throw new RuntimeException("参与人不存在或已停用");
            }
        }
    }

    private void syncParticipants(Long matterId, List<Long> participantIds) {
        participantMapper.delete(new LambdaQueryWrapper<BuKeyMatterParticipant>()
                .eq(BuKeyMatterParticipant::getKeyMatterId, matterId));
        for (Long userId : participantIds) {
            BuKeyMatterParticipant participant = new BuKeyMatterParticipant();
            participant.setKeyMatterId(matterId);
            participant.setUserId(userId);
            participantMapper.insert(participant);
        }
    }

    private BuKeyMatterView toView(BuKeyMatter matter) {
        BuKeyMatterView view = new BuKeyMatterView();
        view.setId(matter.getId());
        view.setTitle(matter.getTitle());
        view.setDescription(matter.getDescription());
        view.setProjectId(matter.getProjectId());
        view.setOwnerId(matter.getOwnerId());
        view.setPriority(matter.getPriority());
        view.setStatus(matter.getStatus());
        view.setProgress(matter.getProgress());
        view.setStartDate(matter.getStartDate());
        view.setPlannedCompletionDate(matter.getPlannedCompletionDate());
        view.setCompletedAt(matter.getCompletedAt());
        view.setSortOrder(matter.getSortOrder());
        view.setCreatedBy(matter.getCreatedBy());
        view.setCreatedAt(matter.getCreatedAt());
        view.setUpdatedAt(matter.getUpdatedAt());
        return view;
    }

    private BuKeyMatterWeeklyUpdateView toWeeklyView(BuKeyMatterWeeklyUpdate update) {
        BuKeyMatterWeeklyUpdateView view = new BuKeyMatterWeeklyUpdateView();
        view.setId(update.getId());
        view.setWeekStartDate(update.getWeekStartDate());
        view.setStatus(update.getStatus());
        view.setProgress(update.getProgress());
        view.setProgressSummary(update.getProgressSummary());
        view.setIssues(update.getIssues());
        view.setNextWeekPlan(update.getNextWeekPlan());
        view.setSupportNeeded(update.getSupportNeeded());
        view.setCreatedBy(update.getCreatedBy());
        view.setCreatedAt(update.getCreatedAt());
        view.setUpdatedAt(update.getUpdatedAt());
        return view;
    }

    private void synchronizeMatter(BuKeyMatter matter, String status, int progress, LocalDateTime now) {
        boolean alreadyCompleted = "已完成".equals(matter.getStatus());
        matter.setStatus(status);
        matter.setProgress(progress);
        if ("已完成".equals(status)) {
            if (!alreadyCompleted || matter.getCompletedAt() == null) {
                matter.setCompletedAt(now);
            }
        } else {
            matter.setCompletedAt(null);
        }
        matter.setUpdatedAt(now);
    }

    private void validateWeekStart(LocalDate weekStartDate) {
        if (weekStartDate == null || weekStartDate.getDayOfWeek() != DayOfWeek.MONDAY) {
            throw new RuntimeException("周进展日期必须为周一");
        }
    }

    private boolean completedDuring(BuKeyMatter matter, LocalDate start, LocalDate end) {
        if (matter.getCompletedAt() == null) {
            return false;
        }
        LocalDate completedDate = matter.getCompletedAt().toLocalDate();
        return !completedDate.isBefore(start) && !completedDate.isAfter(end);
    }

    private String resolveProjectDisplayName(Long projectId, Map<Long, Project> projectsById) {
        if (projectId == null || projectsById == null) {
            return null;
        }
        Project project = projectsById.get(projectId);
        if (project == null) {
            return null;
        }
        Project root = project;
        Set<Long> visited = new HashSet<>();
        while (root.getParentId() != null
                && projectsById.containsKey(root.getParentId())
                && visited.add(root.getId())) {
            root = projectsById.get(root.getParentId());
        }
        return root.getId().equals(project.getId())
                ? root.getName()
                : root.getName() + "-" + project.getName();
    }

    private int priorityRank(String priority) {
        if (priority == null) {
            return 3;
        }
        return switch (priority) {
            case "P0" -> 0;
            case "P1" -> 1;
            case "P2" -> 2;
            default -> 3;
        };
    }

    private int riskRank(String status) {
        return switch (status) {
            case "已阻塞" -> 0;
            case "有风险" -> 1;
            default -> 2;
        };
    }

    private String trimToNull(String value) {
        return StringUtils.hasText(value) ? value.trim() : null;
    }

    private LocalDate currentWeekStart() {
        return LocalDate.now().with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY));
    }

    private record NormalizedMatter(String priority, String status, int progress) {
    }

    private record NormalizedWeeklyUpdate(String status, int progress) {
    }
}

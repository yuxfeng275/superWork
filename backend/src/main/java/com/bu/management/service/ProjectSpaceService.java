package com.bu.management.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.bu.management.constant.PositionRoles;
import com.bu.management.entity.AiArtifact;
import com.bu.management.entity.AiFile;
import com.bu.management.entity.AiRun;
import com.bu.management.entity.Project;
import com.bu.management.entity.ProjectFact;
import com.bu.management.entity.ProjectMember;
import com.bu.management.entity.SysRole;
import com.bu.management.entity.User;
import com.bu.management.mapper.AiArtifactMapper;
import com.bu.management.mapper.ProjectFactMapper;
import com.bu.management.mapper.ProjectMapper;
import com.bu.management.mapper.ProjectMemberMapper;
import com.bu.management.mapper.ProjectSpaceMapper;
import com.bu.management.mapper.UserMapper;
import com.bu.management.orchestration.ProjectContextPackager;
import com.bu.management.vo.ProjectMemberVO;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

/**
 * 独立「项目空间（团队统一上下文）」服务。
 *
 * <p>零新表设计，聚合现有 project / project_fact / ai_file / project_git_repo / ai_run / ai_artifact，
 * 严格遵循 {@link ProjectFactAccessGuard}、{@link ProjectFactPolicy} 与 {@link ProjectContextPackager}
 * 的统一权限与隐私脱敏口径。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ProjectSpaceService {

    private static final int DEFAULT_PAGE = 1;
    private static final int DEFAULT_PAGE_SIZE = 20;
    private static final int MAX_PAGE_SIZE = 100;
    private static final int FACT_SCAN_BATCH_SIZE = 200;
    private static final int FACT_SCAN_MAX_BATCHES = 20;
    private static final int OVERVIEW_LATEST_SCAN_LIMIT = 100;
    private static final int PREVIEW_BODY_CHARS = 240;
    private static final int MANUAL_SYNC_LOOKBACK_DAYS = 7;
    private static final Duration MANUAL_SYNC_COOLDOWN = Duration.ofSeconds(30);

    private static final Set<String> ALLOWED_VISIBILITIES = Set.of(
            ProjectFactService.VISIBILITY_PROJECT,
            ProjectFactService.VISIBILITY_OWNER,
            ProjectFactService.VISIBILITY_COMPANY
    );

    private final ProjectMapper projectMapper;
    private final ProjectMemberMapper projectMemberMapper;
    private final ProjectFactMapper factMapper;
    private final AiArtifactMapper artifactMapper;
    private final UserMapper userMapper;
    private final ProjectSpaceMapper spaceMapper;
    private final ProjectFactAccessGuard accessGuard;
    private final ProjectFactPolicy factPolicy;
    private final ProjectFactService factService;
    private final AiFileService fileService;
    private final FactSummaryService factSummaryService;
    private final ProjectMemberService projectMemberService;
    private final AiRunAccessService runAccessService;
    private final SysRoleService sysRoleService;

    /** 单项目手动同步防重入锁与短冷却记录。 */
    private final ConcurrentHashMap<Long, Boolean> syncingProjects = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Long, Instant> lastSyncAt = new ConcurrentHashMap<>();

    /** 权限拒绝异常（Controller 映射为 HTTP 403）。 */
    public static class SpaceForbiddenException extends RuntimeException {
        public SpaceForbiddenException(String message) {
            super(message);
        }
    }

    /** 资源不存在或跨项目异常（Controller 映射为 HTTP 404）。 */
    public static class SpaceNotFoundException extends RuntimeException {
        public SpaceNotFoundException(String message) {
            super(message);
        }
    }

    /** 并发重入或冷却限流异常（Controller 映射为 HTTP 429）。 */
    public static class SpaceRateLimitException extends RuntimeException {
        public SpaceRateLimitException(String message) {
            super(message);
        }
    }

    /** 项目空间列表项。 */
    public record ProjectSpaceItemVO(
            Long id,
            String name,
            String code,
            Integer status,
            Long managerId,
            String managerName,
            String description,
            boolean canRead,
            boolean canWrite,
            boolean isProjectManager,
            boolean canManageRepos,
            long factCount,
            long factCount7d,
            long fileCount,
            long repoCount,
            long artifactInReviewCount,
            long activeRunCount) {
    }

    /** 事实分页返回。 */
    public record FactPageVO(
            List<ProjectFact> list,
            long total,
            int page,
            int pageSize) {
    }

    /** 上下文脱敏预览中的单条共享事实。 */
    public record ContextPreviewFactVO(
            Long id,
            String sourceType,
            String title,
            String bodyPreview,
            LocalDateTime occurredAt,
            LocalDateTime createdAt) {
    }

    /** 上下文脱敏预览中的单份共享文件。 */
    public record ContextPreviewFileVO(
            Long id,
            String fileName,
            Long fileSize,
            String mimeType,
            LocalDateTime createdAt) {
    }

    /** AI 可见上下文脱敏预览结果。 */
    public record ContextPreviewVO(
            int maxChars,
            int usedChars,
            List<ContextPreviewFactVO> includedFacts,
            List<ContextPreviewFileVO> includedFiles,
            long blockedFactCount,
            long blockedFileCount,
            String summary) {
    }

    /** 手动增量同步回执。 */
    public record SyncResultVO(
            Long projectId,
            int changedCount,
            LocalDateTime syncedAt) {
    }

    /** 空间总览数据。 */
    public record SpaceOverviewVO(
            ProjectSpaceItemVO project,
            List<ProjectMemberVO> members,
            FactSummaryService.FactsSummary summary,
            List<AiRun> recentRuns,
            List<AiArtifact> pendingArtifacts,
            List<ProjectFact> latestFacts) {
    }

    /**
     * 列出当前用户有读权限的项目空间及聚合统计（聚合查询零 N+1）。
     */
    public List<ProjectSpaceItemVO> listProjects(Long userId) {
        if (userId == null) {
            return List.of();
        }
        boolean isAdmin = hasAdminRole(userId);
        boolean hasProjectManage = hasPermission(userId, ProjectFactAccessGuard.PERMISSION_PROJECT_MANAGE);
        // 与 ProjectGitRepoController 的 @RequirePermission({"project:manage"}) 保持严格一致
        boolean canManageRepos = hasProjectManage;

        Set<Long> memberProjectIds = new HashSet<>();
        if (!isAdmin && !hasProjectManage) {
            List<ProjectMember> memberships = projectMemberMapper.selectList(
                    new LambdaQueryWrapper<ProjectMember>().eq(ProjectMember::getUserId, userId));
            if (memberships != null) {
                for (ProjectMember m : memberships) {
                    if (m.getProjectId() != null) {
                        memberProjectIds.add(m.getProjectId());
                    }
                }
            }
        }

        List<Project> allProjects = projectMapper.selectList(new LambdaQueryWrapper<Project>()
                .orderByDesc(Project::getStatus)
                .orderByAsc(Project::getId));
        if (allProjects == null || allProjects.isEmpty()) {
            return List.of();
        }

        List<Project> readable = new ArrayList<>();
        for (Project p : allProjects) {
            if (p == null || p.getId() == null) {
                continue;
            }
            boolean allowed = isAdmin
                    || hasProjectManage
                    || userId.equals(p.getManagerId())
                    || memberProjectIds.contains(p.getId());
            if (allowed) {
                readable.add(p);
            }
        }
        if (readable.isEmpty()) {
            return List.of();
        }

        List<Long> projectIds = readable.stream().map(Project::getId).toList();
        Map<Long, String> managerNames = loadUserNames(readable.stream()
                .map(Project::getManagerId)
                .filter(Objects::nonNull)
                .collect(Collectors.toSet()));

        LocalDateTime sevenDaysAgo = LocalDateTime.now().minusDays(7);
        Map<Long, Long> factCounts = toCountMap(spaceMapper.countVisibleFactsByProject(projectIds, userId, null));
        Map<Long, Long> factCounts7d = toCountMap(spaceMapper.countVisibleFactsByProject(projectIds, userId, sevenDaysAgo));
        Map<Long, Long> fileCounts = toCountMap(spaceMapper.countShareableFilesByProject(projectIds));
        Map<Long, Long> repoCounts = toCountMap(spaceMapper.countEnabledReposByProject(projectIds));
        Map<Long, Long> artifactCounts = toCountMap(spaceMapper.countArtifactsInReviewByProject(projectIds));
        Map<Long, Long> activeRunCounts = toCountMap(spaceMapper.countActiveRunsByProject(projectIds));

        List<ProjectSpaceItemVO> result = new ArrayList<>(readable.size());
        for (Project p : readable) {
            Long pid = p.getId();
            boolean isManager = isAdmin || userId.equals(p.getManagerId());
            boolean canWrite = accessGuard.canWrite(userId, pid);
            result.add(new ProjectSpaceItemVO(
                    pid,
                    p.getName(),
                    p.getCode(),
                    p.getStatus(),
                    p.getManagerId(),
                    p.getManagerId() == null ? null : managerNames.get(p.getManagerId()),
                    p.getFullPath(),
                    true,
                    canWrite,
                    isManager,
                    canManageRepos,
                    factCounts.getOrDefault(pid, 0L),
                    factCounts7d.getOrDefault(pid, 0L),
                    fileCounts.getOrDefault(pid, 0L),
                    repoCounts.getOrDefault(pid, 0L),
                    artifactCounts.getOrDefault(pid, 0L),
                    activeRunCounts.getOrDefault(pid, 0L)
            ));
        }
        return result;
    }

    /**
     * 全来源事实检索与分页：转义 LIKE 通配符并分批有界扫描，先经 {@link ProjectFactPolicy#visible} 过滤后再算 total 与切片。
     */
    public FactPageVO listFacts(Long userId, Long projectId, String types, String q,
                                String visibility, int page, int pageSize) {
        requireRead(userId, projectId);
        int safePage = page <= 0 ? DEFAULT_PAGE : page;
        int safeSize = pageSize <= 0 ? DEFAULT_PAGE_SIZE : Math.min(pageSize, MAX_PAGE_SIZE);

        String visibilityFilter = null;
        if (StringUtils.hasText(visibility)) {
            visibilityFilter = normalizeVisibility(visibility);
        }

        List<String> typeList = parseTypes(types);
        String escapedPattern = StringUtils.hasText(q) ? "%" + escapeLike(q.trim()) + "%" : null;

        long from = (long) (safePage - 1) * safeSize;
        long to = from + safeSize;
        long total = 0;
        List<ProjectFact> pageItems = new ArrayList<>(safeSize);

        for (int batch = 0; batch < FACT_SCAN_MAX_BATCHES; batch++) {
            int offset = batch * FACT_SCAN_BATCH_SIZE;
            LambdaQueryWrapper<ProjectFact> wrapper = new LambdaQueryWrapper<ProjectFact>()
                    .eq(ProjectFact::getProjectId, projectId)
                    .orderByDesc(ProjectFact::getHappenedAt)
                    .orderByDesc(ProjectFact::getId)
                    .last("limit " + FACT_SCAN_BATCH_SIZE + " offset " + offset);
            if (!typeList.isEmpty()) {
                wrapper.in(ProjectFact::getSourceType, typeList);
            }
            if (escapedPattern != null) {
                wrapper.apply("(title LIKE {0} ESCAPE '!' OR body LIKE {0} ESCAPE '!' OR digest LIKE {0} ESCAPE '!')",
                        escapedPattern);
            }

            List<ProjectFact> raw = factMapper.selectList(wrapper);
            if (raw == null || raw.isEmpty()) {
                break;
            }
            List<ProjectFact> visible = factPolicy.visible(userId, projectId, raw);
            for (ProjectFact fact : visible) {
                if (visibilityFilter != null && !visibilityFilter.equals(effectiveVisibilityOf(fact))) {
                    continue;
                }
                if (total >= from && total < to) {
                    pageItems.add(fact);
                }
                total++;
            }
            if (raw.size() < FACT_SCAN_BATCH_SIZE) {
                break;
            }
        }

        return new FactPageVO(pageItems, total, safePage, safeSize);
    }

    /**
     * 修改单条事实可见性：
     * <ol>
     *   <li>先经 {@link ProjectFactService#findVisibleById} 查可见事实，不可见或跨项目一律 404（消除 IDOR 与存在性侧信道）；</li>
     *   <li>OWNER 相关修改仅允许事实创建者本人（且禁止给 actorId==null 的系统事实设 OWNER）；</li>
     *   <li>PRIVATE_COMPANY 放宽到 PROJECT 仅允许项目管理者；</li>
     *   <li>更新后回读 {@code findVisibleById} 重算真实 {@code effectiveVisibility}（防 FILE_UPLOAD 失真）。</li>
     * </ol>
     */
    @Transactional(rollbackFor = Exception.class)
    public ProjectFact updateFactVisibility(Long userId, Long projectId, Long factId, String visibility) {
        requireWrite(userId, projectId);
        String normalized = normalizeVisibility(visibility);

        ProjectFact fact = factService.findVisibleById(userId, projectId, factId);
        if (fact == null) {
            throw new SpaceNotFoundException("事实不存在或不可见");
        }

        String currentVis = effectiveVisibilityOf(fact);
        String rawVis = StringUtils.hasText(fact.getVisibility())
                ? fact.getVisibility().strip().toUpperCase(Locale.ROOT)
                : ProjectFactService.VISIBILITY_PROJECT;
        boolean isActor = userId != null && userId.equals(fact.getActorId());
        boolean isManager = accessGuard.isProjectManager(userId, projectId);
        if (!isActor && !isManager) {
            throw new SpaceForbiddenException("仅事实创建者或项目管理者可修改可见性");
        }

        if (ProjectFactService.VISIBILITY_OWNER.equals(currentVis)
                || ProjectFactService.VISIBILITY_OWNER.equals(rawVis)
                || ProjectFactService.VISIBILITY_OWNER.equals(normalized)) {
            if (!isActor) {
                throw new SpaceForbiddenException("仅事实创建者本人可将事实设为或修改仅自己可见");
            }
        }

        if ((ProjectFactService.VISIBILITY_COMPANY.equals(currentVis)
                || ProjectFactService.VISIBILITY_COMPANY.equals(rawVis))
                && ProjectFactService.VISIBILITY_PROJECT.equals(normalized)
                && !isManager) {
            throw new SpaceForbiddenException("将公司内部事实放宽为项目共享需要项目管理者权限");
        }

        fact.setVisibility(normalized);
        fact.setUpdatedAt(LocalDateTime.now());
        factMapper.updateById(fact);

        log.info("项目空间更新事实可见性: projectId={}, factId={}, userId={}, visibility={}",
                projectId, factId, userId, normalized);
        ProjectFact refreshed = factService.findVisibleById(userId, projectId, factId);
        return refreshed != null ? refreshed : fact;
    }

    /**
     * AI 可见上下文脱敏预览：复用 {@link ProjectContextPackager} 严格 PROJECT-only 口径，
     * 受限事实与文件仅返回脱敏计数，绝对不泄露任何标题与正文。
     */
    public ContextPreviewVO contextPreview(Long userId, Long projectId) {
        requireRead(userId, projectId);
        Project project = projectMapper.selectById(projectId);
        if (project == null) {
            throw new SpaceNotFoundException("项目不存在");
        }

        int maxChars = ProjectContextPackager.MAX_TOTAL_CHARS;
        StringBuilder sb = new StringBuilder();
        sb.append(ProjectContextPackager.PROMPT_INJECTION_GUARD).append("\n\n");
        sb.append("## 项目概览\n");
        sb.append("- 项目 ID：").append(project.getId()).append("\n");
        if (StringUtils.hasText(project.getName())) {
            sb.append("- 项目名称：").append(project.getName().strip()).append("\n");
        }
        if (StringUtils.hasText(project.getFullPath())) {
            sb.append("- 项目路径：").append(project.getFullPath().strip()).append("\n");
        }

        List<ProjectFact> candidateFacts = factService.queryForNightUsable(
                userId, projectId, null, null, ProjectContextPackager.DEFAULT_FACT_LIMIT);
        List<ProjectFact> shareableFacts = candidateFacts == null ? List.of() : candidateFacts.stream()
                .filter(ProjectSpaceService::isProjectShareableFact)
                .toList();

        List<ContextPreviewFactVO> includedFacts = new ArrayList<>();
        sb.append("\n## 项目业务事实（共 ").append(shareableFacts.size()).append(" 条）\n");
        for (ProjectFact fact : shareableFacts) {
            if (fact == null || fact.getId() == null) {
                continue;
            }
            String entry = formatFactForBudget(fact);
            if (sb.length() + entry.length() > maxChars - 1200) {
                break;
            }
            sb.append(entry);
            String previewSource = StringUtils.hasText(fact.getDigest())
                    ? fact.getDigest().strip()
                    : (StringUtils.hasText(fact.getBody()) ? fact.getBody().strip() : "");
            includedFacts.add(new ContextPreviewFactVO(
                    fact.getId(),
                    fact.getSourceType(),
                    fact.getTitle(),
                    truncate(previewSource, PREVIEW_BODY_CHARS),
                    fact.getHappenedAt(),
                    fact.getCreatedAt()
            ));
        }

        List<AiFile> shareableFiles = loadShareableFiles(userId, projectId);
        List<ContextPreviewFileVO> includedFiles = new ArrayList<>();
        if (!shareableFiles.isEmpty() && sb.length() < maxChars - 200) {
            sb.append("\n## 项目空间近期文件（共 ").append(shareableFiles.size()).append(" 份）\n");
            for (AiFile file : shareableFiles) {
                if (file == null || file.getId() == null) {
                    continue;
                }
                String line = formatFileForBudget(file);
                if (sb.length() + line.length() > maxChars) {
                    break;
                }
                sb.append(line);
                includedFiles.add(new ContextPreviewFileVO(
                        file.getId(),
                        file.getFilename(),
                        file.getSizeBytes(),
                        file.getContentType(),
                        file.getCreatedAt()
                ));
            }
        }

        int usedChars = Math.min(sb.length(), maxChars);
        long blockedFacts = safeCount(spaceMapper.countBlockedFacts(projectId));
        long blockedFiles = safeCount(spaceMapper.countBlockedFiles(projectId));

        String summary = String.format(
                "AI 可读取 %d 条共享事实、%d 份共享文件（%d / %d 字符）；已按隐私红线拦截 %d 条受限事实与 %d 份受限文件",
                includedFacts.size(), includedFiles.size(), usedChars, maxChars, blockedFacts, blockedFiles);

        return new ContextPreviewVO(
                maxChars,
                usedChars,
                includedFacts,
                includedFiles,
                blockedFacts,
                blockedFiles,
                summary
        );
    }

    /**
     * 触发单项目严格隔离的增量事实汇入（复用 {@link ProjectFactService#ingestProjectWindow}，
     * 不触碰全局未归属会议，并带单项目防重入锁与 30 秒冷却保护）。
     */
    public SyncResultVO syncProject(Long userId, Long projectId) {
        requireWrite(userId, projectId);
        Project project = projectMapper.selectById(projectId);
        if (project == null) {
            throw new SpaceNotFoundException("项目不存在");
        }
        if (syncingProjects.putIfAbsent(projectId, Boolean.TRUE) != null) {
            throw new SpaceRateLimitException("该项目正在同步中，请稍候再试");
        }
        try {
            Instant nowInstant = Instant.now();
            Instant last = lastSyncAt.get(projectId);
            if (last != null && last.plus(MANUAL_SYNC_COOLDOWN).isAfter(nowInstant)) {
                throw new SpaceRateLimitException("同步过于频繁，请 30 秒后再试");
            }
            LocalDateTime until = LocalDateTime.now();
            LocalDateTime since = until.minusDays(MANUAL_SYNC_LOOKBACK_DAYS);
            int changed = factService.ingestProjectWindow(projectId, since, until);
            lastSyncAt.put(projectId, Instant.now());
            return new SyncResultVO(projectId, changed, until);
        } catch (DuplicateKeyException e) {
            log.warn("项目 {} 手动增量同步与定时任务并发冲突", projectId);
            throw new SpaceRateLimitException("后台同步正在写入该项目事实，请稍后重试");
        } finally {
            syncingProjects.remove(projectId);
        }
    }

    /**
     * 项目空间总览：项目基本信息、成员、事实汇总、近期运行、待评审制品与最新 5 条可见事实。
     */
    public SpaceOverviewVO overview(Long userId, Long projectId) {
        requireRead(userId, projectId);
        Project project = projectMapper.selectById(projectId);
        if (project == null) {
            throw new SpaceNotFoundException("项目不存在");
        }

        boolean isAdmin = hasAdminRole(userId);
        boolean hasProjectManage = hasPermission(userId, ProjectFactAccessGuard.PERMISSION_PROJECT_MANAGE);
        boolean isManager = isAdmin || userId.equals(project.getManagerId());
        boolean canWrite = accessGuard.canWrite(userId, projectId);

        String managerName = null;
        if (project.getManagerId() != null) {
            User manager = userMapper.selectById(project.getManagerId());
            if (manager != null) {
                managerName = StringUtils.hasText(manager.getRealName())
                        ? manager.getRealName() : manager.getUsername();
            }
        }

        List<Long> singleId = List.of(projectId);
        LocalDateTime sevenDaysAgo = LocalDateTime.now().minusDays(7);
        long factCount = toCountMap(spaceMapper.countVisibleFactsByProject(singleId, userId, null))
                .getOrDefault(projectId, 0L);
        long factCount7d = toCountMap(spaceMapper.countVisibleFactsByProject(singleId, userId, sevenDaysAgo))
                .getOrDefault(projectId, 0L);
        long fileCount = toCountMap(spaceMapper.countShareableFilesByProject(singleId))
                .getOrDefault(projectId, 0L);
        long repoCount = toCountMap(spaceMapper.countEnabledReposByProject(singleId))
                .getOrDefault(projectId, 0L);
        long artifactInReviewCount = toCountMap(spaceMapper.countArtifactsInReviewByProject(singleId))
                .getOrDefault(projectId, 0L);
        long activeRunCount = toCountMap(spaceMapper.countActiveRunsByProject(singleId))
                .getOrDefault(projectId, 0L);

        ProjectSpaceItemVO item = new ProjectSpaceItemVO(
                project.getId(),
                project.getName(),
                project.getCode(),
                project.getStatus(),
                project.getManagerId(),
                managerName,
                project.getFullPath(),
                true,
                canWrite,
                isManager,
                hasProjectManage,
                factCount,
                factCount7d,
                fileCount,
                repoCount,
                artifactInReviewCount,
                activeRunCount
        );

        List<ProjectMemberVO> members = projectMemberService.listByProject(projectId);
        FactSummaryService.FactsSummary summary = factSummaryService.summary(userId, projectId);

        List<AiRun> visibleRuns = runAccessService.listVisible(userId, projectId, null, null, null);
        List<AiRun> recentRuns = visibleRuns == null ? List.of()
                : visibleRuns.stream().limit(10).toList();

        List<AiArtifact> pendingArtifacts = artifactMapper.selectList(new LambdaQueryWrapper<AiArtifact>()
                .eq(AiArtifact::getProjectId, projectId)
                .eq(AiArtifact::getStatus, AiArtifactService.STATUS_IN_REVIEW)
                .orderByDesc(AiArtifact::getCreatedAt)
                .last("limit 10"));

        List<ProjectFact> rawLatest = factService.query(projectId, null, null, OVERVIEW_LATEST_SCAN_LIMIT, 0);
        List<ProjectFact> latestFacts = factPolicy.visible(userId, projectId, rawLatest == null ? List.of() : rawLatest)
                .stream().limit(5).toList();

        return new SpaceOverviewVO(
                item,
                members == null ? List.of() : members,
                summary,
                recentRuns,
                pendingArtifacts == null ? List.of() : pendingArtifacts,
                latestFacts
        );
    }

    // ==================== 私有辅助 ====================

    private void requireRead(Long userId, Long projectId) {
        if (!accessGuard.canRead(userId, projectId)) {
            throw new SpaceForbiddenException("无权访问该项目空间");
        }
    }

    private void requireWrite(Long userId, Long projectId) {
        if (!accessGuard.canWrite(userId, projectId)) {
            throw new SpaceForbiddenException("无权修改该项目空间内容");
        }
    }

    private List<AiFile> loadShareableFiles(Long userId, Long projectId) {
        try {
            List<AiFile> files = fileService.listProjectShareable(
                    userId, projectId, ProjectContextPackager.DEFAULT_FILE_LIMIT);
            if (files == null || files.isEmpty()) {
                return List.of();
            }
            return files.stream()
                    .filter(ProjectSpaceService::isProjectShareableFile)
                    .filter(file -> allAssociatedFileFactsShareable(projectId, file))
                    .toList();
        } catch (IllegalArgumentException e) {
            log.debug("预览项目 {} 共享文件跳过: {}", projectId, e.getMessage());
            return List.of();
        }
    }

    private boolean allAssociatedFileFactsShareable(Long projectId, AiFile file) {
        if (file == null || file.getId() == null) {
            return false;
        }
        List<String> refs = new ArrayList<>(2);
        refs.add("file:" + file.getId());
        if (StringUtils.hasText(file.getSha256())) {
            refs.add("file:" + projectId + ":" + file.getSha256().strip());
        }
        List<ProjectFact> linked = factMapper.selectList(Wrappers.<ProjectFact>lambdaQuery()
                .eq(ProjectFact::getProjectId, projectId)
                .eq(ProjectFact::getSourceType, ProjectFactService.SOURCE_FILE_UPLOAD)
                .in(ProjectFact::getSourceRef, refs));
        if (linked == null || linked.isEmpty()) {
            return true;
        }
        return linked.stream().allMatch(ProjectSpaceService::isProjectShareableFact);
    }

    private boolean hasAdminRole(Long userId) {
        List<SysRole> roles = sysRoleService.getRolesByUserId(userId);
        return roles != null && roles.stream()
                .map(SysRole::getCode)
                .anyMatch(PositionRoles::isAdminRole);
    }

    private boolean hasPermission(Long userId, String code) {
        List<String> perms = sysRoleService.getPermissionCodesByUserId(userId);
        return perms != null && perms.contains(code);
    }

    private Map<Long, String> loadUserNames(Set<Long> userIds) {
        if (userIds == null || userIds.isEmpty()) {
            return Collections.emptyMap();
        }
        List<User> users = userMapper.selectBatchIds(userIds);
        if (users == null || users.isEmpty()) {
            return Collections.emptyMap();
        }
        Map<Long, String> map = new HashMap<>(users.size());
        for (User u : users) {
            if (u != null && u.getId() != null) {
                map.put(u.getId(), StringUtils.hasText(u.getRealName()) ? u.getRealName() : u.getUsername());
            }
        }
        return map;
    }

    private static Map<Long, Long> toCountMap(List<ProjectSpaceMapper.ProjectCountRow> rows) {
        if (rows == null || rows.isEmpty()) {
            return Collections.emptyMap();
        }
        Map<Long, Long> map = new HashMap<>(rows.size());
        for (ProjectSpaceMapper.ProjectCountRow row : rows) {
            if (row != null && row.getProjectId() != null) {
                map.put(row.getProjectId(), row.getCnt() == null ? 0L : row.getCnt());
            }
        }
        return map;
    }

    /** 转义 SQL LIKE 通配符（使用单字符 '!'，兼容 H2 与 MySQL NO_BACKSLASH_ESCAPES）。 */
    static String escapeLike(String raw) {
        return raw.replace("!", "!!")
                .replace("%", "!%")
                .replace("_", "!_");
    }

    private static String normalizeVisibility(String raw) {
        if (!StringUtils.hasText(raw)) {
            throw new IllegalArgumentException("visibility 不能为空，仅支持 PROJECT / OWNER / PRIVATE_COMPANY");
        }
        String normalized = raw.trim().toUpperCase(Locale.ROOT);
        if (!ALLOWED_VISIBILITIES.contains(normalized)) {
            throw new IllegalArgumentException("不支持的 visibility：" + raw + "（仅支持 PROJECT / OWNER / PRIVATE_COMPANY）");
        }
        return normalized;
    }

    private static List<String> parseTypes(String types) {
        if (!StringUtils.hasText(types)) {
            return List.of();
        }
        return Arrays.stream(types.split(","))
                .map(String::trim)
                .filter(StringUtils::hasText)
                .map(s -> s.toUpperCase(Locale.ROOT))
                .distinct()
                .toList();
    }

    private static String effectiveVisibilityOf(ProjectFact fact) {
        String vis = StringUtils.hasText(fact.getEffectiveVisibility())
                ? fact.getEffectiveVisibility().strip()
                : (StringUtils.hasText(fact.getVisibility()) ? fact.getVisibility().strip() : "");
        return vis.isEmpty() ? ProjectFactService.VISIBILITY_PROJECT : vis.toUpperCase(Locale.ROOT);
    }

    private static boolean isProjectShareableFact(ProjectFact fact) {
        if (fact == null) {
            return false;
        }
        String vis = StringUtils.hasText(fact.getEffectiveVisibility())
                ? fact.getEffectiveVisibility().strip()
                : (StringUtils.hasText(fact.getVisibility()) ? fact.getVisibility().strip() : "");
        return vis.isEmpty() || ProjectFactService.VISIBILITY_PROJECT.equals(vis);
    }

    private static boolean isProjectShareableFile(AiFile file) {
        if (file == null) {
            return false;
        }
        String vis = StringUtils.hasText(file.getVisibility()) ? file.getVisibility().strip() : "";
        return vis.isEmpty() || ProjectFactService.VISIBILITY_PROJECT.equals(vis);
    }

    private static String formatFactForBudget(ProjectFact fact) {
        StringBuilder item = new StringBuilder();
        item.append("- [fact:").append(fact.getId()).append("] ");
        if (StringUtils.hasText(fact.getSourceType())) {
            item.append("[").append(fact.getSourceType().strip()).append("] ");
        }
        if (StringUtils.hasText(fact.getTitle())) {
            item.append(truncate(fact.getTitle().strip(), 200));
        }
        String content = StringUtils.hasText(fact.getDigest())
                ? fact.getDigest().strip()
                : (StringUtils.hasText(fact.getBody()) ? fact.getBody().strip() : "");
        if (StringUtils.hasText(content)) {
            item.append("：").append(truncate(content, ProjectContextPackager.MAX_FACT_CHARS));
        }
        item.append("\n");
        return item.toString();
    }

    private static String formatFileForBudget(AiFile file) {
        StringBuilder line = new StringBuilder("- [file:");
        line.append(file.getId()).append("] ");
        line.append(StringUtils.hasText(file.getFilename()) ? file.getFilename().strip() : "未命名文件");
        if (file.getSizeBytes() != null) {
            line.append(" (").append(file.getSizeBytes()).append(" bytes)");
        }
        if (StringUtils.hasText(file.getSource())) {
            line.append(" [").append(file.getSource().strip()).append("]");
        }
        line.append("\n");
        return line.toString();
    }

    private static String truncate(String text, int max) {
        if (text == null || text.length() <= max) {
            return text == null ? "" : text;
        }
        return text.substring(0, max) + "…";
    }

    private static long safeCount(Long value) {
        return value == null ? 0L : Math.max(0L, value);
    }
}

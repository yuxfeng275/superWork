package com.bu.management.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.bu.management.entity.AiFile;
import com.bu.management.entity.ProjectFact;
import com.bu.management.mapper.AiFileMapper;
import com.bu.management.mapper.ProjectFactMapper;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

/**
 * 项目事实的单一准入 / 可见性策略：谁能看、谁能写哪个项目的哪条事实，只在这里定义一次。
 *
 * <p>所有入口（网页投递列表 {@code ProjectFactIntakeController#list}、AI 工具
 * {@code project_facts} / {@code save_artifact} / {@code save_daily_brief}、制品接口、
 * 内部 token 端点）都必须走这里，不要再各自拼过滤条件——两套口径就是越权。
 *
 * <p>三个可见性口径（依据 {@code docs/fact-intake.md}）：
 * <ul>
 *   <li>{@code PROJECT}：项目成员（含客户侧参与人）可见，见 docs/fact-intake.md:129；</li>
 *   <li>{@code PRIVATE_COMPANY}：只有本公司的人可见，见 <b>docs/fact-intake.md:130</b>
 *       （内部成本 / 毛利 / 报价底价 / 对客户的内部评价 / 未对外排期）。判定取
 *       {@link ProjectFactAccessGuard#canWrite} 这一档：管理角色、项目负责人、项目成员、
 *       {@code project:manage} 权限持有者。<b>已知缺口</b>：{@code project_member} 目前没有
 *       「本公司 / 合作方」标记（见 ProjectMember 实体），客户侧参与人一旦进了 project_member
 *       会被这一档一并放行；补上成员内外标记前，合作方参与人的隔离只能靠不入成员表。</li>
 *   <li>{@code OWNER}：只有投递人本人（会议 v1 口径），见 docs/fact-intake.md:131。</li>
 * </ul>
 *
 * <p>文件事实额外叠加 {@code ai_file.visibility} 和同一内容的全部关联事实：文件可见性、
 * 当前事实、历史 {@code file:<projectId>:<sha>} 事实、新版 {@code file:<id>} 事实取交集（较窄者），
 * 避免同一份内容在文件列表、下载、重复投递回执和事实读取之间出现口径差。
 * 文件 {@code PRIVATE_COMPANY} 的非投递人只允许项目负责人/管理角色，普通项目成员在缺少
 * 「本公司/合作方」标记时保持保守；{@code OWNER} 始终只认档案原投递人。
 *
 * <p>本类只依赖访问守卫和文件/事实 Mapper，不依赖 {@code ProjectFactService}，
 * 因此可以被事实服务反过来注入而不产生循环依赖。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ProjectFactPolicy {

    private static final String FILE_REF_PREFIX = "file:";
    private static final Pattern SHA256_HEX = Pattern.compile("[0-9a-fA-F]{64}");

    private final ProjectFactAccessGuard accessGuard;
    private final AiFileMapper fileMapper;
    private final ProjectFactMapper factMapper;

    /** 能否读该项目的事实（项目成员 / 项目负责人 / 管理角色 / project:manage）。 */
    public boolean canRead(Long userId, Long projectId) {
        return accessGuard.canRead(userId, projectId);
    }

    /** 能否往该项目写事实（与读同一档）。 */
    public boolean canWrite(Long userId, Long projectId) {
        return accessGuard.canWrite(userId, projectId);
    }

    /**
     * PRIVATE_COMPANY 事实是否对该用户可见。
     *
     * <p>口径 = canWrite 这一档的人（管理角色 / 项目负责人 / 项目成员 / project:manage），
     * 依据 docs/fact-intake.md:130「只有本公司的人」；合作方参与人的隔离见类注释里的已知缺口。
     * 文件事实不走这一档，改用 {@link #canSeePrivateCompanyFile} 的保守口径。
     */
    public boolean canSeePrivateCompany(Long userId, Long projectId) {
        return accessGuard.canWrite(userId, projectId);
    }

    /**
     * 文件 {@code PRIVATE_COMPANY} 的非投递人门槛：只认现有可证明的项目负责人/管理角色。
     *
     * <p>成员表没有本公司/合作方标记，普通成员不能仅凭“同项目”看到别人的内部文件。
     */
    public boolean canSeePrivateCompanyFile(Long userId, Long projectId) {
        return accessGuard.isProjectManager(userId, projectId);
    }

    /** 文件原文 + 全部关联文件事实的可见性（项目准入版）。 */
    public boolean canReadFileContent(Long userId, Long projectId, AiFile file) {
        return canRead(userId, projectId) && canSeeFileContent(userId, projectId, file);
    }

    /**
     * 文件原文 + 全部关联文件事实的可见性（调用方已确认项目准入）。
     *
     * <p>任一关联事实为 OWNER/PRIVATE_COMPANY 且当前用户不满足时，原文也不可见；
     * 没有关联事实的旧档案只按文件自身可见性处理。
     */
    public boolean canSeeFileContent(Long userId, Long projectId, AiFile file) {
        if (file == null || file.getDeletedAt() != null
                || !Objects.equals(file.getProjectId(), projectId)) {
            return false;
        }
        if (!fileVisibilityAllows(userId, projectId, file.getOwnerUserId(), file.getVisibility())) {
            return false;
        }
        for (ProjectFact fact : associatedFacts(file)) {
            if (!fileFactVisibilityAllows(userId, projectId, fact)) {
                return false;
            }
        }
        return true;
    }

    /**
     * 按项目 + SHA 校验同内容文件是否有可读的 canonical 行或合法旧事实。
     *
     * <p>供统一上传在尚无 ai_file 行时、以及旧上传渠道在 move 前校验使用；
     * 不迁移或改写旧事实。存在 canonical 行时按文件与全部关联事实的交集判断，
     * 没有 canonical 行时只按合法旧 {@code file:<projectId>:<sha>} 事实判断。
     */
    public boolean canSeeFileContentBySha(Long userId, Long projectId, String sha256) {
        if (!StringUtils.hasText(sha256)) {
            return false;
        }
        AiFile file = fileMapper.selectOne(new LambdaQueryWrapper<AiFile>()
                .eq(AiFile::getProjectId, projectId)
                .eq(AiFile::getSha256, sha256)
                .last("limit 1"));
        if (file != null) {
            return canSeeFileContent(userId, projectId, file);
        }
        List<ProjectFact> oldFacts = factMapper.selectList(new LambdaQueryWrapper<ProjectFact>()
                .eq(ProjectFact::getProjectId, projectId)
                .eq(ProjectFact::getSourceType, ProjectFactService.SOURCE_FILE_UPLOAD)
                .eq(ProjectFact::getSourceRef, legacyRef(projectId, sha256)));
        for (ProjectFact fact : safeList(oldFacts)) {
            if (!fileFactVisibilityAllows(userId, projectId, fact)) {
                return false;
            }
        }
        return true;
    }

    /**
     * 内部无成员身份读取：非文件事实保持原有语义，文件事实只保留项目可分享的 PROJECT。
     */
    public List<ProjectFact> visibleProjectShareableFiles(Long projectId, List<ProjectFact> facts) {
        if (facts == null || facts.isEmpty()) {
            return List.of();
        }
        FileLookup fileLookup = loadFileLookupOf(facts);
        List<ProjectFact> kept = new ArrayList<>(facts.size());
        for (ProjectFact fact : facts) {
            if (!ProjectFactService.SOURCE_FILE_UPLOAD.equals(fact.getSourceType())
                    || fileFactProjectShareable(projectId, fact, fileLookup)) {
                kept.add(fact);
            }
        }
        return kept;
    }

    /**
     * 按可见性过滤：PROJECT 永远可见；PRIVATE_COMPANY 看 {@link #canSeePrivateCompany}；
     * OWNER 仅投递人本人（{@code actorId == userId}）；未标口径的老数据按 PROJECT 处理。
     *
     * <p>文件事实额外叠加对应 {@code ai_file} 可见性与同一内容的历史/新版事实交集；
     * 当前 {@code file:<id>} 缺失/已删除/跨项目时保守隐藏，旧 {@code file:<projectId>:<sha>}
     * 没有 canonical 行时保留事实口径。
     */
    public List<ProjectFact> visible(Long userId, Long projectId, List<ProjectFact> facts) {
        return visible(userId, projectId, facts, false);
    }

    /**
     * 夜间批/18:30 交接共用的「可用候选」口径：授权仍由 visible/visibleForNightProject 完成，
     * 这里只把非项目可见（OWNER/PRIVATE_COMPANY）以及未标项目范围的项排除，不改变授权范围。
     */
    public boolean isNightUsable(ProjectFact fact) {
        if (fact == null) {
            return false;
        }
        String visibility = StringUtils.hasText(fact.getEffectiveVisibility())
                ? fact.getEffectiveVisibility() : fact.getVisibility();
        return !StringUtils.hasText(visibility)
                || ProjectFactService.VISIBILITY_PROJECT.equals(visibility);
    }

    public List<ProjectFact> nightUsable(List<ProjectFact> facts) {
        if (facts == null || facts.isEmpty()) {
            return List.of();
        }
        return facts.stream().filter(this::isNightUsable).toList();
    }

    /**
     * 夜间项目评审用的文件事实范围：只保留对项目可分享的文件事实。
     *
     * <p>夜间制品会进入项目评审队列，不能把 {@code OWNER}/{@code PRIVATE_COMPANY} 的文件事实
     * 自动放大给团队；同一内容的历史/新版事实同时存在时，任一不是 PROJECT 都排除。
     * 非文件来源仍沿用原有用户可见性，不改其他来源隐私。
     */
    public List<ProjectFact> visibleForNightProject(Long userId, Long projectId, List<ProjectFact> facts) {
        return visible(userId, projectId, facts, true);
    }

    private List<ProjectFact> visible(Long userId, Long projectId, List<ProjectFact> facts,
            boolean projectShareableFileFacts) {
        if (facts == null || facts.isEmpty()) {
            return List.of();
        }
        FileLookup fileLookup = loadFileLookupOf(facts);
        List<ProjectFact> kept = new ArrayList<>(facts.size());
        boolean companyChecked = false;
        boolean companyAllowed = false;
        for (ProjectFact fact : facts) {
            if (ProjectFactService.SOURCE_FILE_UPLOAD.equals(fact.getSourceType())) {
                if (projectShareableFileFacts) {
                    if (fileFactProjectShareable(projectId, fact, fileLookup)) {
                        fact.setEffectiveVisibility(ProjectFactService.VISIBILITY_PROJECT);
                        kept.add(fact);
                    }
                } else {
                    FileFactAccess access = fileFactAccess(userId, projectId, fact, fileLookup);
                    if (access.allowed()) {
                        fact.setEffectiveVisibility(access.effectiveVisibility());
                        fact.setFileId(access.fileId());
                        kept.add(fact);
                    }
                }
                continue;
            }
            String visibility = fact.getVisibility();
            if (ProjectFactService.VISIBILITY_OWNER.equals(visibility)) {
                if (userId != null && userId.equals(fact.getActorId())) {
                    kept.add(fact);
                }
                continue;
            }
            if (ProjectFactService.VISIBILITY_COMPANY.equals(visibility)) {
                if (!companyChecked) {
                    companyAllowed = canSeePrivateCompany(userId, projectId);
                    companyChecked = true;
                }
                if (companyAllowed) {
                    kept.add(fact);
                }
                continue;
            }
            kept.add(fact);
        }
        return kept;
    }

    /**
     * 先判项目准入再过滤：读不通过就返回空列表而不抛异常——工具路径要把「没数据」和
     * 「没权限」分开表述，异常只会变成一句无从解释的失败。
     */
    public List<ProjectFact> visibleOrEmpty(Long userId, Long projectId, List<ProjectFact> facts) {
        if (!canRead(userId, projectId)) {
            log.debug("事实可见性：用户 {} 对项目 {} 无读权限，返回空列表", userId, projectId);
            return List.of();
        }
        return visible(userId, projectId, facts);
    }

    private FileFactAccess fileFactAccess(Long userId, Long projectId, ProjectFact fact,
            FileLookup lookup) {
        if (!Objects.equals(fact.getProjectId(), projectId)
                || !fileFactVisibilityAllows(userId, projectId, fact)) {
            return FileFactAccess.DENIED;
        }
        String factVisibility = normalizeFileVisibility(fact.getVisibility());
        if (factVisibility == null) {
            return FileFactAccess.DENIED;
        }
        FileRef ref = parseFileRef(fact.getSourceRef());
        if (ref == null) {
            // 文件来源只认 file:<id> / file:<projectId>:<64位sha>；空、畸形、跨项目一律拒绝。
            return FileFactAccess.DENIED;
        }
        if (ref.id() != null) {
            AiFile file = lookup.byId().get(ref.id());
            return file == null
                    ? FileFactAccess.DENIED
                    : canonicalContentAccess(userId, projectId, file, lookup, factVisibility);
        }
        if (!Objects.equals(ref.projectId(), projectId)) {
            return FileFactAccess.DENIED;
        }
        AiFile file = lookup.byProjectSha().get(fileKey(projectId, ref.sha()));
        if (file == null) {
            // 旧 file:project:sha 引用没有 ai_file canonical 行：保留历史事实口径。
            return new FileFactAccess(true, factVisibility, null);
        }
        return canonicalContentAccess(userId, projectId, file, lookup, factVisibility);
    }

    private FileFactAccess canonicalContentAccess(Long userId, Long projectId, AiFile file,
            FileLookup lookup, String factVisibility) {
        if (file.getDeletedAt() != null || !Objects.equals(file.getProjectId(), projectId)) {
            return FileFactAccess.DENIED;
        }
        if (!fileVisibilityAllows(userId, projectId, file.getOwnerUserId(), file.getVisibility())) {
            return FileFactAccess.DENIED;
        }
        String fileVisibility = normalizeFileVisibility(file.getVisibility());
        if (fileVisibility == null) {
            return FileFactAccess.DENIED;
        }
        String effective = narrowerVisibility(factVisibility, fileVisibility);
        for (ProjectFact associated : lookup.factsFor(file)) {
            if (!fileFactVisibilityAllows(userId, projectId, associated)) {
                return FileFactAccess.DENIED;
            }
            String associatedVisibility = normalizeFileVisibility(associated.getVisibility());
            if (associatedVisibility == null) {
                return FileFactAccess.DENIED;
            }
            effective = narrowerVisibility(effective, associatedVisibility);
        }
        return new FileFactAccess(true, effective, file.getId());
    }

    private static String narrowerVisibility(String left, String right) {
        return visibilityRank(left) >= visibilityRank(right) ? left : right;
    }

    private static int visibilityRank(String visibility) {
        if (ProjectFactService.VISIBILITY_OWNER.equals(visibility)) {
            return 3;
        }
        if (ProjectFactService.VISIBILITY_COMPANY.equals(visibility)) {
            return 2;
        }
        return 1;
    }

    private record FileFactAccess(boolean allowed, String effectiveVisibility, Long fileId) {
        private static final FileFactAccess DENIED = new FileFactAccess(false, null, null);
    }

    private boolean fileFactProjectShareable(Long projectId, ProjectFact fact, FileLookup lookup) {
        if (!Objects.equals(fact.getProjectId(), projectId)
                || !isProjectVisibility(fact.getVisibility())) {
            return false;
        }
        FileRef ref = parseFileRef(fact.getSourceRef());
        if (ref == null) {
            return false;
        }
        if (ref.id() != null) {
            AiFile file = lookup.byId().get(ref.id());
            return file != null && canonicalContentProjectShareable(projectId, file, lookup);
        }
        if (!Objects.equals(ref.projectId(), projectId)) {
            return false;
        }
        AiFile file = lookup.byProjectSha().get(fileKey(ref.projectId(), ref.sha()));
        if (file == null) {
            // 旧引用没有 canonical 行时只看事实本身是否 PROJECT。
            return true;
        }
        return canonicalContentProjectShareable(projectId, file, lookup);
    }

    private boolean canonicalContentProjectShareable(Long projectId, AiFile file, FileLookup lookup) {
        if (file.getDeletedAt() != null
                || !Objects.equals(file.getProjectId(), projectId)
                || !isProjectVisibility(file.getVisibility())) {
            return false;
        }
        for (ProjectFact associated : lookup.factsFor(file)) {
            if (!Objects.equals(associated.getProjectId(), projectId)
                    || !isProjectVisibility(associated.getVisibility())) {
                return false;
            }
        }
        return true;
    }

    private boolean fileFactVisibilityAllows(Long userId, Long projectId, ProjectFact fact) {
        return fact != null
                && Objects.equals(fact.getProjectId(), projectId)
                && fileVisibilityAllows(userId, projectId, fact.getActorId(), fact.getVisibility());
    }

    private List<ProjectFact> associatedFacts(AiFile file) {
        if (file == null || file.getId() == null || file.getProjectId() == null) {
            return List.of();
        }
        List<String> refs = new ArrayList<>(2);
        refs.add(canonicalRef(file.getId()));
        if (StringUtils.hasText(file.getSha256())) {
            refs.add(legacyRef(file.getProjectId(), file.getSha256()));
        }
        List<ProjectFact> rows = factMapper.selectList(new LambdaQueryWrapper<ProjectFact>()
                .eq(ProjectFact::getProjectId, file.getProjectId())
                .eq(ProjectFact::getSourceType, ProjectFactService.SOURCE_FILE_UPLOAD)
                .in(ProjectFact::getSourceRef, refs));
        return safeList(rows);
    }

    private boolean fileVisibilityAllows(Long userId, Long projectId, Long ownerUserId, String visibility) {
        String normalized = normalizeVisibility(visibility);
        if (ProjectFactService.VISIBILITY_OWNER.equals(normalized)) {
            return userId != null && userId.equals(ownerUserId);
        }
        if (ProjectFactService.VISIBILITY_COMPANY.equals(normalized)) {
            return (userId != null && userId.equals(ownerUserId))
                    || canSeePrivateCompanyFile(userId, projectId);
        }
        if (ProjectFactService.VISIBILITY_PROJECT.equals(normalized)) {
            return true;
        }
        return false;
    }

    private static String normalizeVisibility(String visibility) {
        // 与 SQL 默认 TRIM（只去半角空格）+ UPPER 对齐：空/纯空格按老 PROJECT，
        // TAB 等非空格字符保留后进入未知值判断，避免 Java strip 把 TAB 当成空。
        String trimmed = sqlTrim(visibility);
        if (trimmed == null || trimmed.isEmpty()) {
            return ProjectFactService.VISIBILITY_PROJECT;
        }
        // 先确认原字面量是 ASCII，再做大小写折叠；Unicode 特例（如长 s）可能折成已知词。
        return isAscii(trimmed) ? trimmed.toUpperCase(Locale.ROOT) : trimmed;
    }

    private static boolean isAscii(String value) {
        for (int i = 0; i < value.length(); i++) {
            if (value.charAt(i) > 0x7F) {
                return false;
            }
        }
        return true;
    }

    private static String sqlTrim(String value) {
        if (value == null) {
            return null;
        }
        int start = 0;
        int end = value.length();
        while (start < end && value.charAt(start) == ' ') {
            start++;
        }
        while (end > start && value.charAt(end - 1) == ' ') {
            end--;
        }
        return value.substring(start, end);
    }

    private static boolean isProjectVisibility(String visibility) {
        return ProjectFactService.VISIBILITY_PROJECT.equals(normalizeVisibility(visibility));
    }

    /**
     * 文件可见性归一：TRIM + UPPER，只接受三类；空/缺省按老 PROJECT，其他未知返回 null。
     */
    public static String normalizeFileVisibility(String visibility) {
        String normalized = normalizeVisibility(visibility);
        if (ProjectFactService.VISIBILITY_PROJECT.equals(normalized)
                || ProjectFactService.VISIBILITY_COMPANY.equals(normalized)
                || ProjectFactService.VISIBILITY_OWNER.equals(normalized)) {
            return normalized;
        }
        return null;
    }

    private FileLookup loadFileLookupOf(List<ProjectFact> facts) {
        List<Long> ids = new ArrayList<>();
        Map<Long, Set<String>> shasByProject = new HashMap<>();
        for (ProjectFact fact : facts) {
            if (!ProjectFactService.SOURCE_FILE_UPLOAD.equals(fact.getSourceType())) {
                continue;
            }
            FileRef ref = parseFileRef(fact.getSourceRef());
            if (ref == null) {
                continue;
            }
            if (ref.id() != null) {
                ids.add(ref.id());
            } else if (ref.projectId() != null && StringUtils.hasText(ref.sha())) {
                shasByProject.computeIfAbsent(ref.projectId(), key -> new HashSet<>()).add(ref.sha());
            }
        }
        Map<Long, AiFile> byId = new HashMap<>();
        if (!ids.isEmpty()) {
            List<AiFile> rows = fileMapper.selectBatchIds(ids);
            if (rows != null) {
                for (AiFile file : rows) {
                    byId.put(file.getId(), file);
                }
            }
        }
        Map<String, AiFile> byProjectSha = new HashMap<>();
        for (Map.Entry<Long, Set<String>> entry : shasByProject.entrySet()) {
            List<AiFile> rows = fileMapper.selectList(new LambdaQueryWrapper<AiFile>()
                    .eq(AiFile::getProjectId, entry.getKey())
                    .in(AiFile::getSha256, entry.getValue()));
            if (rows != null) {
                for (AiFile file : rows) {
                    byProjectSha.put(fileKey(file.getProjectId(), file.getSha256()), file);
                }
            }
        }
        Set<String> associatedRefs = new HashSet<>();
        Set<Long> projectIds = new HashSet<>();
        for (AiFile file : byId.values()) {
            addFileRefs(associatedRefs, file);
            if (file.getProjectId() != null) {
                projectIds.add(file.getProjectId());
            }
        }
        for (AiFile file : byProjectSha.values()) {
            addFileRefs(associatedRefs, file);
            if (file.getProjectId() != null) {
                projectIds.add(file.getProjectId());
            }
        }
        Map<String, List<ProjectFact>> factsByRef = new HashMap<>();
        if (!associatedRefs.isEmpty() && !projectIds.isEmpty()) {
            List<ProjectFact> rows = factMapper.selectList(new LambdaQueryWrapper<ProjectFact>()
                    .eq(ProjectFact::getSourceType, ProjectFactService.SOURCE_FILE_UPLOAD)
                    .in(ProjectFact::getProjectId, projectIds)
                    .in(ProjectFact::getSourceRef, associatedRefs));
            for (ProjectFact fact : safeList(rows)) {
                factsByRef.computeIfAbsent(fact.getSourceRef(), key -> new ArrayList<>()).add(fact);
            }
        }
        return new FileLookup(byId, byProjectSha, factsByRef);
    }

    private static void addFileRefs(Set<String> refs, AiFile file) {
        if (file == null || file.getId() == null) {
            return;
        }
        refs.add(canonicalRef(file.getId()));
        if (file.getProjectId() != null && StringUtils.hasText(file.getSha256())) {
            refs.add(legacyRef(file.getProjectId(), file.getSha256()));
        }
    }

    private static String fileKey(Long projectId, String sha) {
        return projectId + "|" + sha;
    }

    private static String canonicalRef(Long fileId) {
        return FILE_REF_PREFIX + fileId;
    }

    private static String legacyRef(Long projectId, String sha) {
        return FILE_REF_PREFIX + projectId + ":" + sha;
    }

    private static <T> List<T> safeList(List<T> rows) {
        return rows == null ? List.of() : rows;
    }

    private static FileRef parseFileRef(String sourceRef) {
        if (!StringUtils.hasText(sourceRef) || !sourceRef.startsWith(FILE_REF_PREFIX)) {
            return null;
        }
        String rest = sourceRef.substring(FILE_REF_PREFIX.length());
        try {
            int colon = rest.indexOf(':');
            if (colon < 0) {
                long id = Long.parseLong(rest);
                return id > 0 ? new FileRef(id, null, null) : null;
            }
            // 只接受 file:<projectId>:<64位sha>；多冒号、短 sha、非数字项目一律拒绝。
            if (rest.indexOf(':', colon + 1) >= 0) {
                return null;
            }
            long projectId = Long.parseLong(rest.substring(0, colon));
            String sha = rest.substring(colon + 1);
            if (projectId <= 0 || !SHA256_HEX.matcher(sha).matches()) {
                return null;
            }
            return new FileRef(null, projectId, sha.toLowerCase(Locale.ROOT));
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private record FileRef(Long id, Long projectId, String sha) {
    }

    private record FileLookup(Map<Long, AiFile> byId, Map<String, AiFile> byProjectSha,
                              Map<String, List<ProjectFact>> factsByRef) {

        private List<ProjectFact> factsFor(AiFile file) {
            if (file == null || file.getId() == null) {
                return List.of();
            }
            List<ProjectFact> result = new ArrayList<>();
            List<ProjectFact> canonical = factsByRef.get(canonicalRef(file.getId()));
            if (canonical != null) {
                result.addAll(canonical);
            }
            if (file.getProjectId() != null && StringUtils.hasText(file.getSha256())) {
                List<ProjectFact> legacy = factsByRef.get(
                        legacyRef(file.getProjectId(), file.getSha256()));
                if (legacy != null) {
                    result.addAll(legacy);
                }
            }
            return result;
        }
    }
}

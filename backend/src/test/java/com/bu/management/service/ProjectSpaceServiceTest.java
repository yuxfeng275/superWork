package com.bu.management.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.bu.management.entity.AiArtifact;
import com.bu.management.entity.AiFile;
import com.bu.management.entity.AiRun;
import com.bu.management.entity.Project;
import com.bu.management.entity.ProjectFact;
import com.bu.management.entity.ProjectMember;
import com.bu.management.entity.User;
import com.bu.management.mapper.AiArtifactMapper;
import com.bu.management.mapper.ProjectFactMapper;
import com.bu.management.mapper.ProjectMapper;
import com.bu.management.mapper.ProjectMemberMapper;
import com.bu.management.mapper.ProjectSpaceMapper;
import com.bu.management.mapper.UserMapper;
import com.bu.management.orchestration.ProjectContextPackager;
import com.bu.management.vo.ProjectMemberVO;
import java.lang.reflect.Method;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import org.apache.ibatis.annotations.Select;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.dao.DuplicateKeyException;

/**
 * 项目空间核心服务单测：成员真实读写权限、全类型事实过滤分页、可见性修改 P0 隐私护栏、
 * 单项目增量同步窗口与冷却保护、空间总览、AI 上下文脱敏预览与 Mapper SQL 契约。
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class ProjectSpaceServiceTest {

    private static final Long PROJECT_ID = 101L;
    private static final Long OTHER_PROJECT_ID = 202L;
    private static final Long MEMBER_ID = 10L;
    private static final Long OTHER_MEMBER_ID = 20L;
    private static final Long MANAGER_ID = 30L;
    private static final Long STRANGER_ID = 99L;

    @Mock private ProjectMapper projectMapper;
    @Mock private ProjectMemberMapper projectMemberMapper;
    @Mock private ProjectFactMapper factMapper;
    @Mock private AiArtifactMapper artifactMapper;
    @Mock private UserMapper userMapper;
    @Mock private ProjectSpaceMapper spaceMapper;
    @Mock private ProjectFactAccessGuard accessGuard;
    @Mock private ProjectFactPolicy factPolicy;
    @Mock private ProjectFactService factService;
    @Mock private AiFileService fileService;
    @Mock private FactSummaryService factSummaryService;
    @Mock private ProjectMemberService projectMemberService;
    @Mock private AiRunAccessService runAccessService;
    @Mock private SysRoleService sysRoleService;

    private ProjectSpaceService service;

    @BeforeEach
    void setUp() {
        service = new ProjectSpaceService(
                projectMapper,
                projectMemberMapper,
                factMapper,
                artifactMapper,
                userMapper,
                spaceMapper,
                accessGuard,
                factPolicy,
                factService,
                fileService,
                factSummaryService,
                projectMemberService,
                runAccessService,
                sysRoleService
        );
    }

    @Test
    @DisplayName("普通 project_member 返回 canWrite=true、canManageRepos=false 与聚合计数")
    void memberSeesAccessibleProjectsWithCanWriteTrue() {
        when(sysRoleService.getRolesByUserId(MEMBER_ID)).thenReturn(List.of());
        when(sysRoleService.getPermissionCodesByUserId(MEMBER_ID)).thenReturn(List.of("project:view"));
        when(accessGuard.canWrite(MEMBER_ID, PROJECT_ID)).thenReturn(true);

        ProjectMember membership = new ProjectMember();
        membership.setProjectId(PROJECT_ID);
        membership.setUserId(MEMBER_ID);
        when(projectMemberMapper.selectList(any())).thenReturn(List.of(membership));

        Project p1 = new Project();
        p1.setId(PROJECT_ID);
        p1.setName("合拍主仓");
        p1.setCode("SW-01");
        p1.setStatus(1);
        p1.setManagerId(OTHER_MEMBER_ID);
        p1.setFullPath("研发/合拍主仓");

        Project p2 = new Project();
        p2.setId(OTHER_PROJECT_ID);
        p2.setName("无权项目");
        p2.setStatus(1);
        p2.setManagerId(OTHER_MEMBER_ID);

        when(projectMapper.selectList(any())).thenReturn(List.of(p1, p2));

        User manager = new User();
        manager.setId(OTHER_MEMBER_ID);
        manager.setRealName("张经理");
        when(userMapper.selectBatchIds(any())).thenReturn(List.of(manager));

        ProjectSpaceMapper.ProjectCountRow factRow = new ProjectSpaceMapper.ProjectCountRow();
        factRow.setProjectId(PROJECT_ID);
        factRow.setCnt(42L);
        when(spaceMapper.countVisibleFactsByProject(eq(List.of(PROJECT_ID)), eq(MEMBER_ID), eq(null)))
                .thenReturn(List.of(factRow));
        when(spaceMapper.countVisibleFactsByProject(eq(List.of(PROJECT_ID)), eq(MEMBER_ID), any(LocalDateTime.class)))
                .thenReturn(List.of());
        when(spaceMapper.countShareableFilesByProject(anyList())).thenReturn(List.of());
        when(spaceMapper.countEnabledReposByProject(anyList())).thenReturn(List.of());
        when(spaceMapper.countArtifactsInReviewByProject(anyList())).thenReturn(List.of());
        when(spaceMapper.countActiveRunsByProject(anyList())).thenReturn(List.of());

        List<ProjectSpaceService.ProjectSpaceItemVO> list = service.listProjects(MEMBER_ID);

        assertThat(list).hasSize(1);
        ProjectSpaceService.ProjectSpaceItemVO item = list.get(0);
        assertThat(item.id()).isEqualTo(PROJECT_ID);
        assertThat(item.managerName()).isEqualTo("张经理");
        assertThat(item.canRead()).isTrue();
        assertThat(item.canWrite()).isTrue();
        assertThat(item.isProjectManager()).isFalse();
        assertThat(item.canManageRepos()).isFalse();
        assertThat(item.factCount()).isEqualTo(42L);
    }

    @Test
    @DisplayName("全类型事实分页必须先经 ProjectFactPolicy.visible 过滤后再算 total 与切片，且 LIKE 通配符正确转义")
    void listFactsFiltersBeforePaginationAndEscapesLike() {
        when(accessGuard.canRead(MEMBER_ID, PROJECT_ID)).thenReturn(true);

        ProjectFact f1 = fact(1L, PROJECT_ID, "EMAIL", "项目周报邮件", "PROJECT", OTHER_MEMBER_ID);
        ProjectFact f2 = fact(2L, PROJECT_ID, "NOTE", "他人私有笔记", "OWNER", OTHER_MEMBER_ID);
        ProjectFact f3 = fact(3L, PROJECT_ID, "KEY_MATTER", "关键交付节点", "PROJECT", MEMBER_ID);

        when(factMapper.selectList(any())).thenReturn(List.of(f1, f2, f3));
        when(factPolicy.visible(eq(MEMBER_ID), eq(PROJECT_ID), anyList())).thenReturn(List.of(f1, f3));

        ProjectSpaceService.FactPageVO page1 = service.listFacts(MEMBER_ID, PROJECT_ID, null, "100%_a\\b", null, 1, 1);
        assertThat(page1.total()).isEqualTo(2L);
        assertThat(page1.list()).extracting(ProjectFact::getId).containsExactly(1L);

        ProjectSpaceService.FactPageVO page2 = service.listFacts(MEMBER_ID, PROJECT_ID, null, null, null, 2, 1);
        assertThat(page2.total()).isEqualTo(2L);
        assertThat(page2.list()).extracting(ProjectFact::getId).containsExactly(3L);

        assertThat(ProjectSpaceService.escapeLike("100%_a\\b")).isEqualTo("100\\%\\_a\\\\b");
    }

    @Test
    @DisplayName("非项目成员访问 facts / context-preview / sync / overview 全部抛 SpaceForbiddenException")
    void strangerDeniedAcrossAllProjectEndpoints() {
        when(accessGuard.canRead(STRANGER_ID, PROJECT_ID)).thenReturn(false);
        when(accessGuard.canWrite(STRANGER_ID, PROJECT_ID)).thenReturn(false);

        assertThatThrownBy(() -> service.listFacts(STRANGER_ID, PROJECT_ID, null, null, null, 1, 20))
                .isInstanceOf(ProjectSpaceService.SpaceForbiddenException.class);
        assertThatThrownBy(() -> service.contextPreview(STRANGER_ID, PROJECT_ID))
                .isInstanceOf(ProjectSpaceService.SpaceForbiddenException.class);
        assertThatThrownBy(() -> service.updateFactVisibility(STRANGER_ID, PROJECT_ID, 1L, "PROJECT"))
                .isInstanceOf(ProjectSpaceService.SpaceForbiddenException.class);
        assertThatThrownBy(() -> service.syncProject(STRANGER_ID, PROJECT_ID))
                .isInstanceOf(ProjectSpaceService.SpaceForbiddenException.class);
        assertThatThrownBy(() -> service.overview(STRANGER_ID, PROJECT_ID))
                .isInstanceOf(ProjectSpaceService.SpaceForbiddenException.class);
    }

    @Test
    @DisplayName("context-preview 严守 P4：绝不纳入 OWNER/PRIVATE_COMPANY 事实或文件，仅返回脱敏拦截计数")
    void contextPreviewExcludesRestrictedFactsAndFilesAndNeverLeaksTitles() {
        when(accessGuard.canRead(MEMBER_ID, PROJECT_ID)).thenReturn(true);
        Project project = new Project();
        project.setId(PROJECT_ID);
        project.setName("合拍");
        when(projectMapper.selectById(PROJECT_ID)).thenReturn(project);

        ProjectFact shareable = fact(11L, PROJECT_ID, "EMAIL", "公开架构同步", "PROJECT", MEMBER_ID);
        shareable.setDigest("公开可见的架构决策摘要");
        ProjectFact ownerLeakAttempt = fact(12L, PROJECT_ID, "NOTE", "绝密个人草稿", "OWNER", OTHER_MEMBER_ID);
        ProjectFact companyLeakAttempt = fact(13L, PROJECT_ID, "NOTE", "内部毛利底价", "PRIVATE_COMPANY", OTHER_MEMBER_ID);

        when(factService.queryForNightUsable(eq(MEMBER_ID), eq(PROJECT_ID), eq(null), eq(null),
                eq(ProjectContextPackager.DEFAULT_FACT_LIMIT)))
                .thenReturn(List.of(shareable, ownerLeakAttempt, companyLeakAttempt));

        AiFile okFile = new AiFile();
        okFile.setId(21L);
        okFile.setProjectId(PROJECT_ID);
        okFile.setFilename("架构图.md");
        okFile.setVisibility("PROJECT");
        okFile.setSizeBytes(1024L);

        AiFile secretFile = new AiFile();
        secretFile.setId(22L);
        secretFile.setProjectId(PROJECT_ID);
        secretFile.setFilename("薪酬底表.xlsx");
        secretFile.setVisibility("PRIVATE_COMPANY");
        secretFile.setSizeBytes(2048L);

        AiFile linkedPrivateFile = new AiFile();
        linkedPrivateFile.setId(23L);
        linkedPrivateFile.setProjectId(PROJECT_ID);
        linkedPrivateFile.setFilename("关联私有事实文件.pdf");
        linkedPrivateFile.setVisibility("PROJECT");
        linkedPrivateFile.setSha256("abcd");

        when(fileService.listProjectShareable(eq(MEMBER_ID), eq(PROJECT_ID), anyInt()))
                .thenReturn(List.of(okFile, secretFile, linkedPrivateFile));

        ProjectFact privateLinkFact = fact(99L, PROJECT_ID, "FILE_UPLOAD", "私有上传", "OWNER", OTHER_MEMBER_ID);
        privateLinkFact.setSourceRef("file:23");
        when(factMapper.selectList(any()))
                .thenReturn(List.of())
                .thenReturn(List.of(privateLinkFact));

        when(spaceMapper.countBlockedFacts(PROJECT_ID)).thenReturn(2L);
        when(spaceMapper.countBlockedFiles(PROJECT_ID)).thenReturn(2L);

        ProjectSpaceService.ContextPreviewVO preview = service.contextPreview(MEMBER_ID, PROJECT_ID);

        assertThat(preview.maxChars()).isEqualTo(ProjectContextPackager.MAX_TOTAL_CHARS);
        assertThat(preview.includedFacts()).extracting(ProjectSpaceService.ContextPreviewFactVO::id)
                .containsExactly(11L);
        assertThat(preview.includedFiles()).extracting(ProjectSpaceService.ContextPreviewFileVO::id)
                .containsExactly(21L);
        assertThat(preview.blockedFactCount()).isEqualTo(2L);
        assertThat(preview.blockedFileCount()).isEqualTo(2L);
        assertThat(preview.summary()).doesNotContain("绝密个人草稿", "内部毛利底价", "薪酬底表");
    }

    @Test
    @DisplayName("P0 隐私守卫：管理员不可修改他人 OWNER 事实（404）、不可给系统事实设 OWNER（403）、FILE_UPLOAD 回读重算 effectiveVisibility")
    void updateFactVisibilityEnforcesZeroIdorAndFileEffectiveVisibility() {
        when(accessGuard.canWrite(MANAGER_ID, PROJECT_ID)).thenReturn(true);
        when(accessGuard.isProjectManager(MANAGER_ID, PROJECT_ID)).thenReturn(true);
        when(accessGuard.canWrite(MEMBER_ID, PROJECT_ID)).thenReturn(true);
        when(accessGuard.isProjectManager(MEMBER_ID, PROJECT_ID)).thenReturn(false);

        // 1. 管理员尝试修改他人 OWNER 事实 -> findVisibleById 返回 null -> 404 且绝不落库
        when(factService.findVisibleById(MANAGER_ID, PROJECT_ID, 10L)).thenReturn(null);
        assertThatThrownBy(() -> service.updateFactVisibility(MANAGER_ID, PROJECT_ID, 10L, "PROJECT"))
                .isInstanceOf(ProjectSpaceService.SpaceNotFoundException.class);
        verify(factMapper, never()).updateById(any());

        // 2. 管理员尝试把 actorId == null 的系统事实设为 OWNER -> 403
        ProjectFact systemFact = fact(11L, PROJECT_ID, "WORKITEM", "系统同步工作项", "PROJECT", null);
        when(factService.findVisibleById(MANAGER_ID, PROJECT_ID, 11L)).thenReturn(systemFact);
        assertThatThrownBy(() -> service.updateFactVisibility(MANAGER_ID, PROJECT_ID, 11L, "OWNER"))
                .isInstanceOf(ProjectSpaceService.SpaceForbiddenException.class);
        verify(factMapper, never()).updateById(any());

        // 3. 普通成员（非项目管理者）尝试把 PRIVATE_COMPANY 放宽为 PROJECT -> 403
        ProjectFact companyFact = fact(12L, PROJECT_ID, "NOTE", "公司内部结论", "PRIVATE_COMPANY", MEMBER_ID);
        when(factService.findVisibleById(MEMBER_ID, PROJECT_ID, 12L)).thenReturn(companyFact);
        assertThatThrownBy(() -> service.updateFactVisibility(MEMBER_ID, PROJECT_ID, 12L, "PROJECT"))
                .isInstanceOf(ProjectSpaceService.SpaceForbiddenException.class);
        verify(factMapper, never()).updateById(any());

        // 4. 非法 visibility -> 400
        assertThatThrownBy(() -> service.updateFactVisibility(MEMBER_ID, PROJECT_ID, 12L, "PUBLIC_ALL"))
                .isInstanceOf(IllegalArgumentException.class);

        // 5. FILE_UPLOAD 事实更新后，回读 findVisibleById 保留真实交集 effectiveVisibility（而非盲写 normalized）
        ProjectFact fileFact = fact(13L, PROJECT_ID, "FILE_UPLOAD", "设计文档.pdf", "OWNER", MEMBER_ID);
        ProjectFact refreshedFileFact = fact(13L, PROJECT_ID, "FILE_UPLOAD", "设计文档.pdf", "PROJECT", MEMBER_ID);
        refreshedFileFact.setEffectiveVisibility("PRIVATE_COMPANY");
        when(factService.findVisibleById(MEMBER_ID, PROJECT_ID, 13L))
                .thenReturn(fileFact)
                .thenReturn(refreshedFileFact);

        ProjectFact updated = service.updateFactVisibility(MEMBER_ID, PROJECT_ID, 13L, "PROJECT");
        verify(factMapper).updateById(fileFact);
        assertThat(updated.getEffectiveVisibility()).isEqualTo("PRIVATE_COMPANY");
    }

    @Test
    @DisplayName("syncProject 使用单项目严格窗口 ingestProjectWindow，并具备冷却限流与 DuplicateKey 保护")
    void syncProjectUsesStrictWindowAndCooldown() {
        when(accessGuard.canWrite(MEMBER_ID, PROJECT_ID)).thenReturn(true);
        Project project = new Project();
        project.setId(PROJECT_ID);
        project.setName("合拍");
        when(projectMapper.selectById(PROJECT_ID)).thenReturn(project);
        when(factService.ingestProjectWindow(eq(PROJECT_ID), any(LocalDateTime.class), any(LocalDateTime.class)))
                .thenReturn(5);

        ProjectSpaceService.SyncResultVO first = service.syncProject(MEMBER_ID, PROJECT_ID);
        assertThat(first.changedCount()).isEqualTo(5);
        verify(factService).ingestProjectWindow(eq(PROJECT_ID), any(LocalDateTime.class), any(LocalDateTime.class));
        verify(factService, never()).ingestProject(any(), any());

        // 30 秒冷却期内再次同步 -> 429 限流异常
        assertThatThrownBy(() -> service.syncProject(MEMBER_ID, PROJECT_ID))
                .isInstanceOf(ProjectSpaceService.SpaceRateLimitException.class);

        // 另一项目遇到并发 DuplicateKeyException -> 转为友好 429 限流异常而非 500
        when(accessGuard.canWrite(MEMBER_ID, OTHER_PROJECT_ID)).thenReturn(true);
        Project other = new Project();
        other.setId(OTHER_PROJECT_ID);
        when(projectMapper.selectById(OTHER_PROJECT_ID)).thenReturn(other);
        when(factService.ingestProjectWindow(eq(OTHER_PROJECT_ID), any(LocalDateTime.class), any(LocalDateTime.class)))
                .thenThrow(new DuplicateKeyException("dup"));
        assertThatThrownBy(() -> service.syncProject(MEMBER_ID, OTHER_PROJECT_ID))
                .isInstanceOf(ProjectSpaceService.SpaceRateLimitException.class);
    }

    @Test
    @DisplayName("overview 返回完整空间指标、成员、汇总、待审制品与扩大扫描后的最新 5 条可见事实")
    void overviewReturnsAccurateCountsAndLatestVisibleFacts() {
        when(accessGuard.canRead(MEMBER_ID, PROJECT_ID)).thenReturn(true);
        when(accessGuard.canWrite(MEMBER_ID, PROJECT_ID)).thenReturn(true);
        when(sysRoleService.getRolesByUserId(MEMBER_ID)).thenReturn(List.of());
        when(sysRoleService.getPermissionCodesByUserId(MEMBER_ID)).thenReturn(List.of("project:view"));

        Project project = new Project();
        project.setId(PROJECT_ID);
        project.setName("合拍");
        project.setCode("SW");
        project.setStatus(1);
        project.setManagerId(MANAGER_ID);
        when(projectMapper.selectById(PROJECT_ID)).thenReturn(project);

        User mgr = new User();
        mgr.setId(MANAGER_ID);
        mgr.setRealName("李经理");
        when(userMapper.selectById(MANAGER_ID)).thenReturn(mgr);

        ProjectSpaceMapper.ProjectCountRow reviewRow = new ProjectSpaceMapper.ProjectCountRow();
        reviewRow.setProjectId(PROJECT_ID);
        reviewRow.setCnt(24L);
        ProjectSpaceMapper.ProjectCountRow activeRunRow = new ProjectSpaceMapper.ProjectCountRow();
        activeRunRow.setProjectId(PROJECT_ID);
        activeRunRow.setCnt(3L);
        when(spaceMapper.countVisibleFactsByProject(anyList(), eq(MEMBER_ID), any())).thenReturn(List.of());
        when(spaceMapper.countShareableFilesByProject(anyList())).thenReturn(List.of());
        when(spaceMapper.countEnabledReposByProject(anyList())).thenReturn(List.of());
        when(spaceMapper.countArtifactsInReviewByProject(anyList())).thenReturn(List.of(reviewRow));
        when(spaceMapper.countActiveRunsByProject(anyList())).thenReturn(List.of(activeRunRow));

        ProjectMemberVO memberVO = new ProjectMemberVO();
        memberVO.setUserId(MEMBER_ID);
        when(projectMemberService.listByProject(PROJECT_ID)).thenReturn(List.of(memberVO));
        when(factSummaryService.summary(MEMBER_ID, PROJECT_ID)).thenReturn(
                new FactSummaryService.FactsSummary(Map.of("EMAIL", 10L), 10L, 0L, 2L, 0L, 0L, null, false, false));
        when(runAccessService.listVisible(MEMBER_ID, PROJECT_ID, null, null, null)).thenReturn(List.of(new AiRun()));
        when(artifactMapper.selectList(any())).thenReturn(List.of(new AiArtifact()));

        ProjectFact visibleFact = fact(1L, PROJECT_ID, "EMAIL", "最新事实", "PROJECT", MEMBER_ID);
        when(factService.query(PROJECT_ID, null, null, 100, 0)).thenReturn(List.of(visibleFact));
        when(factPolicy.visible(eq(MEMBER_ID), eq(PROJECT_ID), anyList())).thenReturn(List.of(visibleFact));

        ProjectSpaceService.SpaceOverviewVO overview = service.overview(MEMBER_ID, PROJECT_ID);

        assertThat(overview.project().artifactInReviewCount()).isEqualTo(24L);
        assertThat(overview.project().activeRunCount()).isEqualTo(3L);
        assertThat(overview.project().canManageRepos()).isFalse();
        assertThat(overview.members()).hasSize(1);
        assertThat(overview.latestFacts()).extracting(ProjectFact::getId).containsExactly(1L);
    }

    @Test
    @DisplayName("ProjectSpaceMapper SQL 契约：包含空集合保护与 FILE_UPLOAD 受限文件过滤")
    void spaceMapperSqlGuardsEmptyIdsAndRestrictedFiles() throws Exception {
        for (String methodName : List.of(
                "countVisibleFactsByProject",
                "countShareableFilesByProject",
                "countEnabledReposByProject",
                "countArtifactsInReviewByProject",
                "countActiveRunsByProject")) {
            Method m = findMethod(ProjectSpaceMapper.class, methodName);
            Select select = m.getAnnotation(Select.class);
            assertThat(select).isNotNull();
            String sql = String.join("\n", select.value());
            assertThat(sql).contains("projectIds == null or projectIds.isEmpty()").contains("1 = 0");
        }

        String visibleFactsSql = String.join("\n",
                findMethod(ProjectSpaceMapper.class, "countVisibleFactsByProject").getAnnotation(Select.class).value());
        assertThat(visibleFactsSql).contains("ai_file").contains("FILE_UPLOAD").contains("PRIVATE_COMPANY");

        String blockedFactsSql = String.join("\n",
                findMethod(ProjectSpaceMapper.class, "countBlockedFacts").getAnnotation(Select.class).value());
        assertThat(blockedFactsSql).contains("ai_file").contains("FILE_UPLOAD").contains("deleted_at IS NOT NULL");
    }

    private static Method findMethod(Class<?> clazz, String name) {
        for (Method m : clazz.getDeclaredMethods()) {
            if (m.getName().equals(name)) {
                return m;
            }
        }
        throw new AssertionError("Method not found: " + name);
    }

    private static ProjectFact fact(Long id, Long projectId, String sourceType, String title,
                                    String visibility, Long actorId) {
        ProjectFact f = new ProjectFact();
        f.setId(id);
        f.setProjectId(projectId);
        f.setSourceType(sourceType);
        f.setTitle(title);
        f.setVisibility(visibility);
        f.setActorId(actorId);
        f.setCreatedAt(LocalDateTime.now());
        f.setHappenedAt(LocalDateTime.now());
        return f;
    }
}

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

import com.bu.management.entity.AiFile;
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
import java.time.LocalDateTime;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

/**
 * 项目空间核心服务单测：成员真实读写权限、全类型事实过滤分页、可见性修改校验与 AI 上下文脱敏预览。
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class ProjectSpaceServiceTest {

    private static final Long PROJECT_ID = 101L;
    private static final Long OTHER_PROJECT_ID = 202L;
    private static final Long MEMBER_ID = 10L;
    private static final Long OTHER_MEMBER_ID = 20L;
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
    @DisplayName("全类型事实分页必须先经 ProjectFactPolicy.visible 过滤后再算 total 与切片")
    void listFactsFiltersBeforePagination() {
        when(accessGuard.canRead(MEMBER_ID, PROJECT_ID)).thenReturn(true);

        ProjectFact f1 = fact(1L, PROJECT_ID, "EMAIL", "项目周报邮件", "PROJECT", OTHER_MEMBER_ID);
        ProjectFact f2 = fact(2L, PROJECT_ID, "NOTE", "他人私有笔记", "OWNER", OTHER_MEMBER_ID);
        ProjectFact f3 = fact(3L, PROJECT_ID, "KEY_MATTER", "关键交付节点", "PROJECT", MEMBER_ID);

        when(factMapper.selectList(any())).thenReturn(List.of(f1, f2, f3));
        when(factPolicy.visible(eq(MEMBER_ID), eq(PROJECT_ID), anyList())).thenReturn(List.of(f1, f3));

        ProjectSpaceService.FactPageVO page1 = service.listFacts(MEMBER_ID, PROJECT_ID, null, null, null, 1, 1);
        assertThat(page1.total()).isEqualTo(2L);
        assertThat(page1.list()).extracting(ProjectFact::getId).containsExactly(1L);

        ProjectSpaceService.FactPageVO page2 = service.listFacts(MEMBER_ID, PROJECT_ID, null, null, null, 2, 1);
        assertThat(page2.total()).isEqualTo(2L);
        assertThat(page2.list()).extracting(ProjectFact::getId).containsExactly(3L);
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
                .thenReturn(List.of()) // okFile has no blocking linked facts
                .thenReturn(List.of(privateLinkFact)); // linkedPrivateFile has an OWNER linked fact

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
    @DisplayName("修改可见性：非创建者且非管理者 403、非法值 400、跨项目 factId 404、本人修改成功")
    void updateFactVisibilityEnforcesOwnershipAndValidation() {
        when(accessGuard.canWrite(MEMBER_ID, PROJECT_ID)).thenReturn(true);
        when(accessGuard.isProjectManager(MEMBER_ID, PROJECT_ID)).thenReturn(false);

        // 非法 visibility -> IllegalArgumentException (400)
        assertThatThrownBy(() -> service.updateFactVisibility(MEMBER_ID, PROJECT_ID, 1L, "PUBLIC_ALL"))
                .isInstanceOf(IllegalArgumentException.class);

        // 跨项目 factId -> SpaceNotFoundException (404)
        ProjectFact crossProjectFact = fact(2L, OTHER_PROJECT_ID, "NOTE", "其他项目", "PROJECT", MEMBER_ID);
        when(factMapper.selectById(2L)).thenReturn(crossProjectFact);
        assertThatThrownBy(() -> service.updateFactVisibility(MEMBER_ID, PROJECT_ID, 2L, "OWNER"))
                .isInstanceOf(ProjectSpaceService.SpaceNotFoundException.class);

        // 非创建者且非管理者 -> SpaceForbiddenException (403)
        ProjectFact othersFact = fact(3L, PROJECT_ID, "NOTE", "别人写的", "PROJECT", OTHER_MEMBER_ID);
        when(factMapper.selectById(3L)).thenReturn(othersFact);
        assertThatThrownBy(() -> service.updateFactVisibility(MEMBER_ID, PROJECT_ID, 3L, "OWNER"))
                .isInstanceOf(ProjectSpaceService.SpaceForbiddenException.class);
        verify(factMapper, never()).updateById(any());

        // 创建者本人修改 -> 成功
        ProjectFact ownFact = fact(4L, PROJECT_ID, "NOTE", "自己写的", "PROJECT", MEMBER_ID);
        when(factMapper.selectById(4L)).thenReturn(ownFact);
        ProjectFact updated = service.updateFactVisibility(MEMBER_ID, PROJECT_ID, 4L, "OWNER");
        assertThat(updated.getVisibility()).isEqualTo("OWNER");
        verify(factMapper).updateById(ownFact);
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

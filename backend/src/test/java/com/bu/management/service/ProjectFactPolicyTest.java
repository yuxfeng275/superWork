package com.bu.management.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.when;

import com.bu.management.constant.PositionRoles;
import com.bu.management.entity.AiFile;
import com.bu.management.entity.Project;
import com.bu.management.entity.ProjectFact;
import com.bu.management.entity.SysRole;
import com.bu.management.mapper.AiFileMapper;
import com.bu.management.mapper.ProjectFactMapper;
import com.bu.management.mapper.ProjectMapper;
import java.util.ArrayList;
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
 * 事实准入 / 可见性的单一真源：网页列表与 AI 工具都调这一份。
 *
 * <p>口径依据 docs/fact-intake.md: PROJECT 项目成员可见；PRIVATE_COMPANY 只有本公司的人
 * （canWrite 那一档）；OWNER 仅投递人本人。
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class ProjectFactPolicyTest {

    private static final Long PROJECT_ID = 11L;
    private static final Long MANAGER_ID = 3L;
    private static final Long MEMBER_ID = 5L;
    private static final Long SECOND_MEMBER_ID = 6L;
    private static final Long STRANGER_ID = 7L;
    private static final Long DIRECTOR_ID = 9L;

    @Mock private ProjectMapper projectMapper;
    @Mock private AiFileMapper fileMapper;
    @Mock private ProjectFactMapper factMapper;
    @Mock private DataPermissionService dataPermissionService;
    @Mock private SysRoleService sysRoleService;

    private ProjectFactPolicy policy;

    @BeforeEach
    void setUp() {
        policy = new ProjectFactPolicy(
                new ProjectFactAccessGuard(projectMapper, dataPermissionService, sysRoleService),
                fileMapper, factMapper);

        Project project = new Project();
        project.setId(PROJECT_ID);
        project.setManagerId(MANAGER_ID);
        when(projectMapper.selectById(PROJECT_ID)).thenReturn(project);
        when(projectMapper.selectById(99L)).thenReturn(null);

        // 只有 MEMBER_ID 在 project_member 里
        when(dataPermissionService.isProjectMember(anyLong(), any())).thenAnswer(inv ->
                (MEMBER_ID.equals(inv.<Long>getArgument(0))
                        || SECOND_MEMBER_ID.equals(inv.<Long>getArgument(0)))
                        && PROJECT_ID.equals(inv.<Long>getArgument(1)));

        SysRole directorRole = new SysRole();
        directorRole.setId(1L);
        directorRole.setCode(PositionRoles.DIRECTOR);
        SysRole engineerRole = new SysRole();
        engineerRole.setId(2L);
        engineerRole.setCode(PositionRoles.FULL_STACK_ENGINEER);
        when(sysRoleService.getRolesByUserId(any())).thenAnswer(inv -> {
            Long userId = inv.getArgument(0);
            if (DIRECTOR_ID.equals(userId)) {
                return List.of(directorRole);
            }
            if (STRANGER_ID.equals(userId) || MEMBER_ID.equals(userId)) {
                return List.of(engineerRole);
            }
            return List.of();
        });
        when(sysRoleService.getPermissionCodesByUserId(any())).thenReturn(List.of());
    }

    @Test
    @DisplayName("读准入：非成员读不到也不抛异常，直接空列表")
    void nonMemberGetsEmpty() {
        assertThat(policy.canRead(STRANGER_ID, PROJECT_ID)).isFalse();
        assertThat(policy.visibleOrEmpty(STRANGER_ID, PROJECT_ID, allFacts())).isEmpty();
    }

    @Test
    @DisplayName("读准入：项目成员 / 项目负责人 / 管理角色都通过")
    void memberManagerAdminPass() {
        assertThat(policy.canRead(MEMBER_ID, PROJECT_ID)).isTrue();
        assertThat(policy.canRead(MANAGER_ID, PROJECT_ID)).isTrue();
        assertThat(policy.canRead(DIRECTOR_ID, PROJECT_ID)).isTrue();
        assertThat(policy.canWrite(MEMBER_ID, PROJECT_ID)).isTrue();
    }

    @Test
    @DisplayName("PRIVATE_COMPANY：canWrite 一档可见（成员 / 负责人 / 管理角色），外人不可见")
    void privateCompanyVisibility() {
        assertThat(policy.canSeePrivateCompany(MEMBER_ID, PROJECT_ID)).isTrue();
        assertThat(policy.canSeePrivateCompany(MANAGER_ID, PROJECT_ID)).isTrue();
        assertThat(policy.canSeePrivateCompany(DIRECTOR_ID, PROJECT_ID)).isTrue();
        assertThat(policy.canSeePrivateCompany(STRANGER_ID, PROJECT_ID)).isFalse();
        // 项目不存在：一律不可见
        assertThat(policy.canSeePrivateCompany(MANAGER_ID, 99L)).isFalse();
    }

    @Test
    @DisplayName("成员：看得到 PROJECT + PRIVATE_COMPANY + 自己的 OWNER，看不到别人的 OWNER")
    void memberSeesProjectCompanyAndOwnOwnerFacts() {
        assertThat(policy.visible(MEMBER_ID, PROJECT_ID, allFacts()))
                .extracting(ProjectFact::getId).containsExactly(1L, 2L, 3L);
        assertThat(policy.visibleOrEmpty(MEMBER_ID, PROJECT_ID, allFacts()))
                .extracting(ProjectFact::getId).containsExactly(1L, 2L, 3L);
    }

    @Test
    @DisplayName("项目负责人：看得到 PROJECT + PRIVATE_COMPANY，别人的 OWNER 仍不可见")
    void managerSeesEverythingButOthersOwnerFacts() {
        assertThat(policy.visible(MANAGER_ID, PROJECT_ID, allFacts()))
                .extracting(ProjectFact::getId).containsExactly(1L, 3L);
    }

    @Test
    @DisplayName("外人：即便直接调 visible 也只剩 PROJECT 口径，OWNER 别人的/本人都不漏给他")
    void strangerSeesOnlyProjectFacts() {
        assertThat(policy.visible(STRANGER_ID, PROJECT_ID, allFacts()))
                .extracting(ProjectFact::getId).containsExactly(1L);
    }

    @Test
    @DisplayName("空/null 列表不炸也不多打库")
    void emptyInput() {
        assertThat(policy.visible(MEMBER_ID, PROJECT_ID, List.of())).isEmpty();
        assertThat(policy.visible(MEMBER_ID, PROJECT_ID, null)).isEmpty();
        assertThat(policy.visibleOrEmpty(STRANGER_ID, PROJECT_ID, null)).isEmpty();
    }

    @Test
    @DisplayName("文件事实：文件与事实可见性取交集，OWNER 只认原投递人")
    void fileFactsIntersectFileAndFactVisibility() {
        AiFile own = file(101L, PROJECT_ID, SECOND_MEMBER_ID, null,
                ProjectFactService.VISIBILITY_OWNER);
        AiFile projectFile = file(102L, PROJECT_ID, SECOND_MEMBER_ID, null,
                ProjectFactService.VISIBILITY_PROJECT);
        AiFile companyFile = file(103L, PROJECT_ID, SECOND_MEMBER_ID, null,
                ProjectFactService.VISIBILITY_COMPANY);
        when(fileMapper.selectBatchIds(any())).thenReturn(List.of(own, projectFile, companyFile));

        ProjectFact factProjectOnOwnerFile = fileFact(1L, "file:101", SECOND_MEMBER_ID,
                ProjectFactService.VISIBILITY_PROJECT);
        ProjectFact factOwnerOnProjectFile = fileFact(2L, "file:102", SECOND_MEMBER_ID,
                ProjectFactService.VISIBILITY_OWNER);
        ProjectFact factCompanyOnProjectFile = fileFact(3L, "file:102", SECOND_MEMBER_ID,
                ProjectFactService.VISIBILITY_COMPANY);
        ProjectFact factProjectOnCompanyFile = fileFact(4L, "file:103", SECOND_MEMBER_ID,
                ProjectFactService.VISIBILITY_PROJECT);
        List<ProjectFact> facts = List.of(factProjectOnOwnerFile, factOwnerOnProjectFile,
                factCompanyOnProjectFile, factProjectOnCompanyFile);

        // 同项目普通成员：看不到别人 OWNER，也看不到别人 PRIVATE_COMPANY（缺内外标记保守）
        assertThat(policy.visible(MEMBER_ID, PROJECT_ID, facts)).isEmpty();
        // 原投递人：自己的 OWNER / PRIVATE_COMPANY 都能看，回执范围取文件/事实交集。
        List<ProjectFact> ownerVisible = policy.visible(SECOND_MEMBER_ID, PROJECT_ID, facts);
        assertThat(ownerVisible).extracting(ProjectFact::getId)
                .containsExactly(1L, 2L, 3L, 4L);
        assertThat(ownerVisible).extracting(ProjectFact::getEffectiveVisibility)
                .containsExactly(ProjectFactService.VISIBILITY_OWNER,
                        ProjectFactService.VISIBILITY_OWNER,
                        ProjectFactService.VISIBILITY_COMPANY,
                        ProjectFactService.VISIBILITY_COMPANY);
        assertThat(ownerVisible).extracting(ProjectFact::getFileId)
                .containsExactly(101L, 102L, 102L, 103L);
        // 项目负责人：PRIVATE_COMPANY 可看，别人的 OWNER 仍不可看
        assertThat(policy.visible(MANAGER_ID, PROJECT_ID, facts))
                .extracting(ProjectFact::getId).containsExactly(3L, 4L);
        // 管理角色同理
        assertThat(policy.visible(DIRECTOR_ID, PROJECT_ID, facts))
                .extracting(ProjectFact::getId).containsExactly(3L, 4L);
    }

    @Test
    @DisplayName("文件可见性归一拒绝 accent-insensitive 未知值，并与 SQL 的字节守卫一致")
    void fileVisibilityNormalizationRejectsCollationEquivalents() {
        assertThat(ProjectFactPolicy.normalizeFileVisibility(" project "))
                .isEqualTo(ProjectFactService.VISIBILITY_PROJECT);
        assertThat(ProjectFactPolicy.normalizeFileVisibility("PRIVATE_COMPANY "))
                .isEqualTo(ProjectFactService.VISIBILITY_COMPANY);
        assertThat(ProjectFactPolicy.normalizeFileVisibility("OWNER"))
                .isEqualTo(ProjectFactService.VISIBILITY_OWNER);
        assertThat(ProjectFactPolicy.normalizeFileVisibility("PROJÉCT")).isNull();
        assertThat(ProjectFactPolicy.normalizeFileVisibility("UNKNOWN")).isNull();
        assertThat(ProjectFactPolicy.normalizeFileVisibility("PROJECT\u0001")).isNull();
        assertThat(ProjectFactPolicy.normalizeFileVisibility("PROJECT\t")).isNull();
        assertThat(ProjectFactPolicy.normalizeFileVisibility("PROJEC\u017F")).isNull();
        assertThat(ProjectFactPolicy.normalizeFileVisibility("   "))
                .isEqualTo(ProjectFactService.VISIBILITY_PROJECT);
    }

    @Test
    @DisplayName("文件事实：已删除、跨项目、事实项目不一致都隐藏")
    void deletedOrCrossProjectCanonicalFileIsHidden() {
        AiFile deleted = file(201L, PROJECT_ID, MEMBER_ID,
                java.time.LocalDateTime.now(), ProjectFactService.VISIBILITY_PROJECT);
        AiFile otherProject = file(202L, 12L, MEMBER_ID, null, ProjectFactService.VISIBILITY_PROJECT);
        ProjectFact projectFact = fileFact(1L, "file:201", MEMBER_ID,
                ProjectFactService.VISIBILITY_PROJECT);
        ProjectFact crossFileFact = fileFact(2L, "file:202", MEMBER_ID,
                ProjectFactService.VISIBILITY_PROJECT);
        ProjectFact crossFactProject = fileFact(3L, "file:201", MEMBER_ID,
                ProjectFactService.VISIBILITY_PROJECT);
        crossFactProject.setProjectId(12L);
        when(fileMapper.selectBatchIds(any())).thenReturn(List.of(deleted, otherProject));

        assertThat(policy.visible(MEMBER_ID, PROJECT_ID, List.of(projectFact, crossFileFact,
                crossFactProject))).isEmpty();
    }

    @Test
    @DisplayName("文件来源只认 file:<id> 与完整 file:<projectId>:<sha>，畸形/跨项目引用拒绝")
    void malformedOrCrossProjectFileRefsAreRejected() {
        String sha = "a".repeat(64);
        List<String> badRefs = List.of("", "file:", "file:abc", "file:0", "file:-1",
                "file:1:short", "file:1:" + "a".repeat(63), "file:1:" + "a".repeat(65),
                "file:1:" + "g".repeat(64), "file:1:" + sha + ":extra", "file:12:" + sha);
        List<ProjectFact> facts = new ArrayList<>();
        long id = 1L;
        for (String ref : badRefs) {
            ProjectFact fact = fileFact(id++, ref, MEMBER_ID, ProjectFactService.VISIBILITY_PROJECT);
            facts.add(fact);
        }
        when(fileMapper.selectList(any())).thenReturn(List.of());

        assertThat(policy.visible(MEMBER_ID, PROJECT_ID, facts)).isEmpty();
        assertThat(policy.visibleForNightProject(MEMBER_ID, PROJECT_ID, facts)).isEmpty();
    }

    @Test
    @DisplayName("合法旧引用没有 canonical 行时保留事实口径；新引用仍按文件行校验")
    void legalLegacyRefWithoutCanonicalRowRemainsVisible() {
        String sha = "b".repeat(64);
        ProjectFact legacy = fileFact(1L, "file:11:" + sha, MEMBER_ID,
                ProjectFactService.VISIBILITY_PROJECT);
        when(fileMapper.selectList(any())).thenReturn(List.of());

        assertThat(policy.visible(MEMBER_ID, PROJECT_ID, List.of(legacy)))
                .extracting(ProjectFact::getId).containsExactly(1L);
        assertThat(policy.visible(MEMBER_ID, PROJECT_ID, List.of(legacy)))
                .extracting(ProjectFact::getFileId).containsOnlyNulls();
        assertThat(policy.visibleForNightProject(MEMBER_ID, PROJECT_ID, List.of(legacy)))
                .extracting(ProjectFact::getId).containsExactly(1L);

        ProjectFact missingNew = fileFact(2L, "file:999", MEMBER_ID,
                ProjectFactService.VISIBILITY_PROJECT);
        // 新引用没有 canonical 行：不能凭事实 PROJECT 放行
        assertThat(policy.visible(MEMBER_ID, PROJECT_ID, List.of(missingNew))).isEmpty();
    }

    @Test
    @DisplayName("夜间项目评审只保留 PROJECT/PROJECT 的文件事实，非文件来源不变")
    void nightProjectOnlySharesProjectFileFacts() {
        AiFile projectFile = file(301L, PROJECT_ID, SECOND_MEMBER_ID, null,
                ProjectFactService.VISIBILITY_PROJECT);
        AiFile ownerFile = file(302L, PROJECT_ID, SECOND_MEMBER_ID, null,
                ProjectFactService.VISIBILITY_OWNER);
        AiFile companyFile = file(303L, PROJECT_ID, SECOND_MEMBER_ID, null,
                ProjectFactService.VISIBILITY_COMPANY);
        when(fileMapper.selectBatchIds(any())).thenReturn(List.of(projectFile, ownerFile, companyFile));

        ProjectFact shareable = fileFact(1L, "file:301", SECOND_MEMBER_ID,
                ProjectFactService.VISIBILITY_PROJECT);
        ProjectFact ownerFileFact = fileFact(2L, "file:302", SECOND_MEMBER_ID,
                ProjectFactService.VISIBILITY_PROJECT);
        ProjectFact companyFileFact = fileFact(3L, "file:303", SECOND_MEMBER_ID,
                ProjectFactService.VISIBILITY_PROJECT);
        ProjectFact privateFactOnProjectFile = fileFact(4L, "file:301", SECOND_MEMBER_ID,
                ProjectFactService.VISIBILITY_COMPANY);
        ProjectFact nonFile = fact(5L, ProjectFactService.VISIBILITY_PROJECT, SECOND_MEMBER_ID);

        assertThat(policy.visibleForNightProject(MEMBER_ID, PROJECT_ID,
                List.of(shareable, ownerFileFact, companyFileFact, privateFactOnProjectFile, nonFile)))
                .extracting(ProjectFact::getId).containsExactly(1L, 5L);
    }

    @Test
    @DisplayName("内部无成员身份读取：非文件来源原样保留，文件只保留 PROJECT 交集")
    void internalProjectReadKeepsOtherSourcesAndOnlyShareableFiles() {
        AiFile projectFile = file(401L, PROJECT_ID, SECOND_MEMBER_ID, null,
                ProjectFactService.VISIBILITY_PROJECT);
        AiFile ownerFile = file(402L, PROJECT_ID, SECOND_MEMBER_ID, null,
                ProjectFactService.VISIBILITY_OWNER);
        when(fileMapper.selectBatchIds(any())).thenReturn(List.of(projectFile, ownerFile));

        ProjectFact shareableFile = fileFact(1L, "file:401", SECOND_MEMBER_ID,
                ProjectFactService.VISIBILITY_PROJECT);
        ProjectFact ownerFileFact = fileFact(2L, "file:402", SECOND_MEMBER_ID,
                ProjectFactService.VISIBILITY_PROJECT);
        ProjectFact otherOwnerFact = fact(3L, ProjectFactService.VISIBILITY_OWNER, SECOND_MEMBER_ID);
        ProjectFact companyFact = fact(4L, ProjectFactService.VISIBILITY_COMPANY, SECOND_MEMBER_ID);

        assertThat(policy.visibleProjectShareableFiles(PROJECT_ID,
                List.of(shareableFile, ownerFileFact, otherOwnerFact, companyFact)))
                .extracting(ProjectFact::getId).containsExactly(1L, 3L, 4L);
    }

    @Test
    @DisplayName("同一内容历史与新版事实同时存在：按两者较窄过滤摘要和夜班")
    void legacyAndCanonicalFactsUseNarrowerVisibilityTogether() {
        String sha = "a".repeat(64);
        AiFile file = file(301L, PROJECT_ID, SECOND_MEMBER_ID, null,
                ProjectFactService.VISIBILITY_PROJECT);
        when(fileMapper.selectBatchIds(any())).thenReturn(List.of(file));
        when(fileMapper.selectList(any())).thenReturn(List.of(file));
        ProjectFact current = fileFact(1L, "file:301", SECOND_MEMBER_ID,
                ProjectFactService.VISIBILITY_PROJECT);
        ProjectFact legacy = fileFact(2L, "file:" + PROJECT_ID + ":" + sha, SECOND_MEMBER_ID,
                ProjectFactService.VISIBILITY_OWNER);
        when(factMapper.selectList(any())).thenReturn(List.of(current, legacy));

        // 非原投递人：任一历史事实为 OWNER，新版 PROJECT 事实也不能放行
        assertThat(policy.visible(MEMBER_ID, PROJECT_ID, List.of(current, legacy))).isEmpty();
        // 原投递人：两种事实都看得到，但回执范围被历史 OWNER 收窄。
        List<ProjectFact> ownerVisible = policy.visible(SECOND_MEMBER_ID, PROJECT_ID,
                List.of(current, legacy));
        assertThat(ownerVisible).extracting(ProjectFact::getId).containsExactly(1L, 2L);
        assertThat(ownerVisible).extracting(ProjectFact::getEffectiveVisibility)
                .containsOnly(ProjectFactService.VISIBILITY_OWNER);
        assertThat(ownerVisible).extracting(ProjectFact::getFileId).containsOnly(301L);
        // 夜班：任一不是 PROJECT，整组文件事实都不进项目评审候选
        assertThat(policy.visibleForNightProject(SECOND_MEMBER_ID, PROJECT_ID,
                List.of(current, legacy))).isEmpty();
    }

    /** 1 = PROJECT（外人投的）、2 = OWNER（成员投的）、3 = PRIVATE_COMPANY（成员投的）。 */
    private List<ProjectFact> allFacts() {
        return List.of(
                fact(1L, ProjectFactService.VISIBILITY_PROJECT, STRANGER_ID),
                fact(2L, ProjectFactService.VISIBILITY_OWNER, MEMBER_ID),
                fact(3L, ProjectFactService.VISIBILITY_COMPANY, MEMBER_ID));
    }

    private AiFile file(Long id, Long projectId, Long ownerUserId, java.time.LocalDateTime deletedAt,
            String visibility) {
        AiFile file = new AiFile();
        file.setId(id);
        file.setProjectId(projectId);
        file.setOwnerUserId(ownerUserId);
        file.setDeletedAt(deletedAt);
        file.setSha256("a".repeat(64));
        file.setVisibility(visibility);
        return file;
    }

    private ProjectFact fileFact(Long id, String sourceRef, Long actorId, String visibility) {
        ProjectFact fact = new ProjectFact();
        fact.setId(id);
        fact.setProjectId(PROJECT_ID);
        fact.setSourceType(ProjectFactService.SOURCE_FILE_UPLOAD);
        fact.setSourceRef(sourceRef);
        fact.setActorId(actorId);
        fact.setVisibility(visibility);
        return fact;
    }

    private ProjectFact fact(Long id, String visibility, Long actorId) {
        ProjectFact fact = new ProjectFact();
        fact.setId(id);
        fact.setProjectId(PROJECT_ID);
        fact.setVisibility(visibility);
        fact.setActorId(actorId);
        return fact;
    }
}

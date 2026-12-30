package com.bu.management.orchestration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.bu.management.entity.AiFile;
import com.bu.management.entity.Project;
import com.bu.management.entity.ProjectFact;
import com.bu.management.mapper.ProjectFactMapper;
import com.bu.management.mapper.ProjectMapper;
import com.bu.management.service.AiFileService;
import com.bu.management.service.ProjectFactAccessGuard;
import com.bu.management.service.ProjectFactService;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

/**
 * 项目统一上下文打包器单测：权限拒绝、跨项目与私有事实/文件拦截、溯源锚点与字符预算裁剪。
 */
@ExtendWith(MockitoExtension.class)
class ProjectContextPackagerTest {

    @Mock private ProjectFactAccessGuard accessGuard;
    @Mock private ProjectFactService factService;
    @Mock private AiFileService fileService;
    @Mock private ProjectMapper projectMapper;
    @Mock private ProjectFactMapper factMapper;

    private ProjectContextPackager packager;

    @BeforeEach
    void setUp() {
        packager = new ProjectContextPackager(accessGuard, factService, fileService, projectMapper, factMapper);
    }

    @Test
    @DisplayName("无项目读权限时拒绝打包且不查任何事实或文件")
    void rejectsWhenNoProjectReadAccess() {
        when(accessGuard.canRead(10L, 100L)).thenReturn(false);

        assertThatThrownBy(() -> packager.pack(10L, 100L, "实现功能 A", null))
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("无权读取");

        verifyNoInteractions(factService, fileService, projectMapper);
    }

    @Test
    @DisplayName("显式 factIds 包含跨项目、OWNER 或 PRIVATE_COMPANY 事实时直接拒绝")
    void rejectsInvisibleOrPrivateFactIds() {
        when(accessGuard.canRead(10L, 100L)).thenReturn(true);
        when(projectMapper.selectById(100L)).thenReturn(project(100L, "合拍"));
        when(factService.findVisibleById(10L, 100L, 1L)).thenReturn(fact(1L, 100L, "需求 A", "说明 A", "PROJECT"));
        when(factService.findVisibleById(10L, 100L, 999L)).thenReturn(null);

        assertThatThrownBy(() -> packager.pack(10L, 100L, "实现功能 A", List.of(1L, 999L)))
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("#999");

        when(factService.findVisibleById(10L, 100L, 2L))
                .thenReturn(fact(2L, 100L, "个人会议纪要", "私密", "OWNER"));
        assertThatThrownBy(() -> packager.pack(10L, 100L, "实现功能 A", List.of(2L)))
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("受限可见范围");

        when(factService.findVisibleById(10L, 100L, 3L))
                .thenReturn(fact(3L, 100L, "底价毛利", "内部报价", "PRIVATE_COMPANY"));
        assertThatThrownBy(() -> packager.pack(10L, 100L, "实现功能 A", List.of(3L)))
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("受限可见范围");
    }

    @Test
    @DisplayName("自动打包仅包含项目可共享事实与 PROJECT 级文件，过滤 OWNER/PRIVATE_COMPANY 文件")
    void packsOnlyShareableFactsAndProjectFiles() {
        when(accessGuard.canRead(10L, 100L)).thenReturn(true);
        when(projectMapper.selectById(100L)).thenReturn(project(100L, "合拍"));
        when(factService.queryForNightUsable(eq(10L), eq(100L), any(), any(), eq(20)))
                .thenReturn(List.of(
                        fact(11L, 100L, "接口契约", "返回草稿 MR 链接", "PROJECT"),
                        fact(12L, 100L, "安全约束", "禁止自动合并主分支", "PROJECT")));
        AiFile sharedFile = file(5L, "architecture.md", "PROJECT");
        AiFile ownerFile = file(6L, "salary-private.xlsx", "OWNER");
        AiFile companyFile = file(7L, "internal-margin.pdf", "PRIVATE_COMPANY");
        when(fileService.listProjectShareable(eq(10L), eq(100L), anyInt()))
                .thenReturn(List.of(sharedFile, ownerFile, companyFile));
        when(factMapper.selectList(any())).thenReturn(List.of());

        ProjectContextPackager.ContextBundle bundle = packager.pack(10L, 100L, "接入 LoopForge", null);

        assertThat(bundle.factIds()).containsExactly(11L, 12L);
        assertThat(bundle.factCount()).isEqualTo(2);
        assertThat(bundle.fileIds()).containsExactly(5L);
        assertThat(bundle.fileCount()).isEqualTo(1);
        assertThat(bundle.markdown())
                .contains(ProjectContextPackager.PROMPT_INJECTION_GUARD)
                .contains("[fact:11]")
                .contains("[fact:12]")
                .contains("[file:5] architecture.md")
                .doesNotContain("salary-private.xlsx")
                .doesNotContain("internal-margin.pdf");
    }

    @Test
    @DisplayName("投递箱文件本体为 PROJECT 但关联 FILE_UPLOAD 事实为 OWNER/PRIVATE_COMPANY 时必须过滤")
    void filtersProjectFileWhenAssociatedUploadFactIsRestricted() {
        when(accessGuard.canRead(10L, 100L)).thenReturn(true);
        when(projectMapper.selectById(100L)).thenReturn(project(100L, "合拍"));
        when(factService.queryForNightUsable(eq(10L), eq(100L), any(), any(), eq(20)))
                .thenReturn(List.of(fact(11L, 100L, "公开需求", "摘要", "PROJECT")));
        AiFile ownerLinked = file(8L, "offer-letter.pdf", "PROJECT");
        AiFile companyLinked = file(9L, "cost-sheet.xlsx", "PROJECT");
        AiFile publicFile = file(10L, "readme.md", "PROJECT");
        when(fileService.listProjectShareable(eq(10L), eq(100L), anyInt()))
                .thenReturn(List.of(ownerLinked, companyLinked, publicFile));

        ProjectFact ownerFact = fact(80L, 100L, "offer", "私密", "OWNER");
        ownerFact.setSourceType(ProjectFactService.SOURCE_FILE_UPLOAD);
        ownerFact.setSourceRef("file:8");
        ProjectFact companyFact = fact(90L, 100L, "成本表", "内部", "PRIVATE_COMPANY");
        companyFact.setSourceType(ProjectFactService.SOURCE_FILE_UPLOAD);
        companyFact.setSourceRef("file:9");
        ProjectFact publicFact = fact(100L, 100L, "readme", "公开", "PROJECT");
        publicFact.setSourceType(ProjectFactService.SOURCE_FILE_UPLOAD);
        publicFact.setSourceRef("file:10");

        when(factMapper.selectList(any()))
                .thenReturn(List.of(ownerFact), List.of(companyFact), List.of(publicFact));

        ProjectContextPackager.ContextBundle bundle = packager.pack(10L, 100L, "安全校验", null);

        assertThat(bundle.fileIds()).containsExactly(10L);
        assertThat(bundle.fileCount()).isEqualTo(1);
        assertThat(bundle.markdown())
                .contains("[file:10] readme.md")
                .doesNotContain("offer-letter.pdf")
                .doesNotContain("cost-sheet.xlsx");
    }

    @Test
    @DisplayName("超长事实与总长度严格受预算裁剪（单条 <= 1500、总长 <= 24000）")
    void truncatesFactsAndTotalMarkdownWithinBudget() {
        when(accessGuard.canRead(10L, 100L)).thenReturn(true);
        when(projectMapper.selectById(100L)).thenReturn(project(100L, "合拍"));
        List<ProjectFact> hugeFacts = new ArrayList<>();
        String longBody = "A".repeat(3000);
        for (long i = 1; i <= 30; i++) {
            hugeFacts.add(fact(i, 100L, "事实 " + i, longBody, "PROJECT"));
        }
        when(factService.queryForNightUsable(eq(10L), eq(100L), any(), any(), eq(20)))
                .thenReturn(hugeFacts);
        when(fileService.listProjectShareable(eq(10L), eq(100L), anyInt())).thenReturn(List.of());

        ProjectContextPackager.ContextBundle bundle = packager.pack(10L, 100L, "批量改造", null);

        assertThat(bundle.markdown().length()).isLessThanOrEqualTo(ProjectContextPackager.MAX_TOTAL_CHARS);
        assertThat(bundle.factCount()).isLessThan(30);
        assertThat(bundle.markdown()).contains("[fact:1]");
    }

    private static Project project(Long id, String name) {
        Project p = new Project();
        p.setId(id);
        p.setName(name);
        p.setFullPath("研发/" + name);
        return p;
    }

    private static ProjectFact fact(Long id, Long projectId, String title, String digest, String visibility) {
        ProjectFact f = new ProjectFact();
        f.setId(id);
        f.setProjectId(projectId);
        f.setSourceType("NOTE");
        f.setTitle(title);
        f.setDigest(digest);
        f.setVisibility(visibility);
        return f;
    }

    private static AiFile file(Long id, String filename, String visibility) {
        AiFile f = new AiFile();
        f.setId(id);
        f.setFilename(filename);
        f.setSizeBytes(2048L);
        f.setSource("UPLOAD");
        f.setVisibility(visibility);
        return f;
    }
}

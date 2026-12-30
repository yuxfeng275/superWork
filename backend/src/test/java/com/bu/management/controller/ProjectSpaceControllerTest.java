package com.bu.management.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.bu.management.annotation.RequirePermission;
import com.bu.management.entity.ProjectGitRepo;
import com.bu.management.service.ProjectFactAccessGuard;
import com.bu.management.service.ProjectGitRepoService;
import com.bu.management.service.ProjectSpaceService;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

/**
 * ProjectSpaceController 与 ProjectGitRepoController 读权限守卫 HTTP 状态码契约单测。
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class ProjectSpaceControllerTest {

    private static final Long PROJECT_ID = 101L;
    private static final Long MEMBER_ID = 10L;
    private static final Long STRANGER_ID = 99L;

    @Mock private ProjectSpaceService projectSpaceService;
    @Mock private ProjectGitRepoService projectGitRepoService;
    @Mock private ProjectFactAccessGuard accessGuard;

    private ProjectSpaceController controller;
    private ProjectGitRepoController gitRepoController;

    @BeforeEach
    void setUp() {
        controller = new ProjectSpaceController(projectSpaceService);
        gitRepoController = new ProjectGitRepoController(projectGitRepoService, accessGuard);
    }

    @Test
    @DisplayName("ProjectSpaceController 声明类级 @RequirePermission(project:view)")
    void declaresClassLevelProjectViewPermission() {
        RequirePermission perm = ProjectSpaceController.class.getAnnotation(RequirePermission.class);
        assertThat(perm).isNotNull();
        assertThat(perm.value()).containsExactly("project:view");
    }

    @Test
    @DisplayName("无权限异常映射为真实 HTTP 403，非法参数映射为 400，跨项目映射为 404")
    void mapsDomainExceptionsToRealHttpStatuses() {
        when(projectSpaceService.listFacts(STRANGER_ID, PROJECT_ID, null, null, null, 1, 20))
                .thenThrow(new ProjectSpaceService.SpaceForbiddenException("无权"));
        assertThat(controller.listFacts(PROJECT_ID, null, null, null, 1, 20, STRANGER_ID).getStatusCode())
                .isEqualTo(HttpStatus.FORBIDDEN);

        when(projectSpaceService.contextPreview(STRANGER_ID, PROJECT_ID))
                .thenThrow(new ProjectSpaceService.SpaceForbiddenException("无权"));
        assertThat(controller.contextPreview(PROJECT_ID, STRANGER_ID).getStatusCode())
                .isEqualTo(HttpStatus.FORBIDDEN);

        when(projectSpaceService.syncProject(STRANGER_ID, PROJECT_ID))
                .thenThrow(new ProjectSpaceService.SpaceForbiddenException("无权"));
        assertThat(controller.syncProject(PROJECT_ID, STRANGER_ID).getStatusCode())
                .isEqualTo(HttpStatus.FORBIDDEN);

        when(projectSpaceService.syncProject(MEMBER_ID, PROJECT_ID))
                .thenThrow(new ProjectSpaceService.SpaceRateLimitException("冷却中"));
        assertThat(controller.syncProject(PROJECT_ID, MEMBER_ID).getStatusCode())
                .isEqualTo(HttpStatus.TOO_MANY_REQUESTS);

        when(projectSpaceService.overview(STRANGER_ID, PROJECT_ID))
                .thenThrow(new ProjectSpaceService.SpaceForbiddenException("无权"));
        assertThat(controller.overview(PROJECT_ID, STRANGER_ID).getStatusCode())
                .isEqualTo(HttpStatus.FORBIDDEN);

        when(projectSpaceService.updateFactVisibility(MEMBER_ID, PROJECT_ID, 1L, "BAD"))
                .thenThrow(new IllegalArgumentException("不支持的 visibility"));
        assertThat(controller.updateFactVisibility(
                PROJECT_ID, 1L, new ProjectSpaceController.VisibilityRequest("BAD"), MEMBER_ID).getStatusCode())
                .isEqualTo(HttpStatus.BAD_REQUEST);

        when(projectSpaceService.updateFactVisibility(MEMBER_ID, PROJECT_ID, 2L, "OWNER"))
                .thenThrow(new ProjectSpaceService.SpaceNotFoundException("跨项目"));
        assertThat(controller.updateFactVisibility(
                PROJECT_ID, 2L, new ProjectSpaceController.VisibilityRequest("OWNER"), MEMBER_ID).getStatusCode())
                .isEqualTo(HttpStatus.NOT_FOUND);
    }

    @Test
    @DisplayName("ProjectGitRepoController.list 补齐 accessGuard.canRead 校验：非成员 403，成员 200")
    void gitRepoListEnforcesProjectReadGuard() {
        when(accessGuard.canRead(STRANGER_ID, PROJECT_ID)).thenReturn(false);
        ResponseEntity<?> denied = gitRepoController.list(PROJECT_ID, STRANGER_ID);
        assertThat(denied.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);

        when(accessGuard.canRead(MEMBER_ID, PROJECT_ID)).thenReturn(true);
        ProjectGitRepo repo = new ProjectGitRepo();
        repo.setId(5L);
        repo.setProjectId(PROJECT_ID);
        repo.setName("superWork");
        when(projectGitRepoService.list(PROJECT_ID)).thenReturn(List.of(repo));

        ResponseEntity<?> ok = gitRepoController.list(PROJECT_ID, MEMBER_ID);
        assertThat(ok.getStatusCode()).isEqualTo(HttpStatus.OK);
        verify(projectGitRepoService).list(PROJECT_ID);
    }
}

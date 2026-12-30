package com.bu.management.controller;

import com.bu.management.annotation.RequirePermission;
import com.bu.management.service.ProjectSpaceService;
import com.bu.management.vo.Result;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 独立「项目空间（团队统一上下文）」控制器。
 *
 * <p>类级声明 {@code @RequirePermission({"project:view"})}，并通过 {@link ProjectSpaceService}
 * 对每个项目执行严格的成员读/写准入与可见性过滤。
 */
@Tag(name = "项目空间", description = "团队统一项目上下文空间：项目列表、全来源事实检索、可见性调整、AI 上下文脱敏预览与增量同步")
@RestController
@RequestMapping("/api/project-space")
@RequiredArgsConstructor
@RequirePermission({"project:view"})
public class ProjectSpaceController {

    private final ProjectSpaceService projectSpaceService;

    /** 可见性修改请求体。 */
    public record VisibilityRequest(String visibility) {
    }

    @Operation(summary = "可访问项目空间列表", description = "返回当前用户有读权限的项目列表、真实权限标志与轻量聚合统计")
    @GetMapping("/projects")
    public ResponseEntity<?> listProjects(@RequestAttribute("userId") Long userId) {
        return ResponseEntity.ok(Result.success(projectSpaceService.listProjects(userId)));
    }

    @Operation(summary = "项目全来源事实分页检索", description = "支持来源类型、关键词与可见性筛选，先按 ProjectFactPolicy 过滤后分页")
    @GetMapping("/projects/{projectId}/facts")
    public ResponseEntity<?> listFacts(
            @Parameter(description = "项目ID") @PathVariable Long projectId,
            @Parameter(description = "来源类型，逗号分隔；不传为全部") @RequestParam(required = false) String types,
            @Parameter(description = "关键词搜索") @RequestParam(required = false) String q,
            @Parameter(description = "可见性筛选：PROJECT/OWNER/PRIVATE_COMPANY") @RequestParam(required = false) String visibility,
            @Parameter(description = "页码，默认 1") @RequestParam(required = false, defaultValue = "1") int page,
            @Parameter(description = "每页条数，默认 20，上限 100") @RequestParam(required = false, defaultValue = "20") int pageSize,
            @RequestAttribute("userId") Long userId) {
        try {
            return ResponseEntity.ok(Result.success(
                    projectSpaceService.listFacts(userId, projectId, types, q, visibility, page, pageSize)));
        } catch (ProjectSpaceService.SpaceForbiddenException e) {
            return ResponseEntity.status(403).body(Result.error(403, e.getMessage()));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Result.error(400, e.getMessage()));
        }
    }

    @Operation(summary = "修改事实可见性", description = "仅事实创建者或项目管理者可修改；白名单 PROJECT/OWNER/PRIVATE_COMPANY")
    @PatchMapping("/projects/{projectId}/facts/{factId}/visibility")
    public ResponseEntity<?> updateFactVisibility(
            @Parameter(description = "项目ID") @PathVariable Long projectId,
            @Parameter(description = "事实ID") @PathVariable Long factId,
            @RequestBody(required = false) VisibilityRequest request,
            @RequestAttribute("userId") Long userId) {
        try {
            String visibility = request == null ? null : request.visibility();
            return ResponseEntity.ok(Result.success(
                    projectSpaceService.updateFactVisibility(userId, projectId, factId, visibility)));
        } catch (ProjectSpaceService.SpaceForbiddenException e) {
            return ResponseEntity.status(403).body(Result.error(403, e.getMessage()));
        } catch (ProjectSpaceService.SpaceNotFoundException e) {
            return ResponseEntity.status(404).body(Result.error(404, e.getMessage()));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Result.error(400, e.getMessage()));
        }
    }

    @Operation(summary = "AI 可见上下文脱敏预览", description = "复用 ProjectContextPackager 共享口径，仅展示可共享项与受限拦截计数")
    @GetMapping("/projects/{projectId}/context-preview")
    public ResponseEntity<?> contextPreview(
            @Parameter(description = "项目ID") @PathVariable Long projectId,
            @RequestAttribute("userId") Long userId) {
        try {
            return ResponseEntity.ok(Result.success(projectSpaceService.contextPreview(userId, projectId)));
        } catch (ProjectSpaceService.SpaceForbiddenException e) {
            return ResponseEntity.status(403).body(Result.error(403, e.getMessage()));
        } catch (ProjectSpaceService.SpaceNotFoundException e) {
            return ResponseEntity.status(404).body(Result.error(404, e.getMessage()));
        }
    }

    @Operation(summary = "触发单项目增量事实同步", description = "增量汇入该项目的邮件/大事儿/工作项/会议事实")
    @PostMapping("/projects/{projectId}/sync")
    public ResponseEntity<?> syncProject(
            @Parameter(description = "项目ID") @PathVariable Long projectId,
            @RequestAttribute("userId") Long userId) {
        try {
            return ResponseEntity.ok(Result.success(projectSpaceService.syncProject(userId, projectId)));
        } catch (ProjectSpaceService.SpaceForbiddenException e) {
            return ResponseEntity.status(403).body(Result.error(403, e.getMessage()));
        } catch (ProjectSpaceService.SpaceNotFoundException e) {
            return ResponseEntity.status(404).body(Result.error(404, e.getMessage()));
        } catch (ProjectSpaceService.SpaceRateLimitException e) {
            return ResponseEntity.status(429).body(Result.error(429, e.getMessage()));
        }
    }

    @Operation(summary = "项目空间总览", description = "返回项目信息、成员列表、事实汇总、近期 AI 运行与待评审制品")
    @GetMapping("/projects/{projectId}/overview")
    public ResponseEntity<?> overview(
            @Parameter(description = "项目ID") @PathVariable Long projectId,
            @RequestAttribute("userId") Long userId) {
        try {
            return ResponseEntity.ok(Result.success(projectSpaceService.overview(userId, projectId)));
        } catch (ProjectSpaceService.SpaceForbiddenException e) {
            return ResponseEntity.status(403).body(Result.error(403, e.getMessage()));
        } catch (ProjectSpaceService.SpaceNotFoundException e) {
            return ResponseEntity.status(404).body(Result.error(404, e.getMessage()));
        }
    }
}

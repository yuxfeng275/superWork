package com.bu.management.controller;

import com.bu.management.annotation.RequirePermission;
import com.bu.management.service.DeliveryWorkbenchService;
import com.bu.management.vo.Result;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.util.function.Supplier;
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
 * 独立「需求交付工作台（/delivery & /delivery/:id）」控制器。
 *
 * <p>类级声明 {@code @RequirePermission({"project:view"})}，所有读写、审批、验收与对账均通过
 * {@link DeliveryWorkbenchService} 执行项目准入、乐观锁与硬边界校验。
 */
@Tag(name = "需求交付工作台", description = "单工作事项 7 阶段全生命周期交付：建单、澄清、方案、人工拍板、执行对账、终验收与事实回写")
@RestController
@RequestMapping("/api/deliveries")
@RequiredArgsConstructor
@RequirePermission({"project:view"})
public class DeliveryWorkbenchController {

    private final DeliveryWorkbenchService deliveryService;

    @Operation(summary = "交付事项列表与 KPI 汇总")
    @GetMapping
    public ResponseEntity<?> list(
            @Parameter(description = "项目 ID") @RequestParam(required = false) Long projectId,
            @Parameter(description = "阶段筛选") @RequestParam(required = false) String stage,
            @Parameter(description = "模板筛选") @RequestParam(required = false) String templateCode,
            @Parameter(description = "关键词搜索") @RequestParam(required = false) String q,
            @Parameter(description = "页码") @RequestParam(required = false, defaultValue = "1") int page,
            @Parameter(description = "每页条数") @RequestParam(required = false, defaultValue = "20") int pageSize,
            @RequestAttribute("userId") Long userId) {
        return handle(() -> deliveryService.list(userId, projectId, stage, templateCode, q, page, pageSize));
    }

    @Operation(summary = "新建交付事项草稿")
    @PostMapping
    public ResponseEntity<?> create(
            @RequestBody(required = false) DeliveryWorkbenchService.CreateDeliveryRequest request,
            @RequestAttribute("userId") Long userId) {
        return handle(() -> deliveryService.create(userId, request));
    }

    @Operation(summary = "获取交付事项全生命周期详情")
    @GetMapping("/{id}")
    public ResponseEntity<?> getDetail(
            @PathVariable Long id,
            @RequestAttribute("userId") Long userId) {
        return handle(() -> deliveryService.getDetail(userId, id));
    }

    @Operation(summary = "更新交付事项基础信息、绑定事实或需求规格")
    @PatchMapping("/{id}")
    public ResponseEntity<?> patch(
            @PathVariable Long id,
            @RequestBody(required = false) DeliveryWorkbenchService.PatchDeliveryRequest request,
            @RequestAttribute("userId") Long userId) {
        return handle(() -> deliveryService.patch(userId, id, request));
    }

    @Operation(summary = "发起需求澄清对话")
    @PostMapping("/{id}/clarify")
    public ResponseEntity<?> clarify(
            @PathVariable Long id,
            @RequestBody(required = false) DeliveryWorkbenchService.ClarifyRequest request,
            @RequestAttribute("userId") Long userId) {
        return handle(() -> deliveryService.clarify(userId, id, request));
    }

    @Operation(summary = "冻结规格并生成带来源锚点的方案")
    @PostMapping("/{id}/generate-plan")
    public ResponseEntity<?> generatePlan(
            @PathVariable Long id,
            @RequestBody(required = false) DeliveryWorkbenchService.GeneratePlanRequest request,
            @RequestAttribute("userId") Long userId) {
        return handle(() -> deliveryService.generatePlan(userId, id, request));
    }

    @Operation(summary = "行内微调当前最新方案版本")
    @PatchMapping("/{id}/plan")
    public ResponseEntity<?> updatePlan(
            @PathVariable Long id,
            @RequestBody(required = false) DeliveryWorkbenchService.UpdatePlanRequest request,
            @RequestAttribute("userId") Long userId) {
        return handle(() -> deliveryService.updatePlan(userId, id, request));
    }

    @Operation(summary = "人工拍板闸门（批准执行 / 退回澄清 / 打回改方案）")
    @PostMapping("/{id}/gate")
    public ResponseEntity<?> gate(
            @PathVariable Long id,
            @RequestBody(required = false) DeliveryWorkbenchService.GateDecisionRequest request,
            @RequestAttribute("userId") Long userId) {
        return handle(() -> deliveryService.gate(userId, id, request));
    }

    @Operation(summary = "核对云端执行远端状态（诚实暴露 UNKNOWN，不盲目重跑）")
    @PostMapping("/{id}/reconcile")
    public ResponseEntity<?> reconcile(
            @PathVariable Long id,
            @RequestAttribute("userId") Long userId) {
        return handle(() -> deliveryService.reconcile(userId, id));
    }

    @Operation(summary = "终验收并自动回写项目共享事实（或打回返工）")
    @PostMapping("/{id}/accept")
    public ResponseEntity<?> accept(
            @PathVariable Long id,
            @RequestBody(required = false) DeliveryWorkbenchService.AcceptDeliveryRequest request,
            @RequestAttribute("userId") Long userId) {
        return handle(() -> deliveryService.accept(userId, id, request));
    }

    @Operation(summary = "人工关闭/废弃交付事项")
    @PostMapping("/{id}/close")
    public ResponseEntity<?> close(
            @PathVariable Long id,
            @RequestBody(required = false) DeliveryWorkbenchService.CloseDeliveryRequest request,
            @RequestAttribute("userId") Long userId) {
        return handle(() -> deliveryService.close(userId, id, request));
    }

    private ResponseEntity<?> handle(Supplier<Object> action) {
        try {
            return ResponseEntity.ok(Result.success(action.get()));
        } catch (DeliveryWorkbenchService.DeliveryUnauthorizedException e) {
            return ResponseEntity.status(401).body(Result.error(401, e.getMessage()));
        } catch (DeliveryWorkbenchService.DeliveryForbiddenException | SecurityException e) {
            return ResponseEntity.status(403).body(Result.error(403, e.getMessage()));
        } catch (DeliveryWorkbenchService.DeliveryNotFoundException e) {
            return ResponseEntity.status(404).body(Result.error(404, e.getMessage()));
        } catch (DeliveryWorkbenchService.DeliveryConflictException | IllegalStateException e) {
            return ResponseEntity.status(409).body(Result.error(409, e.getMessage()));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Result.error(400, e.getMessage()));
        }
    }
}

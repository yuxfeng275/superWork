package com.bu.management.controller;

import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.bu.management.annotation.RequirePermission;
import com.bu.management.dto.QuotationDiscountDecisionRequest;
import com.bu.management.dto.QuotationGenerateRequest;
import com.bu.management.dto.QuotationStatusRequest;
import com.bu.management.dto.QuotationUpdateRequest;
import com.bu.management.entity.QuotationApprovalLog;
import com.bu.management.entity.QuotationBrandScope;
import com.bu.management.entity.QuotationDiscountRequest;
import com.bu.management.entity.QuotationVariant;
import com.bu.management.entity.User;
import com.bu.management.exception.ForbiddenOperationException;
import com.bu.management.mapper.UserMapper;
import com.bu.management.service.QuotationDiscountService;
import com.bu.management.service.QuotationRepriceService;
import com.bu.management.service.QuotationService;
import com.bu.management.service.QuotationWorkflowService;
import com.bu.management.service.SysRoleService;
import com.bu.management.vo.QuotationListVO;
import com.bu.management.vo.QuotationPricingResult;
import com.bu.management.vo.QuotationVO;
import com.bu.management.vo.Result;
import com.bu.management.util.QuotationExportHandler;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.util.StringUtils;
import org.springframework.web.bind.annotation.*;

import java.io.IOException;
import java.util.List;

@RestController
@RequestMapping("/api/quotations")
@RequiredArgsConstructor
public class QuotationController {
    private final QuotationService service;
    private final QuotationWorkflowService workflowService;
    private final QuotationDiscountService discountService;
    private final QuotationRepriceService repriceService;
    private final QuotationExportHandler exportHandler;
    private final UserMapper userMapper;
    private final SysRoleService sysRoleService;

    @GetMapping
    @RequirePermission({"quotation:view", "quotation:edit", "quotation:approve"})
    public Result<Page<QuotationListVO>> list(
            @RequestParam(required = false) String keyword,
            @RequestParam(required = false) String status,
            @RequestParam(required = false) String customerName,
            @RequestParam(required = false) Long opportunityId,
            @RequestParam(required = false) Boolean dueSoon,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int size) {
        return Result.success(service.listQuotations(keyword, status, customerName, opportunityId, dueSoon, page, size));
    }

    @GetMapping("/{id}")
    @RequirePermission({"quotation:view", "quotation:edit", "quotation:approve"})
    public Result<QuotationVO> get(@PathVariable Long id) {
        return Result.success(service.getQuotationDetail(id));
    }

    @PostMapping("/generate")
    @RequirePermission({"quotation:edit", "quotation:approve"})
    public Result<QuotationVO> generate(@RequestBody QuotationGenerateRequest request) {
        return Result.success(service.generateQuotation(request));
    }

    /** 试算：前端报价编辑器实时汇总，不落库。 */
    @PostMapping("/preview")
    @RequirePermission({"quotation:view", "quotation:edit", "quotation:approve"})
    public Result<QuotationPricingResult> preview(@RequestBody QuotationGenerateRequest request) {
        return Result.success(service.preview(request.getPolicyId(), request.getLineItemOverrides(),
                request.getOpportunityId()));
    }

    @PutMapping("/{id}")
    @RequirePermission({"quotation:edit", "quotation:approve"})
    public Result<QuotationVO> update(@PathVariable Long id, @RequestBody QuotationUpdateRequest request) {
        return Result.success(service.updateQuotation(id, request));
    }

    @PutMapping("/{id}/status")
    @RequirePermission({"quotation:edit", "quotation:approve"})
    public Result<Void> updateStatus(@PathVariable Long id,
                                     @RequestBody QuotationStatusRequest request,
                                     @RequestAttribute("userId") Long userId) {
        if (request != null && request.getStatus() != null
                && "APPROVED".equalsIgnoreCase(request.getStatus().strip())) {
            List<String> permissions = sysRoleService.getPermissionCodesByUserId(userId);
            if (permissions == null || !permissions.contains("quotation:approve")) {
                throw new ForbiddenOperationException("当前账号无权审批通过报价单（需要 quotation:approve 权限）");
            }
        }
        String operator = resolveOperatorName(userId);
        workflowService.transition(id, request.getStatus(), operator, request.getComment());
        return Result.success();
    }

    @DeleteMapping("/{id}")
    @RequirePermission({"quotation:edit", "quotation:approve"})
    public Result<Void> delete(@PathVariable Long id) {
        service.deleteQuotation(id);
        return Result.success();
    }

    // ===== 方案 / 版本 =====

    @PostMapping("/{id}/versions")
    @RequirePermission({"quotation:edit", "quotation:approve"})
    public Result<QuotationVO> createVersion(@PathVariable Long id) {
        return Result.success(service.createVersion(id));
    }

    @PostMapping("/{id}/variants")
    @RequirePermission({"quotation:edit", "quotation:approve"})
    public Result<QuotationVO> createVariant(@PathVariable Long id,
                                             @RequestParam(required = false) String name,
                                             @RequestParam(required = false) String description) {
        return Result.success(service.createVariant(id, name, description));
    }

    @GetMapping("/variants")
    @RequirePermission({"quotation:view", "quotation:edit", "quotation:approve"})
    public Result<List<QuotationVariant>> listVariants(@RequestParam Long opportunityId) {
        return Result.success(service.listVariants(opportunityId));
    }

    @PutMapping("/{id}/preferred")
    @RequirePermission({"quotation:edit", "quotation:approve"})
    public Result<Void> setPreferred(@PathVariable Long id) {
        service.setPreferred(id);
        return Result.success();
    }

    @PutMapping("/{id}/brand-scopes")
    @RequirePermission({"quotation:edit", "quotation:approve"})
    public Result<Void> replaceBrandScopes(@PathVariable Long id, @RequestBody List<QuotationBrandScope> scopes) {
        service.replaceBrandScopes(id, scopes);
        return Result.success();
    }

    // ===== 审批 =====

    @GetMapping("/{id}/approvals")
    @RequirePermission({"quotation:view", "quotation:edit", "quotation:approve"})
    public Result<List<QuotationApprovalLog>> approvals(@PathVariable Long id) {
        return Result.success(workflowService.history(id));
    }

    @PostMapping("/{id}/discount-requests")
    @RequirePermission({"quotation:edit", "quotation:approve"})
    public Result<QuotationDiscountRequest> requestDiscount(@PathVariable Long id,
                                                            @RequestBody QuotationDiscountDecisionRequest request,
                                                            @RequestAttribute("userId") Long userId) {
        String requestedBy = resolveOperatorName(userId);
        return Result.success(discountService.request(id, request, requestedBy));
    }

    @GetMapping("/discount-requests")
    @RequirePermission({"quotation:view", "quotation:edit", "quotation:approve"})
    public Result<List<QuotationDiscountRequest>> listDiscountRequests(@RequestParam(required = false) String status) {
        return Result.success(discountService.list(status));
    }

    @PutMapping("/discount-requests/{requestId}")
    @RequirePermission("quotation:approve")
    public Result<QuotationDiscountRequest> decideDiscount(@PathVariable Long requestId,
                                                           @RequestBody QuotationDiscountDecisionRequest request,
                                                           @RequestAttribute("userId") Long userId) {
        String approver = resolveOperatorName(userId);
        return Result.success(discountService.decide(requestId, request, approver));
    }

    /** 存量报价单按新定价规则重算；dryRun=true 只返回会变化的报价单 ID。 */
    @PostMapping("/reprice")
    @RequirePermission("quotation:approve")
    public Result<List<Long>> reprice(@RequestParam(defaultValue = "false") boolean includeSent,
                                      @RequestParam(defaultValue = "true") boolean dryRun) {
        return Result.success(repriceService.repriceAll(includeSent, dryRun));
    }

    @GetMapping("/{id}/export")
    @RequirePermission({"quotation:view", "quotation:edit", "quotation:approve"})
    public ResponseEntity<byte[]> export(@PathVariable Long id) throws IOException {
        return exportHandler.export(id);
    }

    /** 服务端解析当前登录用户真实姓名/用户名，不信任客户端传入的 operator/approver/requestedBy。 */
    private String resolveOperatorName(Long userId) {
        User user = userId == null ? null : userMapper.selectById(userId);
        if (user == null) {
            throw new IllegalArgumentException("当前登录用户不存在");
        }
        return StringUtils.hasText(user.getRealName()) ? user.getRealName() : user.getUsername();
    }
}

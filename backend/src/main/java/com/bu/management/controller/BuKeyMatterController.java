package com.bu.management.controller;

import com.bu.management.annotation.RequirePermission;
import com.bu.management.dto.BuKeyMatterRequest;
import com.bu.management.dto.BuKeyMatterWeeklyUpdateRequest;
import com.bu.management.entity.BuKeyMatter;
import com.bu.management.entity.BuKeyMatterWeeklyUpdate;
import com.bu.management.service.BuKeyMatterAccessService;
import com.bu.management.service.BuKeyMatterReminderService;
import com.bu.management.service.BuKeyMatterService;
import com.bu.management.vo.BuKeyMatterAccessView;
import com.bu.management.vo.BuKeyMatterView;
import com.bu.management.vo.Result;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;

@Tag(name = "大事儿管理", description = "维护BU重点事项、每周进展和周会视图")
@RestController
@RequestMapping("/api/key-matters")
@RequiredArgsConstructor
public class BuKeyMatterController {

    private final BuKeyMatterService service;
    private final BuKeyMatterAccessService accessService;
    private final BuKeyMatterReminderService reminderService;

    @GetMapping("/access")
    @RequirePermission({"bu:key-matter:view", "bu:key-matter:feedback", "bu:key-matter:manage"})
    @Operation(summary = "查询当前用户大事儿访问能力")
    public Result<BuKeyMatterAccessView> access(
            @RequestAttribute("userId") Long userId,
            @RequestAttribute("username") String username) {
        return Result.success(accessService.resolveAccess(userId, username));
    }

    @GetMapping("/my-deadline-reminders")
    @RequirePermission({"bu:key-matter:view", "bu:key-matter:feedback", "bu:key-matter:manage"})
    @Operation(summary = "查询当前用户负责的大事儿到期与逾期站内提醒")
    public Result<BuKeyMatterService.MyDeadlineReminderView> myDeadlineReminders(
            @RequestAttribute("userId") Long userId,
            @RequestAttribute("username") String username) {
        return Result.success(service.getMyDeadlineReminders(userId, username));
    }

    @GetMapping
    @RequirePermission({"bu:key-matter:view", "bu:key-matter:manage"})
    @Operation(summary = "查询大事儿台账")
    public Result<List<BuKeyMatterView>> list(
            @RequestParam(required = false) String keyword,
            @RequestParam(required = false) String status,
            @RequestParam(required = false) List<String> statuses,
            @RequestParam(required = false) String priority,
            @RequestParam(required = false) Long ownerId,
            @RequestParam(required = false) Long projectId,
            @RequestParam(required = false) String sortBy,
            @RequestParam(required = false) String sortDir,
            @RequestAttribute("userId") Long userId,
            @RequestAttribute("username") String username) {
        accessService.requireReadAccess(userId, username);
        List<String> resolvedStatuses = BuKeyMatterService.parseStatuses(status, statuses);
        return Result.success(service.list(keyword, resolvedStatuses, priority, ownerId, projectId, sortBy, sortDir));
    }

    @GetMapping("/reminder-config")
    @RequirePermission({"bu:key-matter:manage"})
    @Operation(summary = "查询大事儿到期企微群提醒配置与最近记录")
    public Result<BuKeyMatterReminderService.ReminderConfigView> getReminderConfig(
            @RequestAttribute("userId") Long userId,
            @RequestAttribute("username") String username) {
        accessService.requireManageAll(userId, username);
        return Result.success(reminderService.getConfig());
    }

    @PutMapping("/reminder-config")
    @RequirePermission({"bu:key-matter:manage"})
    @Operation(summary = "保存大事儿到期企微群提醒配置")
    public Result<BuKeyMatterReminderService.ReminderConfigView> saveReminderConfig(
            @RequestBody BuKeyMatterReminderService.ReminderConfigRequest request,
            @RequestAttribute("userId") Long userId,
            @RequestAttribute("username") String username) {
        accessService.requireManageAll(userId, username);
        return Result.success(reminderService.saveConfig(request, userId));
    }

    @PostMapping("/reminder-config/test")
    @RequirePermission({"bu:key-matter:manage"})
    @Operation(summary = "发送大事儿到期提醒测试消息到企微群")
    public Result<Void> testReminderWebhook(
            @RequestBody(required = false) Map<String, String> body,
            @RequestAttribute("userId") Long userId,
            @RequestAttribute("username") String username) {
        accessService.requireManageAll(userId, username);
        String webhookUrl = body == null ? null : body.get("webhookUrl");
        reminderService.sendTestMessage(webhookUrl);
        return Result.success();
    }

    @PostMapping("/reminder-config/trigger")
    @RequirePermission({"bu:key-matter:manage"})
    @Operation(summary = "立即执行一次大事儿到期提醒扫描")
    public Result<BuKeyMatterReminderService.ReminderRunResult> triggerReminderNow(
            @RequestAttribute("userId") Long userId,
            @RequestAttribute("username") String username) {
        accessService.requireManageAll(userId, username);
        return Result.success(reminderService.triggerNow());
    }

    @GetMapping("/meeting")
    @RequirePermission({"bu:key-matter:view", "bu:key-matter:manage"})
    @Operation(summary = "查询指定周的周会视图")
    public Result<List<BuKeyMatterView>> meeting(
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate weekStartDate,
            @RequestAttribute("userId") Long userId,
            @RequestAttribute("username") String username) {
        accessService.requireReadAccess(userId, username);
        return Result.success(service.meeting(weekStartDate));
    }

    @GetMapping("/{id}")
    @RequirePermission({"bu:key-matter:view", "bu:key-matter:manage"})
    @Operation(summary = "查询大事儿详情")
    public Result<BuKeyMatterView> get(@PathVariable Long id,
                                       @RequestAttribute("userId") Long userId,
                                       @RequestAttribute("username") String username) {
        accessService.requireReadAccess(userId, username);
        return Result.success(service.get(id));
    }

    @PostMapping
    @RequirePermission({"bu:key-matter:feedback", "bu:key-matter:manage"})
    @Operation(summary = "创建大事儿")
    public Result<BuKeyMatter> create(@RequestBody BuKeyMatterRequest request,
                                      @RequestAttribute("userId") Long userId,
                                      @RequestAttribute("username") String username) {
        return Result.success(service.create(request, userId, username));
    }

    @PutMapping("/{id}")
    @RequirePermission({"bu:key-matter:feedback", "bu:key-matter:manage"})
    @Operation(summary = "更新大事儿")
    public Result<BuKeyMatter> update(@PathVariable Long id,
                                      @RequestBody BuKeyMatterRequest request,
                                      @RequestAttribute("userId") Long userId,
                                      @RequestAttribute("username") String username) {
        return Result.success(service.update(id, request, userId, username));
    }

    @GetMapping("/deleted")
    @RequirePermission({"bu:key-matter:view", "bu:key-matter:manage"})
    @Operation(summary = "查询已删除大事儿留痕记录")
    public Result<List<BuKeyMatterService.DeletedMatterView>> listDeleted(
            @RequestAttribute("userId") Long userId,
            @RequestAttribute("username") String username) {
        accessService.requireReadAccess(userId, username);
        return Result.success(service.listDeleted());
    }

    @DeleteMapping("/{id}")
    @RequirePermission({"bu:key-matter:view", "bu:key-matter:feedback", "bu:key-matter:manage"})
    @Operation(summary = "删除大事儿（创建人或管理员，软删除留痕）")
    public Result<Void> delete(@PathVariable Long id,
                               @RequestParam(required = false) String reason,
                               @RequestAttribute("userId") Long userId,
                               @RequestAttribute("username") String username) {
        service.delete(id, reason, userId, username);
        return Result.success();
    }

    @PutMapping("/{id}/weekly-updates/{weekStartDate}")
    @RequirePermission({"bu:key-matter:feedback", "bu:key-matter:manage"})
    @Operation(summary = "新增或更新指定周进展")
    public Result<BuKeyMatterWeeklyUpdate> upsertWeeklyUpdate(
            @PathVariable Long id,
            @PathVariable @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate weekStartDate,
            @RequestBody BuKeyMatterWeeklyUpdateRequest request,
            @RequestAttribute("userId") Long userId,
            @RequestAttribute("username") String username) {
        return Result.success(service.upsertWeeklyUpdate(id, weekStartDate, request, userId, username));
    }

    @DeleteMapping("/{id}/weekly-updates/{weekStartDate}")
    @RequirePermission({"bu:key-matter:feedback", "bu:key-matter:manage"})
    @Operation(summary = "删除指定周进展")
    public Result<Void> deleteWeeklyUpdate(
            @PathVariable Long id,
            @PathVariable @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate weekStartDate,
            @RequestAttribute("userId") Long userId,
            @RequestAttribute("username") String username) {
        service.deleteWeeklyUpdate(id, weekStartDate, userId, username);
        return Result.success();
    }
}

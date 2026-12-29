package com.bu.management.controller;

import com.bu.management.annotation.RequirePermission;
import com.bu.management.entity.DataSyncLog;
import com.bu.management.sync.SyncOrchestrator;
import com.bu.management.sync.collector.WorktimeFullSyncCollector;
import com.bu.management.vo.Result;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@Tag(name = "工时系统集成", description = "工时系统（worktime）手动数据同步")
@RestController
@RequestMapping("/api/worktime")
@RequiredArgsConstructor
@RequirePermission({"kpi:manage"})
public class WorktimeIntegrationController {

    private final SyncOrchestrator syncOrchestrator;

    // ==================== 手动同步 ====================

    @PostMapping("/sync")
    @Operation(summary = "一键同步工时系统：合同明细 + 工时/成本 + 业务线利润月报（month=YYYY-MM 可强制某月）")
    public Result<List<DataSyncLog>> sync(@RequestParam(required = false) String month,
                                          @RequestAttribute("userId") Long userId) {
        return Result.success("工时系统同步完成",
                syncOrchestrator.run(WorktimeFullSyncCollector.TASK_CODE, month, "manual", userId));
    }
}

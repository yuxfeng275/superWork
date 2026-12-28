package com.bu.management.service;

import com.bu.management.config.ScheduledTaskLock;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 每个自然日 07:30（上海时间）检查并推送当天晨报（一人一条）。
 *
 * <p>cron 每天触发、由既有工作日历决定是否真正推送：工作日正常发；
 * 周末/法定休假行跳过；周末补班行按工作日发。这样周五夜间产出的周一晨报
 * 能在周一接棒，而不是被宿主时区或 MON-FRI cron 漏掉。当天正常分发后，
 * 再补最近一段休息段内已核准但未送达的夜间晨报。
 *
 * <p>关闭开关：project.brief.push-enabled=false；时间：project.brief.push-cron。
 */
@Slf4j
@Component
public class ProjectBriefPushScheduler {

    private final ProjectBriefPushService pushService;

    private final ProjectBriefCarryoverService carryoverService;

    private final WorklogComplianceService worklogComplianceService;

    private final Clock clock;

    private final ScheduledTaskLock scheduledTaskLock;

    @Value("${project.brief.push-enabled:true}")
    private boolean enabled;

    public ProjectBriefPushScheduler(
            ProjectBriefPushService pushService,
            ProjectBriefCarryoverService carryoverService,
            WorklogComplianceService worklogComplianceService,
            Clock clock) {
        this(pushService, carryoverService, worklogComplianceService, clock, ScheduledTaskLock.noop());
    }

    @Autowired
    public ProjectBriefPushScheduler(
            ProjectBriefPushService pushService,
            ProjectBriefCarryoverService carryoverService,
            WorklogComplianceService worklogComplianceService,
            Clock clock,
            ScheduledTaskLock scheduledTaskLock) {
        this.pushService = pushService;
        this.carryoverService = carryoverService;
        this.worklogComplianceService = worklogComplianceService;
        this.clock = clock;
        this.scheduledTaskLock = scheduledTaskLock;
    }

    @Scheduled(cron = "${project.brief.push-cron:0 30 7 * * *}",
            zone = "${project.brief.push-zone:Asia/Shanghai}")
    public void pushMorningBriefs() {
        if (!enabled) {
            return;
        }
        ScheduledTaskLock.run(scheduledTaskLock, "project.brief.morning-push", Duration.ofMinutes(15), () -> {
            try {
                LocalDate today = LocalDate.now(clock);
                if (!worklogComplianceService.isWorkday(today)) {
                    log.info("今天不是工作日，跳过晨报推送：{}", today);
                    return;
                }
                int sent = pushService.pushDate(today);
                sent += carryoverService.pushCarriedOver(today);
                if (sent > 0) {
                    log.info("晨报已推送 {} 人", sent);
                }
            } catch (Exception e) {
                log.error("晨报推送失败", e);
            }
        });
    }
}

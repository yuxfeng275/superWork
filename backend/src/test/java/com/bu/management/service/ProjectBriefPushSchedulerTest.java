package com.bu.management.service;

import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.test.util.ReflectionTestUtils;

/** 07:30 推送按上海日期和既有工作日历接棒，不跟宿主 UTC 漂移。 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class ProjectBriefPushSchedulerTest {

    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    private static final LocalDate FRIDAY = LocalDate.of(2026, 12, 4);

    @Mock private ProjectBriefPushService pushService;
    @Mock private ProjectBriefCarryoverService carryoverService;
    @Mock private WorklogComplianceService worklogComplianceService;

    @Test
    @DisplayName("宿主仍是周四 UTC 23:30 时，上海周五 07:30 推送周五晨报")
    void usesShanghaiDateNotHostUtcDate() {
        ProjectBriefPushScheduler scheduler =
                schedulerAt("2026-12-03T23:30:00Z");
        when(worklogComplianceService.isWorkday(FRIDAY)).thenReturn(true);

        scheduler.pushMorningBriefs();

        verify(pushService).pushDate(FRIDAY);
        verify(carryoverService).pushCarriedOver(FRIDAY);
    }

    @Test
    @DisplayName("普通周六：不推送，也不按失败处理")
    void weekendSkipsPush() {
        LocalDate saturday = LocalDate.of(2026, 12, 5);
        ProjectBriefPushScheduler scheduler = schedulerAt("2026-12-04T23:30:00Z");
        when(worklogComplianceService.isWorkday(saturday)).thenReturn(false);

        scheduler.pushMorningBriefs();

        verify(pushService, never()).pushDate(saturday);
        verify(carryoverService, never()).pushCarriedOver(saturday);
    }

    @Test
    @DisplayName("周末补班行：周六照常推送当天晨报")
    void weekendMakeupStillPushes() {
        LocalDate saturdayMakeup = LocalDate.of(2026, 12, 5);
        ProjectBriefPushScheduler scheduler = schedulerAt("2026-12-04T23:30:00Z");
        when(worklogComplianceService.isWorkday(saturdayMakeup)).thenReturn(true);

        scheduler.pushMorningBriefs();

        verify(pushService).pushDate(saturdayMakeup);
        verify(carryoverService).pushCarriedOver(saturdayMakeup);
    }

    @Test
    @DisplayName("工作日休假行：不推送")
    void holidaySkipsPush() {
        ProjectBriefPushScheduler scheduler = schedulerAt("2026-12-03T23:30:00Z");
        when(worklogComplianceService.isWorkday(FRIDAY)).thenReturn(false);

        scheduler.pushMorningBriefs();

        verify(pushService, never()).pushDate(FRIDAY);
        verify(carryoverService, never()).pushCarriedOver(FRIDAY);
    }

    @Test
    @DisplayName("推送开关关闭：连工作日历都不查")
    void disabledSwitchDoesNothing() {
        ProjectBriefPushScheduler scheduler = schedulerAt("2026-12-04T23:30:00Z");
        ReflectionTestUtils.setField(scheduler, "enabled", false);

        scheduler.pushMorningBriefs();

        verify(pushService, never()).pushDate(org.mockito.ArgumentMatchers.any());
        verify(carryoverService, never()).pushCarriedOver(org.mockito.ArgumentMatchers.any());
        verify(worklogComplianceService, never()).isWorkday(org.mockito.ArgumentMatchers.any());
    }

    private ProjectBriefPushScheduler schedulerAt(String instant) {
        Clock clock = Clock.fixed(Instant.parse(instant), SHANGHAI);
        ProjectBriefPushScheduler scheduler = new ProjectBriefPushScheduler(
                pushService, carryoverService, worklogComplianceService, clock);
        ReflectionTestUtils.setField(scheduler, "enabled", true);
        return scheduler;
    }
}

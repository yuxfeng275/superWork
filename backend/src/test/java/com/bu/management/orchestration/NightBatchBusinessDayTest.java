package com.bu.management.orchestration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.bu.management.entity.AiRun;
import com.bu.management.mapper.AiArtifactMapper;
import com.bu.management.mapper.AiBriefMapper;
import com.bu.management.mapper.AiInvocationMapper;
import com.bu.management.mapper.AiRunNodeMapper;
import com.bu.management.mapper.ProjectMapper;
import com.bu.management.service.AutomationRunService;
import com.bu.management.service.ProjectFactService;
import com.bu.management.service.WorklogComplianceService;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

/**
 * 定时夜间批的业务日：只认本次计划夜晚，跨午夜有明确窗口，不无限向前找工作日。
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class NightBatchBusinessDayTest {

    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    private static final LocalDate FRIDAY = LocalDate.of(2026, 12, 4);
    private static final LocalDate MONDAY = LocalDate.of(2026, 12, 7);

    @Mock private AiRunService runService;
    @Mock private AiRunNodeMapper nodeMapper;
    @Mock private ProjectFactService factService;
    @Mock private AutomationRunService automationRunService;
    @Mock private AiArtifactMapper artifactMapper;
    @Mock private AiBriefMapper briefMapper;
    @Mock private AiInvocationMapper invocationMapper;
    @Mock private ProjectMapper projectMapper;
    @Mock private AiGateService gateService;
    @Mock private WorklogComplianceService worklogComplianceService;
    @Mock private NightBriefDateStore nightBriefDateStore;

    @BeforeEach
    void setUp() {
        when(worklogComplianceService.isWorkday(any())).thenReturn(false);
        when(worklogComplianceService.isWorkday(FRIDAY)).thenReturn(true);
        when(worklogComplianceService.isWorkday(MONDAY)).thenReturn(true);
        AiRun run = new AiRun();
        run.setId(9L);
        run.setProjectId(1L);
        run.setOwnerUserId(7L);
        run.setStatus(RunStatus.SUCCEEDED.name());
        run.setEpoch(1);
        when(runService.createOrGet(any())).thenReturn(run);
    }

    @Test
    @DisplayName("普通工作日 22:00：业务日就是当天")
    void normalWeekdayAnchorsSameDay() {
        AiRun result = serviceAt("2026-12-04T22:00:00+08:00")
                .run(7L, 1L, null, "AUTOLOOP");

        assertThat(result.getStatus()).isEqualTo(RunStatus.SUCCEEDED.name());
        assertThat(createdBizDates()).containsExactly(FRIDAY);
    }

    @Test
    @DisplayName("周六凌晨承接周五：跨午夜默认锚定前一自然日")
    void saturdayEarlyMorningTakesOverFriday() {
        serviceAt("2026-12-05T00:30:00+08:00").run(7L, 1L, null, "AUTOLOOP");

        assertThat(createdBizDates()).containsExactly(FRIDAY);
    }

    @Test
    @DisplayName("06:59 仍在夜间交接窗口内：承接周五")
    void beforeSevenStillTakesOverFriday() {
        serviceAt("2026-12-05T06:59:00+08:00").run(7L, 1L, null, "AUTOLOOP");

        assertThat(createdBizDates()).containsExactly(FRIDAY);
    }

    @Test
    @DisplayName("周一凌晨遇到上周五陈旧规则：前一自然日周日休息，明确跳过而不是回退到周五")
    void mondayEarlyMorningDoesNotFallBackToFriday() {
        NightBatchService service = serviceAt("2026-12-07T00:30:00+08:00");

        assertThatThrownBy(() -> service.run(7L, 1L, null, "AUTOLOOP"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("不是工作日")
                .hasMessageContaining("2026-12-06");
        verify(runService, never()).createOrGet(any());
        verify(runService, never()).claimForExecution(any(), any(), any(), any());
    }

    @Test
    @DisplayName("07:00 起离开夜间窗口：明确跳过，不把晚到触发改写成前一晚")
    void outsideNightWindowRejected() {
        NightBatchService service = serviceAt("2026-12-07T07:00:00+08:00");

        assertThatThrownBy(() -> service.run(7L, 1L, null, "AUTOLOOP"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("不在夜间批窗口");
        verify(runService, never()).createOrGet(any());
        verify(runService, never()).claimForExecution(any(), any(), any(), any());
    }

    @Test
    @DisplayName("工作日休假行：22:00 不发起新的夜间批")
    void holidayRowSkipsNightBatch() {
        when(worklogComplianceService.isWorkday(LocalDate.of(2026, 12, 3))).thenReturn(false);
        NightBatchService service = serviceAt("2026-12-03T22:00:00+08:00");

        assertThatThrownBy(() -> service.run(7L, 1L, null, "AUTOLOOP"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("不是工作日");
        verify(runService, never()).createOrGet(any());
        verify(runService, never()).claimForExecution(any(), any(), any(), any());
    }

    @Test
    @DisplayName("白天手工无日期：用上海今天；与同项目同成员 22:00 定时输入保持同一 run 键")
    void manualDaytimeAndScheduledNightShareSameInputKey() {
        serviceAt("2026-12-04T10:00:00+08:00").run(7L, 1L, null, "API");
        serviceAt("2026-12-04T22:00:00+08:00").run(7L, 1L, null, "AUTOLOOP");

        ArgumentCaptor<AiRunService.CreateRun> captor =
                ArgumentCaptor.forClass(AiRunService.CreateRun.class);
        verify(runService, times(2)).createOrGet(captor.capture());
        AiRunService.CreateRun manual = captor.getAllValues().get(0);
        AiRunService.CreateRun scheduled = captor.getAllValues().get(1);
        assertThat(manual.bizDate()).isEqualTo(FRIDAY);
        assertThat(scheduled.bizDate()).isEqualTo(FRIDAY);
        assertThat(manual.kind()).isEqualTo(scheduled.kind());
        assertThat(manual.projectId()).isEqualTo(scheduled.projectId());
        assertThat(manual.ownerUserId()).isEqualTo(scheduled.ownerUserId());
    }

    @Test
    @DisplayName("手工午夜无日期：仍取上海今天，不按定时规则回退到前一晚")
    void manualMidnightUsesShanghaiToday() {
        serviceAt("2026-12-07T00:30:00+08:00").run(7L, 1L, null, "API");

        assertThat(createdBizDates()).containsExactly(MONDAY);
        verify(worklogComplianceService, never()).isWorkday(any());
    }

    @Test
    @DisplayName("显式业务日补跑：原样保留，不被当前时钟重解释")
    void explicitBizDateIsRetained() {
        serviceAt("2026-12-07T00:30:00+08:00")
                .run(7L, 1L, FRIDAY, "API");

        assertThat(createdBizDates()).containsExactly(FRIDAY);
        verify(worklogComplianceService, never()).isWorkday(any());
    }

    @Test
    @DisplayName("同一项目成员业务日重复触发：两次都落在同一条 run 键，不再领取执行")
    void repeatedTriggerReusesSameBusinessDayRun() {
        NightBatchService service = serviceAt("2026-12-04T22:00:00+08:00");

        service.run(7L, 1L, null, "AUTOLOOP");
        service.run(7L, 1L, null, "AUTOLOOP");

        ArgumentCaptor<AiRunService.CreateRun> captor =
                ArgumentCaptor.forClass(AiRunService.CreateRun.class);
        verify(runService, times(2)).createOrGet(captor.capture());
        assertThat(captor.getAllValues()).allSatisfy(cmd -> {
            assertThat(cmd.kind()).isEqualTo("NIGHT_BATCH");
            assertThat(cmd.projectId()).isEqualTo(1L);
            assertThat(cmd.ownerUserId()).isEqualTo(7L);
            assertThat(cmd.bizDate()).isEqualTo(FRIDAY);
        });
        verify(runService, never()).claimForExecution(any(), any(), any(), any());
    }

    private java.util.List<LocalDate> createdBizDates() {
        ArgumentCaptor<AiRunService.CreateRun> captor =
                ArgumentCaptor.forClass(AiRunService.CreateRun.class);
        verify(runService).createOrGet(captor.capture());
        return captor.getAllValues().stream().map(AiRunService.CreateRun::bizDate).toList();
    }

    private NightBatchService serviceAt(String instant) {
        Clock clock = Clock.fixed(Instant.parse(instant), SHANGHAI);
        return new NightBatchService(runService, nodeMapper, factService, automationRunService,
                artifactMapper, briefMapper, invocationMapper, projectMapper, gateService,
                clock, worklogComplianceService, nightBriefDateStore, new ObjectMapper(),
                mock(NightRunAuthorizationService.class), mock(AiInvocationService.class));
    }
}

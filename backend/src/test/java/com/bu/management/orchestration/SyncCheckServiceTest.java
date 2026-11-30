package com.bu.management.orchestration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.bu.management.entity.AiRun;
import com.bu.management.entity.ProjectFact;
import com.bu.management.service.ProjectFactAccessGuard;
import com.bu.management.service.ProjectFactService;
import com.bu.management.service.WorklogComplianceService;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

/** 18:30 交接巡检：只做确定性汇入/检查，结果复用 ai_run 唯一键。 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class SyncCheckServiceTest {

    private static final long USER = 7L;
    private static final long PROJECT = 11L;
    private static final long RUN_ID = 9L;
    private static final LocalDate BIZ_DATE = LocalDate.of(2026, 12, 4);

    @Mock private AiRunService runService;
    @Mock private ProjectFactService factService;
    @Mock private ProjectFactAccessGuard accessGuard;
    @Mock private WorklogComplianceService worklogComplianceService;

    private SyncCheckService service;

    @BeforeEach
    void setUp() {
        Clock clock = Clock.fixed(Instant.parse("2026-12-04T10:30:00Z"),
                ZoneId.of("Asia/Shanghai"));
        service = new SyncCheckService(runService, factService, accessGuard,
                worklogComplianceService, clock, new ObjectMapper());
        when(worklogComplianceService.isWorkday(BIZ_DATE)).thenReturn(true);
        when(accessGuard.canRead(USER, PROJECT)).thenReturn(true);
        when(runService.createOrGet(any())).thenReturn(pendingRun());
        when(runService.claimPending(anyLong(), anyString(), any())).thenAnswer(invocation -> {
            AiRun run = claimedRun();
            run.setId(invocation.getArgument(0));
            return new AiRunService.PendingClaim(run, true);
        });
        when(factService.ingestProjectWindow(eq(PROJECT), any(), any())).thenReturn(1);
        when(runService.finishRun(anyLong(), anyInt(), any(), anyString())).thenAnswer(invocation -> {
            AiRun run = claimedRun();
            run.setId(invocation.getArgument(0));
            run.setStatus(((RunStatus) invocation.getArgument(2)).name());
            return run;
        });
    }

    @Test
    @DisplayName("工作日有可共享事实：汇入后按夜晚证据窗口读取，摘要为资料可用")
    void workdayWithShareableFactsIsReady() {
        ProjectFact fact = fact(ProjectFactService.VISIBILITY_PROJECT);
        when(factService.queryForNightUsable(eq(USER), eq(PROJECT), any(), any(), anyInt()))
                .thenReturn(List.of(fact));

        AiRun result = service.run(USER, PROJECT, BIZ_DATE);

        assertThat(result.getStatus()).isEqualTo(RunStatus.SUCCEEDED.name());
        ArgumentCaptor<LocalDateTime> ingestSince = ArgumentCaptor.forClass(LocalDateTime.class);
        verify(factService).ingestProjectWindow(eq(PROJECT), ingestSince.capture(), any());
        assertThat(ingestSince.getValue()).isEqualTo(LocalDateTime.of(2026, 12, 2, 0, 0));
        ArgumentCaptor<LocalDateTime> since = ArgumentCaptor.forClass(LocalDateTime.class);
        ArgumentCaptor<LocalDateTime> until = ArgumentCaptor.forClass(LocalDateTime.class);
        verify(factService).queryForNightUsable(eq(USER), eq(PROJECT),
                since.capture(), until.capture(), eq(50));
        assertThat(since.getValue()).isEqualTo(LocalDateTime.of(2026, 12, 2, 0, 0));
        assertThat(until.getValue()).isEqualTo(LocalDateTime.of(2026, 12, 5, 0, 0));
        String summary = captureSummary();
        assertThat(summary).contains("\"state\":\"READY\"").contains("资料可用");
    }

    @Test
    @DisplayName("没有可见事实：待补资料，不暴露私有数量")
    void noVisibleFactsNeedsInput() {
        when(factService.queryForNightUsable(any(), any(), any(), any(), anyInt()))
                .thenReturn(List.of());
        when(factService.hasVisibleNightFacts(any(), any(), any(), any())).thenReturn(false);

        service.run(USER, PROJECT, BIZ_DATE);

        String summary = captureSummary();
        assertThat(summary).contains("\"state\":\"NEED_INPUT\"").contains("待补资料")
                .doesNotContain("count");
    }

    @Test
    @DisplayName("只有本人/公司私有事实：提示补项目可共享资料，不提数量内容")
    void onlyPrivateFactsNeedsShareableInput() {
        when(factService.queryForNightUsable(any(), any(), any(), any(), anyInt()))
                .thenReturn(List.of());
        when(factService.hasVisibleNightFacts(any(), any(), any(), any())).thenReturn(true);

        service.run(USER, PROJECT, BIZ_DATE);

        String summary = captureSummary();
        assertThat(summary).contains("\"state\":\"NEED_INPUT\"").contains("待补项目可共享的资料")
                .doesNotContain("OWNER").doesNotContain("PRIVATE_COMPANY")
                .doesNotContain("count");
    }

    @Test
    @DisplayName("休息日：正常无操作，不建 run、不汇入、不读事实")
    void restDayDoesNothing() {
        LocalDate saturday = LocalDate.of(2026, 12, 5);
        when(worklogComplianceService.isWorkday(saturday)).thenReturn(false);

        assertThatThrownBy(() -> service.run(USER, PROJECT, saturday))
                .isInstanceOf(SyncCheckService.NoWorkException.class)
                .hasMessageContaining("不是工作日");

        verifyNoInteractions(runService, factService);
    }

    @Test
    @DisplayName("无项目读权限：建 run/汇入/读事实前拒绝")
    void noPermissionStopsBeforeWork() {
        when(accessGuard.canRead(USER, PROJECT)).thenReturn(false);

        assertThatThrownBy(() -> service.run(USER, PROJECT, BIZ_DATE))
                .isInstanceOf(SyncCheckService.AccessDeniedException.class)
                .hasMessageContaining("无权");

        verifyNoInteractions(runService, factService);
    }

    @Test
    @DisplayName("领取后权限明确变为 false：仍返回 403、释放本代、零源操作")
    void postClaimPermissionDeniedKeepsAccessDenied() {
        when(accessGuard.canRead(USER, PROJECT)).thenReturn(true, false);
        when(runService.releaseInitializationFailure(eq(RUN_ID), eq(1), eq("sync-check"),
                eq(RunStatus.PENDING), anyString())).thenReturn(true);

        assertThatThrownBy(() -> service.run(USER, PROJECT, BIZ_DATE))
                .isInstanceOf(SyncCheckService.AccessDeniedException.class)
                .hasMessageContaining("无权");

        verify(runService).releaseInitializationFailure(eq(RUN_ID), eq(1), eq("sync-check"),
                eq(RunStatus.PENDING), anyString());
        verify(factService, never()).ingestProjectWindow(any(), any(), any());
    }

    @Test
    @DisplayName("领取后权限复核抛异常：本代回 PENDING 并返回可重试，零源操作")
    void postClaimPermissionFailureReleasesToPending() {
        when(accessGuard.canRead(USER, PROJECT))
                .thenReturn(true)
                .thenThrow(new IllegalStateException("synthetic permission db down"));
        when(runService.releaseInitializationFailure(eq(RUN_ID), eq(1), eq("sync-check"),
                eq(RunStatus.PENDING), anyString())).thenReturn(true);

        assertThatThrownBy(() -> service.run(USER, PROJECT, BIZ_DATE))
                .isInstanceOf(SyncCheckService.RetryableException.class)
                .hasMessageContaining("可稍后重试");

        verify(runService).releaseInitializationFailure(eq(RUN_ID), eq(1), eq("sync-check"),
                eq(RunStatus.PENDING), anyString());
        verify(factService, never()).ingestProjectWindow(any(), any(), any());
        verify(factService, never()).queryForNightUsable(any(), any(), any(), any(), anyInt());
    }

    @Test
    @DisplayName("汇入/检查瞬时失败：释放本代回 PENDING 供同键实查，不标成功")
    void transientFailureReleasesToPending() {
        when(factService.ingestProjectWindow(eq(PROJECT), any(), any()))
                .thenThrow(new IllegalStateException("synthetic ingest down"));
        when(runService.releaseInitializationFailure(eq(RUN_ID), eq(1), eq("sync-check"),
                eq(RunStatus.PENDING), anyString())).thenReturn(true);

        assertThatThrownBy(() -> service.run(USER, PROJECT, BIZ_DATE))
                .isInstanceOf(SyncCheckService.RetryableException.class)
                .hasMessageContaining("可稍后重试");

        verify(runService).releaseInitializationFailure(eq(RUN_ID), eq(1), eq("sync-check"),
                eq(RunStatus.PENDING), anyString());
        verify(runService, never()).finishRun(eq(RUN_ID), eq(1), eq(RunStatus.SUCCEEDED), anyString());
    }

    @Test
    @DisplayName("已补资料从下一个工作日进入：同一项目下一轮由待补变资料可用")
    void nextWorkdaySeesAddedFact() {
        LocalDate nextDay = LocalDate.of(2026, 12, 7);
        when(worklogComplianceService.isWorkday(nextDay)).thenReturn(true);
        AiRun first = pendingRun();
        AiRun second = pendingRun();
        second.setId(10L);
        second.setBizDate(nextDay);
        when(runService.createOrGet(any())).thenReturn(first, second);
        ProjectFact fact = fact(ProjectFactService.VISIBILITY_PROJECT);
        when(factService.queryForNightUsable(any(), any(), any(), any(), anyInt()))
                .thenReturn(List.of(), List.of(fact));

        AiRun firstResult = service.run(USER, PROJECT, BIZ_DATE);
        AiRun secondResult = service.run(USER, PROJECT, nextDay);

        assertThat(firstResult.getId()).isEqualTo(9L);
        assertThat(secondResult.getId()).isEqualTo(10L);
        ArgumentCaptor<String> summaries = ArgumentCaptor.forClass(String.class);
        verify(runService, times(2)).finishRun(anyLong(), anyInt(),
                eq(RunStatus.SUCCEEDED), summaries.capture());
        assertThat(summaries.getAllValues().get(0)).contains("NEED_INPUT");
        assertThat(summaries.getAllValues().get(1)).contains("READY");
    }

    @Test
    @DisplayName("同项目+成员+业务日重复：返回既有结果，不重复汇入")
    void duplicateSameKeyReturnsExisting() {
        AiRun existing = claimedRun();
        existing.setStatus(RunStatus.SUCCEEDED.name());
        existing.setSummary("{\"state\":\"READY\",\"message\":\"资料可用\"}");
        when(runService.createOrGet(any())).thenReturn(existing);

        AiRun result = service.run(USER, PROJECT, BIZ_DATE);

        assertThat(result).isSameAs(existing);
        verify(runService, never()).claim(any(), anyString(), any());
        verify(runService, never()).claimPending(any(), anyString(), any());
        verifyNoInteractions(factService);
    }

    private String captureSummary() {
        ArgumentCaptor<String> summary = ArgumentCaptor.forClass(String.class);
        verify(runService).finishRun(eq(RUN_ID), eq(1), eq(RunStatus.SUCCEEDED), summary.capture());
        return summary.getValue();
    }

    private static AiRun pendingRun() {
        AiRun run = new AiRun();
        run.setId(RUN_ID);
        run.setKind(SyncCheckService.KIND);
        run.setStatus(RunStatus.PENDING.name());
        run.setProjectId(PROJECT);
        run.setOwnerUserId(USER);
        run.setBizDate(BIZ_DATE);
        run.setEpoch(0);
        return run;
    }

    private static AiRun claimedRun() {
        AiRun run = pendingRun();
        run.setStatus(RunStatus.RUNNING.name());
        run.setEpoch(1);
        return run;
    }

    private static ProjectFact fact(String visibility) {
        ProjectFact fact = new ProjectFact();
        fact.setId(5L);
        fact.setProjectId(PROJECT);
        fact.setVisibility(visibility);
        return fact;
    }
}

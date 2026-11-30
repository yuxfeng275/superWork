package com.bu.management.plugin.brief;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.bu.management.capability.CapabilityContext;
import com.bu.management.capability.CapabilityResult;
import com.bu.management.orchestration.NightWriteLeaseGuard;
import com.bu.management.service.ProjectBriefService;
import com.bu.management.service.ProjectFactAccessGuard;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.LocalDate;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

/** 夜间晨报日期由服务端核准；白天/旧自动化的原语义保持不变。 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class SaveDailyBriefCapabilityTest {

    private static final long USER = 7L;
    private static final long PROJECT = 11L;
    private static final LocalDate BIZ_DATE = LocalDate.of(2026, 12, 4);
    private static final LocalDate BRIEF_DATE = LocalDate.of(2026, 12, 7);

    @Mock private ProjectBriefService briefService;
    @Mock private ProjectFactAccessGuard accessGuard;
    @Mock private NightWriteLeaseGuard nightWriteLeaseGuard;

    private SaveDailyBriefCapability capability;
    private ObjectMapper objectMapper;

    @BeforeEach
    void setUp() {
        capability = new SaveDailyBriefCapability(briefService, accessGuard, nightWriteLeaseGuard);
        objectMapper = new ObjectMapper();
        when(accessGuard.canWrite(USER, PROJECT)).thenReturn(true);
        when(briefService.save(any(), any(), any(), any(), any())).thenReturn(99L);
        when(nightWriteLeaseGuard.withinActiveRun(any(), any()))
                .thenAnswer(invocation -> ((java.util.function.Supplier<?>) invocation.getArgument(1)).get());
    }

    @Test
    @DisplayName("夜间编排：模型不传日期也按服务端核准的下一工作日写入")
    void nightBriefUsesServerApprovedDate() {
        CapabilityResult result = capability.execute(objectMapper.createObjectNode()
                        .put("projectId", PROJECT)
                        .put("content", "{\"items\":[]}"),
                nightContext());

        assertThat(result.ok()).isTrue();
        verify(briefService).saveForNight(eq(USER), eq(PROJECT), eq(BRIEF_DATE), any(), any());
    }

    @Test
    @DisplayName("夜间编排：模型改到其他日期直接拒绝，不落库")
    void nightBriefRejectsDifferentDate() {
        CapabilityResult result = capability.execute(objectMapper.createObjectNode()
                        .put("projectId", PROJECT)
                        .put("briefDate", BIZ_DATE.toString())
                        .put("content", "{\"items\":[]}"),
                nightContext());

        assertThat(result.ok()).isFalse();
        assertThat(result.errorMessage()).contains("核准");
        verify(briefService, never()).saveForNight(any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("编排上下文缺业务日：明确失败、零写，不回退当前时钟")
    void nightBriefWithoutBizDateFailsClosed() {
        CapabilityContext context = CapabilityContext.orchestrated(USER, "night-run", true,
                new CapabilityContext.NightExecution(9L, 3L, 1, "brief", null, BRIEF_DATE));

        CapabilityResult result = capability.execute(objectMapper.createObjectNode()
                        .put("projectId", PROJECT)
                        .put("content", "{\"items\":[]}"),
                context);

        assertThat(result.ok()).isFalse();
        assertThat(result.errorMessage()).contains("业务日");
        verify(briefService, never()).saveForNight(any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("夜间写入发现已分发：返回拒绝，不落新正文")
    void nightBriefDeliveredIsRejected() {
        when(briefService.saveForNight(any(), any(), any(), any(), any()))
                .thenThrow(new ProjectBriefService.BriefDeliveredException());

        CapabilityResult result = capability.execute(objectMapper.createObjectNode()
                        .put("projectId", PROJECT)
                        .put("briefDate", BRIEF_DATE.toString())
                        .put("content", "{\"items\":[]}"),
                nightContext());

        assertThat(result.ok()).isFalse();
        assertThat(result.errorMessage()).contains("已分发");
    }

    @Test
    @DisplayName("编排上下文缺晨报日期：明确失败、零写")
    void nightBriefWithoutBriefDateFailsClosed() {
        CapabilityContext context = CapabilityContext.orchestrated(USER, "night-run", true,
                new CapabilityContext.NightExecution(9L, 3L, 1, "brief", BIZ_DATE, null));

        CapabilityResult result = capability.execute(objectMapper.createObjectNode()
                        .put("projectId", PROJECT)
                        .put("content", "{\"items\":[]}"),
                context);

        assertThat(result.ok()).isFalse();
        assertThat(result.errorMessage()).contains("晨报日期");
        verify(briefService, never()).saveForNight(any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("白天/旧自动化：显式 briefDate 原样保留")
    void daytimeExplicitDateIsKept() {
        LocalDate explicit = LocalDate.of(2026, 3, 2);
        CapabilityResult result = capability.execute(objectMapper.createObjectNode()
                        .put("projectId", PROJECT)
                        .put("briefDate", explicit.toString())
                        .put("content", "{\"items\":[]}"),
                CapabilityContext.agent(USER, "day-run", false));

        assertThat(result.ok()).isTrue();
        verify(briefService).save(eq(USER), eq(PROJECT), eq(explicit), any(), any());
    }

    private CapabilityContext nightContext() {
        return CapabilityContext.orchestrated(USER, "night-run", true,
                new CapabilityContext.NightExecution(9L, 3L, 1, "brief", BIZ_DATE, BRIEF_DATE));
    }
}

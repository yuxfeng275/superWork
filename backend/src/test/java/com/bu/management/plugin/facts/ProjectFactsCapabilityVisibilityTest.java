package com.bu.management.plugin.facts;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.bu.management.capability.CapabilityContext;
import com.bu.management.capability.CapabilityResult;
import com.bu.management.service.ProjectFactAccessGuard;
import com.bu.management.service.ProjectFactService;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

/** project_facts：夜间编排必须走项目可分享文件事实，日间普通会话保持本人可见范围。 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class ProjectFactsCapabilityVisibilityTest {

    @Mock private ProjectFactService factService;
    @Mock private ProjectFactAccessGuard accessGuard;

    private ProjectFactsCapability capability;

    @BeforeEach
    void setUp() {
        capability = new ProjectFactsCapability(factService, accessGuard, new ObjectMapper());
        when(accessGuard.canRead(7L, 11L)).thenReturn(true);
        when(factService.queryForNightUsable(eq(7L), eq(11L), any(), any(), any(), anyInt()))
                .thenReturn(List.of());
        when(factService.queryForAgent(eq(7L), eq(11L), any(), any(), anyInt()))
                .thenReturn(List.of());
    }

    @Test
    @DisplayName("夜间编排回调：走 queryForNightUsable，不读日间本人范围")
    void nightCallbackUsesProjectShareableFiles() {
        CapabilityContext context = CapabilityContext.orchestrated(7L, "run-1", true,
                new CapabilityContext.NightExecution(9L, 3L, 1, "draft",
                        java.time.LocalDate.of(2026, 12, 4), java.time.LocalDate.of(2026, 12, 7)));

        CapabilityResult result = capability.execute(new ObjectMapper().createObjectNode()
                .put("projectId", 11), context);

        assertThat(result.ok()).isTrue();
        verify(factService).queryForNightUsable(eq(7L), eq(11L), any(), any(), any(), anyInt());
        verify(factService, never()).queryForAgent(any(), any(), any(), any(), anyInt());
    }

    @Test
    @DisplayName("日间普通会话：仍按当前用户范围读取")
    void dayCallbackUsesUserScope() {
        CapabilityResult result = capability.execute(new ObjectMapper().createObjectNode()
                .put("projectId", 11), CapabilityContext.agent(7L, "run-2", false));

        assertThat(result.ok()).isTrue();
        verify(factService).queryForAgent(eq(7L), eq(11L), any(), any(), anyInt());
        verify(factService, never()).queryForNightProject(any(), any(), any(), any(), any(), anyInt());
        verify(factService, never()).queryForNightUsable(any(), any(), any(), any(), any(), anyInt());
    }

    @Test
    @DisplayName("编排上下文缺业务日：明确失败、零查，不回退当前时钟")
    void nightCallbackWithoutBizDateFailsClosed() {
        CapabilityContext context = CapabilityContext.orchestrated(7L, "run-1", true,
                new CapabilityContext.NightExecution(9L, 3L, 1, "draft", null, null));

        CapabilityResult result = capability.execute(new ObjectMapper().createObjectNode()
                .put("projectId", 11), context);

        assertThat(result.ok()).isFalse();
        assertThat(result.errorMessage()).contains("业务日缺失");
        verify(accessGuard, never()).canRead(any(), any());
        verify(factService, never()).queryForNightProject(any(), any(), any(), any(), any(), anyInt());
        verify(factService, never()).queryForNightUsable(any(), any(), any(), any(), any(), anyInt());
        verify(factService, never()).queryForAgent(any(), any(), any(), any(), anyInt());
    }

    @Test
    @DisplayName("夜间回调：证据窗口按持久化业务日锚定，不吸收业务日之后的新事实")
    void nightCallbackUsesBizDateAnchoredWindow() {
        CapabilityContext context = CapabilityContext.orchestrated(7L, "run-1", true,
                new CapabilityContext.NightExecution(9L, 3L, 1, "draft",
                        java.time.LocalDate.of(2026, 12, 4), java.time.LocalDate.of(2026, 12, 7)));

        capability.execute(new ObjectMapper().createObjectNode()
                .put("projectId", 11)
                .put("sinceDays", 30), context);

        verify(factService).queryForNightUsable(eq(7L), eq(11L), any(),
                eq(java.time.LocalDateTime.of(2026, 12, 2, 0, 0)),
                eq(java.time.LocalDateTime.of(2026, 12, 5, 0, 0)), anyInt());
    }
}

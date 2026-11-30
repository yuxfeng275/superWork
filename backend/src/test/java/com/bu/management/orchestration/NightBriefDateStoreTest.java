package com.bu.management.orchestration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.bu.management.entity.AiRunNode;
import com.bu.management.mapper.AiRunNodeMapper;
import com.bu.management.service.WorklogComplianceService;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.LocalDate;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

/**
 * 晨报日期只核准一次：日历中途改变不重写原 run，新 run 才按新日历计算。
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class NightBriefDateStoreTest {

    private static final long RUN_ID = 9L;
    private static final LocalDate FRIDAY = LocalDate.of(2026, 12, 4);
    private static final LocalDate MONDAY = LocalDate.of(2026, 12, 7);
    private static final LocalDate SATURDAY = LocalDate.of(2026, 12, 5);

    @Mock private AiRunNodeMapper nodeMapper;
    @Mock private WorklogComplianceService worklogComplianceService;

    private AiRunNode briefNode;
    private AtomicInteger updates;
    private NightBriefDateStore store;

    @BeforeEach
    void setUp() {
        briefNode = new AiRunNode();
        briefNode.setId(30L);
        briefNode.setRunId(RUN_ID);
        briefNode.setNodeKey("brief");
        briefNode.setEpoch(1);
        updates = new AtomicInteger();
        store = new NightBriefDateStore(nodeMapper, worklogComplianceService, new ObjectMapper());
        when(nodeMapper.selectOne(any())).thenReturn(briefNode);
        when(nodeMapper.selectById(30L)).thenReturn(briefNode);
        when(nodeMapper.update(any(AiRunNode.class), any())).thenAnswer(invocation -> {
            AiRunNode patch = invocation.getArgument(0);
            briefNode.setInputJson(patch.getInputJson());
            updates.incrementAndGet();
            return 1;
        });
        when(worklogComplianceService.nextWorkday(FRIDAY)).thenReturn(MONDAY);
    }

    @Test
    @DisplayName("同一 run 首次核准后，日历从周一改成周六也不改原日期")
    void calendarChangeDoesNotRewriteExistingRun() {
        assertThat(store.ensure(RUN_ID, FRIDAY, 1)).isEqualTo(MONDAY);
        assertThat(store.ensure(RUN_ID, FRIDAY, 1)).isEqualTo(MONDAY);

        when(worklogComplianceService.nextWorkday(FRIDAY)).thenReturn(SATURDAY);

        assertThat(store.ensure(RUN_ID, FRIDAY, 1)).isEqualTo(MONDAY);
        verify(worklogComplianceService, times(1)).nextWorkday(FRIDAY);
        assertThat(updates).hasValue(1);
    }

    @Test
    @DisplayName("新 run 没有已核准值：按当前日历写入周六")
    void newRunUsesCurrentCalendar() {
        store.ensure(RUN_ID, FRIDAY, 1);
        briefNode.setInputJson(null);
        when(worklogComplianceService.nextWorkday(FRIDAY)).thenReturn(SATURDAY);

        assertThat(store.ensure(10L, FRIDAY, 2)).isEqualTo(SATURDAY);
        assertThat(updates).hasValue(2);
    }

    @Test
    @DisplayName("guard 纯读 require：未核准时明确失败，零写零日历")
    void requireFailsBeforeApprovalWithoutWriting() {
        assertThatThrownBy(() -> store.require(RUN_ID))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("未核准");
        assertThat(updates).hasValue(0);
        verify(worklogComplianceService, never()).nextWorkday(any());
    }

    @Test
    @DisplayName("guard 纯读 require：核准后即使日历变化也返回原日期，不再写")
    void requireReturnsApprovedDateWithoutRewrite() {
        store.ensure(RUN_ID, FRIDAY, 1);
        when(worklogComplianceService.nextWorkday(FRIDAY)).thenReturn(SATURDAY);

        assertThat(store.require(RUN_ID)).isEqualTo(MONDAY);
        assertThat(updates).hasValue(1);
        verify(worklogComplianceService, times(1)).nextWorkday(FRIDAY);
    }

    @Test
    @DisplayName("老节点无 inputJson：第一次补写后后续直接读同一个值")
    void legacyNodeWithoutValueIsBackfilledOnce() {
        assertThat(briefNode.getInputJson()).isNull();

        assertThat(store.ensure(RUN_ID, FRIDAY, 1)).isEqualTo(MONDAY);
        assertThat(store.ensure(RUN_ID, FRIDAY, 1)).isEqualTo(MONDAY);

        assertThat(briefNode.getInputJson()).contains("2026-12-07");
        verify(worklogComplianceService, times(1)).nextWorkday(FRIDAY);
    }
}

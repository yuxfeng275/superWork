package com.bu.management.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.bu.management.entity.AiBrief;
import com.bu.management.entity.AiRun;
import com.bu.management.entity.AiRunNode;
import com.bu.management.entity.User;
import com.bu.management.mapper.AiBriefMapper;
import com.bu.management.mapper.AiRunMapper;
import com.bu.management.mapper.AiRunNodeMapper;
import com.bu.management.mapper.UserMapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.lang.reflect.Method;
import java.time.LocalDate;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.apache.ibatis.annotations.Select;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

/** 休息日顺延只补最近休息段内、可信夜间核准且仍有权接收的未送达晨报。 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class ProjectBriefCarryoverServiceTest {

    private static final long RUN_ID = 9L;
    private static final long USER = 7L;
    private static final long PROJECT = 11L;
    private static final LocalDate FRIDAY = LocalDate.of(2026, 12, 4);
    private static final LocalDate SATURDAY = LocalDate.of(2026, 12, 5);
    private static final LocalDate SUNDAY = LocalDate.of(2026, 12, 6);
    private static final LocalDate MONDAY_HOLIDAY = LocalDate.of(2026, 12, 7);
    private static final LocalDate TUESDAY = LocalDate.of(2026, 12, 8);
    private static final String BRIEF_CONTENT = "{\"items\":[{\"title\":\"周一晨报\"}]}";
    private static final String BRIEF_SHA256 = ProjectBriefService.contentSha256(BRIEF_CONTENT);

    @Mock private AiRunNodeMapper nodeMapper;
    @Mock private AiRunMapper runMapper;
    @Mock private AiBriefMapper briefMapper;
    @Mock private UserMapper userMapper;
    @Mock private WorklogComplianceService worklogComplianceService;
    @Mock private ProjectFactAccessGuard projectFactAccessGuard;
    @Mock private ProjectBriefPushService pushService;

    private ProjectBriefCarryoverService service;
    private AiRun run;
    private AiRunNode briefNode;
    private AiBrief brief;
    private User user;

    @BeforeEach
    void setUp() {
        service = new ProjectBriefCarryoverService(nodeMapper, runMapper, briefMapper, userMapper,
                worklogComplianceService, projectFactAccessGuard, pushService, new ObjectMapper());
        when(worklogComplianceService.isWorkday(TUESDAY)).thenReturn(true);
        when(worklogComplianceService.isWorkday(FRIDAY)).thenReturn(true);
        when(worklogComplianceService.isWorkday(SATURDAY)).thenReturn(false);
        when(worklogComplianceService.isWorkday(SUNDAY)).thenReturn(false);
        when(worklogComplianceService.isWorkday(MONDAY_HOLIDAY)).thenReturn(false);

        run = new AiRun();
        run.setId(RUN_ID);
        run.setKind("NIGHT_BATCH");
        run.setStatus("SUCCEEDED");
        run.setProjectId(PROJECT);
        run.setOwnerUserId(USER);
        run.setBizDate(FRIDAY);
        briefNode = new AiRunNode();
        briefNode.setId(30L);
        briefNode.setRunId(RUN_ID);
        briefNode.setNodeKey("brief");
        briefNode.setStatus("SUCCEEDED");
        briefNode.setInputJson("{\"briefDate\":\"2026-12-07\"}");
        briefNode.setOutputJson("{\"summary\":\"晨报已写入\",\"briefId\":21,"
                + "\"briefSha256\":\"" + BRIEF_SHA256 + "\"}");
        brief = new AiBrief();
        brief.setId(21L);
        brief.setUserId(USER);
        brief.setProjectId(PROJECT);
        brief.setBriefDate(MONDAY_HOLIDAY);
        brief.setContent(BRIEF_CONTENT);
        user = new User();
        user.setId(USER);
        user.setStatus(1);

        when(nodeMapper.selectNightBriefNodesBetween(any(), any())).thenReturn(List.of(briefNode));
        when(runMapper.selectById(RUN_ID)).thenReturn(run);
        when(briefMapper.selectById(21L))
                .thenAnswer(inv -> brief.getDeliveredAt() == null ? brief : null);
        when(userMapper.selectById(USER)).thenReturn(user);
        when(projectFactAccessGuard.canRead(USER, PROJECT)).thenReturn(true);
        when(pushService.pushOne(brief, BRIEF_SHA256)).thenAnswer(inv -> {
            brief.setDeliveredAt(java.time.LocalDateTime.of(2026, 12, 8, 7, 30));
            return true;
        });
    }

    @Test
    @DisplayName("周一改休假、周二工作日：只补周一这条夜间晨报，同 ID 发送一次")
    void restDayCarriesToNextWorkdayOnce() {
        assertThat(service.pushCarriedOver(TUESDAY)).isEqualTo(1);
        assertThat(service.pushCarriedOver(TUESDAY)).isZero();

        verify(pushService, times(1)).pushOne(brief, BRIEF_SHA256);
    }

    @Test
    @DisplayName("顺延查询按 JSON path 日期半开区间，不依赖持久 JSON 空格格式")
    void carryoverQueryUsesJsonPathDateRange() throws Exception {
        service.pushCarriedOver(TUESDAY);

        verify(nodeMapper).selectNightBriefNodesBetween(SATURDAY.toString(), TUESDAY.toString());

        Method method = AiRunNodeMapper.class.getMethod("selectNightBriefNodesBetween",
                String.class, String.class);
        Select select = method.getAnnotation(Select.class);
        assertThat(select).isNotNull();
        String sql = String.join(" ", select.value());
        assertThat(sql)
                .contains("JSON_UNQUOTE(JSON_EXTRACT(input_json, '$.briefDate'))")
                .contains(">= #{start}")
                .contains("< #{end}")
                .doesNotContainIgnoringCase("like")
                // 紧凑 JSON 字符串匹配会被 MySQL 的冒号空格格式击穿，必须用 JSON path。
                .doesNotContain("\"briefDate\":\"");
    }

    @Test
    @DisplayName("普通旧未送到/手写晨报没有夜间节点依据：不补")
    void ordinaryUndeliveredWithoutNightEvidenceIsNotSent() {
        when(nodeMapper.selectNightBriefNodesBetween(any(), any())).thenReturn(List.of());

        assertThat(service.pushCarriedOver(TUESDAY)).isZero();
        verify(pushService, never()).pushOne(any(), any());
    }

    @Test
    @DisplayName("节点没有精确 briefId（如旧节点/同日手写）：不补")
    void nodeWithoutExactBriefIdIsNotSent() {
        briefNode.setOutputJson("{\"summary\":\"只写了摘要\"}");

        assertThat(service.pushCarriedOver(TUESDAY)).isZero();
        verify(pushService, never()).pushOne(any(), any());
    }

    @Test
    @DisplayName("同日被手写替换成新 id：旧节点不继承新行")
    void sameDayReplacementWithNewIdIsNotSent() {
        AiBrief replaced = new AiBrief();
        replaced.setId(22L);
        replaced.setUserId(USER);
        replaced.setProjectId(PROJECT);
        replaced.setBriefDate(MONDAY_HOLIDAY);
        replaced.setContent("{\"items\":[{\"title\":\"手写替换\"}]}");
        when(briefMapper.selectById(21L)).thenReturn(null);
        when(briefMapper.selectById(22L)).thenReturn(replaced);

        assertThat(service.pushCarriedOver(TUESDAY)).isZero();
        verify(pushService, never()).pushOne(any(), any());
    }

    @Test
    @DisplayName("同一 briefId 被普通 save 改成另一正文：正文指纹不符，不自动顺延")
    void sameIdChangedContentIsNotSent() {
        brief.setContent("{\"items\":[{\"title\":\"手写替换\"}]}");

        assertThat(service.pushCarriedOver(TUESDAY)).isZero();
        verify(pushService, never()).pushOne(any(), any());
    }

    @Test
    @DisplayName("同一 briefId 改正文后又改回原正文：指纹恢复，仍可按夜间产出发送")
    void sameIdRestoredContentIsSent() {
        brief.setContent("{\"items\":[{\"title\":\"手写替换\"}]}");
        assertThat(service.pushCarriedOver(TUESDAY)).isZero();

        brief.setContent(BRIEF_CONTENT);
        assertThat(service.pushCarriedOver(TUESDAY)).isEqualTo(1);
        verify(pushService).pushOne(brief, BRIEF_SHA256);
    }

    @Test
    @DisplayName("超出最近休息段的旧夜间晨报：不批量补")
    void olderNightBriefOutsideGapIsNotSent() {
        briefNode.setInputJson("{\"briefDate\":\"2026-11-30\"}");

        assertThat(service.pushCarriedOver(TUESDAY)).isZero();
        verify(pushService, never()).pushOne(any(), any());
    }

    @Test
    @DisplayName("briefId 指向跨项目行：不补发")
    void crossProjectBriefIdIsNotSent() {
        brief.setProjectId(12L);

        assertThat(service.pushCarriedOver(TUESDAY)).isZero();
        verify(pushService, never()).pushOne(any(), any());
    }

    @Test
    @DisplayName("已失权/停用身份：不补发")
    void revokedOrDisabledIdentityIsNotSent() {
        when(projectFactAccessGuard.canRead(USER, PROJECT)).thenReturn(false);
        assertThat(service.pushCarriedOver(TUESDAY)).isZero();

        when(projectFactAccessGuard.canRead(USER, PROJECT)).thenReturn(true);
        user.setStatus(0);
        assertThat(service.pushCarriedOver(TUESDAY)).isZero();

        verify(pushService, never()).pushOne(any(), any());
    }

    @Test
    @DisplayName("自始周末：不进入顺延查询")
    void weekendNeverCarries() {
        assertThat(service.pushCarriedOver(SATURDAY)).isZero();

        verify(nodeMapper, never()).selectNightBriefNodesBetween(any(), any());
        verify(pushService, never()).pushOne(any(), any());
    }
}

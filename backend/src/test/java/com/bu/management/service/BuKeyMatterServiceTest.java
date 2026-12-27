package com.bu.management.service;

import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.annotation.FieldStrategy;
import com.baomidou.mybatisplus.annotation.TableField;
import com.bu.management.dto.BuKeyMatterRequest;
import com.bu.management.dto.BuKeyMatterWeeklyUpdateRequest;
import com.bu.management.entity.BuKeyMatter;
import com.bu.management.entity.BuKeyMatterWeeklyUpdate;
import com.bu.management.entity.Project;
import com.bu.management.entity.User;
import com.bu.management.mapper.BuKeyMatterMapper;
import com.bu.management.mapper.BuKeyMatterParticipantMapper;
import com.bu.management.mapper.BuKeyMatterWeeklyUpdateMapper;
import com.bu.management.mapper.ProjectMapper;
import com.bu.management.mapper.UserMapper;
import com.bu.management.vo.BuKeyMatterView;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class BuKeyMatterServiceTest {

    @Mock private BuKeyMatterMapper matterMapper;
    @Mock private BuKeyMatterWeeklyUpdateMapper weeklyUpdateMapper;
    @Mock private UserMapper userMapper;
    @Mock private ProjectMapper projectMapper;
    @Mock private BuKeyMatterParticipantMapper participantMapper;
    @Mock private BuKeyMatterAccessService accessService;
    @Mock private EmailActionLinkService emailActionLinkService;
    @Mock private UserTodoService userTodoService;

    private BuKeyMatterService service;

    @BeforeEach
    void setUp() {
        service = new BuKeyMatterService(
                matterMapper, weeklyUpdateMapper, userMapper, projectMapper,
                participantMapper, accessService, emailActionLinkService, userTodoService);
    }

    @Test
    void createPersistsValidOwnerProjectAndAppliesDefaults() {
        User owner = new User();
        owner.setId(7L);
        owner.setStatus(1);
        Project project = new Project();
        project.setId(3L);
        when(userMapper.selectById(7L)).thenReturn(owner);
        when(projectMapper.selectById(3L)).thenReturn(project);
        when(matterMapper.insert(any(BuKeyMatter.class))).thenAnswer(invocation -> {
            invocation.<BuKeyMatter>getArgument(0).setId(11L);
            return 1;
        });
        BuKeyMatterRequest request = request();

        BuKeyMatter created = service.create(request, 16L, "admin");

        assertThat(created.getId()).isEqualTo(11L);
        assertThat(created.getPriority()).isEqualTo("P1");
        assertThat(created.getStatus()).isEqualTo("未开始");
        assertThat(created.getProgress()).isZero();
        assertThat(created.getCreatedBy()).isEqualTo(16L);
        assertThat(created.getOwnerId()).isEqualTo(7L);
        assertThat(created.getProjectId()).isEqualTo(3L);
        verify(matterMapper).insert(created);
    }

    @Test
    void createRejectsInvalidDates() {
        BuKeyMatterRequest request = request();
        request.setPlannedCompletionDate(request.getStartDate().minusDays(1));

        assertThatThrownBy(() -> service.create(request, 16L, "admin"))
                .isInstanceOf(RuntimeException.class)
                .hasMessage("计划完成日期不能早于开始日期");
    }

    @Test
    void updateDelegatesEditAuthorizationBeforeWrite() {
        BuKeyMatter matter = matter(11L, "P1", "推进中", 70,
                LocalDate.of(2026, 8, 28));
        when(matterMapper.selectByIdForUpdate(11L)).thenReturn(matter);
        BuKeyMatterRequest request = request();
        doThrow(new com.bu.management.exception.ForbiddenOperationException("仅可编辑本人负责的大事儿"))
                .when(accessService).requireEdit(matter, 30L, "creator");

        assertThatThrownBy(() -> service.update(11L, request, 30L, "creator"))
                .isInstanceOf(com.bu.management.exception.ForbiddenOperationException.class)
                .hasMessage("仅可编辑本人负责的大事儿");
        verify(matterMapper, never()).updateById(any(BuKeyMatter.class));
    }

    @Test
    void createDelegatesOwnerAuthorizationBeforeInsert() {
        BuKeyMatterRequest request = request();
        doThrow(new com.bu.management.exception.ForbiddenOperationException("仅可创建本人负责的大事儿"))
                .when(accessService).requireCreate(7L, 16L, "creator");

        assertThatThrownBy(() -> service.create(request, 16L, "creator"))
                .isInstanceOf(com.bu.management.exception.ForbiddenOperationException.class)
                .hasMessage("仅可创建本人负责的大事儿");
        verify(matterMapper, never()).insert(any(BuKeyMatter.class));
    }

    @Test
    void updateSetsAndClearsCompletedAt() {
        BuKeyMatter matter = matter(11L, "P1", "推进中", 70,
                LocalDate.of(2026, 8, 28));
        when(matterMapper.selectByIdForUpdate(11L)).thenReturn(matter);
        when(userMapper.selectById(7L)).thenReturn(activeUser(7L, "石家乐"));
        when(projectMapper.selectById(3L)).thenReturn(project(3L, "皇家项目"));
        BuKeyMatterRequest completed = request();
        completed.setStatus("已完成");
        completed.setProgress(80);

        BuKeyMatter updated = service.update(11L, completed, 16L, "yufeng");

        assertThat(updated.getStatus()).isEqualTo("已完成");
        assertThat(updated.getProgress()).isEqualTo(100);
        assertThat(updated.getCompletedAt()).isNotNull();

        BuKeyMatterRequest reopened = request();
        reopened.setStatus("推进中");
        reopened.setProgress(90);
        service.update(11L, reopened, 16L, "yufeng");

        assertThat(matter.getCompletedAt()).isNull();
    }

    @Test
    void weeklyUpdateUpsertsSameWeekAndSynchronizesLatestMatterState() {
        LocalDate week = LocalDate.of(2026, 8, 3);
        BuKeyMatter matter = matter(11L, "P1", "推进中", 40,
                LocalDate.of(2026, 8, 28));
        BuKeyMatterWeeklyUpdate existing = weekly(21L, 11L, week, "推进中", 40);
        when(matterMapper.selectByIdForUpdate(11L)).thenReturn(matter);
        when(weeklyUpdateMapper.selectList(any(Wrapper.class))).thenReturn(List.of(existing));
        BuKeyMatterWeeklyUpdateRequest request = weeklyRequest("有风险", 60, "核心链路联调完成");

        BuKeyMatterWeeklyUpdate saved = service.upsertWeeklyUpdate(11L, week, request, 16L, "yufeng");

        assertThat(saved.getId()).isEqualTo(21L);
        assertThat(saved.getProgress()).isEqualTo(60);
        assertThat(saved.getProgressSummary()).isEqualTo("核心链路联调完成");
        assertThat(matter.getStatus()).isEqualTo("有风险");
        assertThat(matter.getProgress()).isEqualTo(60);
        verify(weeklyUpdateMapper).updateById(existing);
        verify(matterMapper).updateById(matter);
        verify(userTodoService).syncMentions(
                org.mockito.ArgumentMatchers.eq("KEY_MATTER_WEEKLY"),
                org.mockito.ArgumentMatchers.eq(21L),
                org.mockito.ArgumentMatchers.eq(16L),
                org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.eq("事项11"),
                org.mockito.ArgumentMatchers.eq("/key-matters?matterId=11"),
                org.mockito.ArgumentMatchers.eq(week),
                org.mockito.ArgumentMatchers.any());
    }

    @Test
    void weeklyUpsertAuthorizesCurrentUserAfterLockingMatter() {
        LocalDate week = LocalDate.of(2026, 8, 3);
        BuKeyMatter matter = matter(11L, "P1", "推进中", 40,
                LocalDate.of(2026, 8, 28));
        when(matterMapper.selectByIdForUpdate(11L)).thenReturn(matter);
        when(weeklyUpdateMapper.selectList(any(Wrapper.class))).thenReturn(List.of());

        service.upsertWeeklyUpdate(11L, week, weeklyRequest("推进中", 40, "进展正常"), 7L, "shijiale");

        verify(accessService).requireFeedback(matter, 7L, "shijiale");
    }

    @Test
    void editingOlderWeekDoesNotRollBackCurrentMatterState() {
        LocalDate olderWeek = LocalDate.of(2026, 7, 27);
        BuKeyMatter matter = matter(11L, "P1", "推进中", 80,
                LocalDate.of(2026, 8, 28));
        BuKeyMatterWeeklyUpdate latest = weekly(
                22L, 11L, LocalDate.of(2026, 8, 3), "推进中", 80);
        when(matterMapper.selectByIdForUpdate(11L)).thenReturn(matter);
        when(weeklyUpdateMapper.selectList(any(Wrapper.class))).thenReturn(List.of(latest));

        service.upsertWeeklyUpdate(
                11L, olderWeek, weeklyRequest("有风险", 50, "补录历史进展"), 16L, "yufeng");

        assertThat(matter.getStatus()).isEqualTo("推进中");
        assertThat(matter.getProgress()).isEqualTo(80);
        verify(matterMapper, never()).updateById(any(BuKeyMatter.class));
    }

    @Test
    void weeklyUpdateAllowsBlankOptionalSections() {
        LocalDate week = LocalDate.of(2026, 8, 3);
        BuKeyMatter matter = matter(11L, "P1", "推进中", 40,
                LocalDate.of(2026, 8, 28));
        BuKeyMatterWeeklyUpdate existing = weekly(21L, 11L, week, "推进中", 40);
        when(matterMapper.selectByIdForUpdate(11L)).thenReturn(matter);
        when(weeklyUpdateMapper.selectList(any(Wrapper.class))).thenReturn(List.of(existing));
        BuKeyMatterWeeklyUpdateRequest request = weeklyRequest("推进中", 50, "只填本周进展");
        request.setIssues("");
        request.setNextWeekPlan(null);
        request.setSupportNeeded("   ");

        BuKeyMatterWeeklyUpdate saved =
                service.upsertWeeklyUpdate(11L, week, request, 16L, "yufeng");

        assertThat(saved.getProgressSummary()).isEqualTo("只填本周进展");
        assertThat(saved.getIssues()).isNull();
        assertThat(saved.getNextWeekPlan()).isNull();
        assertThat(saved.getSupportNeeded()).isNull();
    }

    @Test
    void optionalWeeklySectionsAndCompletionFieldsAreWrittenBackWhenCleared() throws Exception {
        // 默认 NOT_NULL 更新策略会跳过 null；这些字段必须显式写回，
        // 否则用户清空「问题/风险」或把已完成事项改回推进中后，旧值仍留在库里。
        assertAlwaysUpdate(BuKeyMatterWeeklyUpdate.class, "issues");
        assertAlwaysUpdate(BuKeyMatterWeeklyUpdate.class, "nextWeekPlan");
        assertAlwaysUpdate(BuKeyMatterWeeklyUpdate.class, "supportNeeded");
        assertAlwaysUpdate(BuKeyMatter.class, "description");
        assertAlwaysUpdate(BuKeyMatter.class, "projectId");
        assertAlwaysUpdate(BuKeyMatter.class, "completedAt");
    }

    private void assertAlwaysUpdate(Class<?> type, String fieldName) throws Exception {
        TableField tableField = type.getDeclaredField(fieldName).getAnnotation(TableField.class);
        assertThat(tableField).isNotNull();
        assertThat(tableField.updateStrategy()).isEqualTo(FieldStrategy.ALWAYS);
    }

    @Test
    void weeklyUpdateFallsBackToExistingStateWhenStatusAndProgressMissing() {
        LocalDate week = LocalDate.of(2026, 8, 3);
        BuKeyMatter matter = matter(11L, "P1", "推进中", 40,
                LocalDate.of(2026, 8, 28));
        BuKeyMatterWeeklyUpdate existing = weekly(21L, 11L, week, "有风险", 60);
        when(matterMapper.selectByIdForUpdate(11L)).thenReturn(matter);
        when(weeklyUpdateMapper.selectList(any(Wrapper.class))).thenReturn(List.of(existing));
        BuKeyMatterWeeklyUpdateRequest request = weeklyRequest(null, 0, "只填本周进展");
        request.setProgress(null);

        BuKeyMatterWeeklyUpdate saved =
                service.upsertWeeklyUpdate(11L, week, request, 16L, "yufeng");

        assertThat(saved.getStatus()).isEqualTo("有风险");
        assertThat(saved.getProgress()).isEqualTo(60);
        assertThat(saved.getProgressSummary()).isEqualTo("只填本周进展");
    }

    @Test
    void weeklyUpdateWithoutExistingUsesMatterFallbackForMissingState() {
        LocalDate week = LocalDate.of(2026, 8, 3);
        BuKeyMatter matter = matter(11L, "P1", "推进中", 40,
                LocalDate.of(2026, 8, 28));
        when(matterMapper.selectByIdForUpdate(11L)).thenReturn(matter);
        when(weeklyUpdateMapper.selectList(any(Wrapper.class))).thenReturn(List.of());
        BuKeyMatterWeeklyUpdateRequest request = weeklyRequest(null, 0, "新建本周进展");
        request.setProgress(null);

        BuKeyMatterWeeklyUpdate saved =
                service.upsertWeeklyUpdate(11L, week, request, 16L, "yufeng");

        assertThat(saved.getStatus()).isEqualTo("推进中");
        assertThat(saved.getProgress()).isEqualTo(40);
        verify(weeklyUpdateMapper).insert(saved);
    }

    @Test
    void weeklyUpdateClampsHundredPercentWhenStatusIsNotCompleted() {
        LocalDate week = LocalDate.of(2026, 8, 3);
        BuKeyMatter matter = matter(11L, "P1", "推进中", 40,
                LocalDate.of(2026, 8, 28));
        BuKeyMatterWeeklyUpdate existing = weekly(21L, 11L, week, "推进中", 40);
        when(matterMapper.selectByIdForUpdate(11L)).thenReturn(matter);
        when(weeklyUpdateMapper.selectList(any(Wrapper.class))).thenReturn(List.of(existing));

        BuKeyMatterWeeklyUpdate saved = service.upsertWeeklyUpdate(
                11L, week, weeklyRequest("有风险", 100, "风险仍在"), 16L, "yufeng");

        assertThat(saved.getStatus()).isEqualTo("有风险");
        assertThat(saved.getProgress()).isEqualTo(99);
        assertThat(matter.getProgress()).isEqualTo(99);
    }

    @Test
    void weeklyUpdateStillRequiresProgressSummary() {
        LocalDate week = LocalDate.of(2026, 8, 3);
        BuKeyMatter matter = matter(11L, "P1", "推进中", 40,
                LocalDate.of(2026, 8, 28));
        when(matterMapper.selectByIdForUpdate(11L)).thenReturn(matter);
        when(weeklyUpdateMapper.selectList(any(Wrapper.class))).thenReturn(List.of());
        BuKeyMatterWeeklyUpdateRequest request = weeklyRequest("推进中", 40, "   ");

        assertThatThrownBy(() ->
                service.upsertWeeklyUpdate(11L, week, request, 16L, "yufeng"))
                .isInstanceOf(RuntimeException.class)
                .hasMessage("本周进展不能为空");
    }

    @Test
    void completedMatterRejectsCreatingWeeklyUpdate() {
        LocalDate week = LocalDate.of(2026, 8, 3);
        BuKeyMatter matter = matter(11L, "P1", "已完成", 100,
                LocalDate.of(2026, 8, 28));
        matter.setCompletedAt(LocalDateTime.of(2026, 8, 2, 10, 0));
        when(matterMapper.selectByIdForUpdate(11L)).thenReturn(matter);
        when(weeklyUpdateMapper.selectList(any(Wrapper.class))).thenReturn(List.of());
        // Blank summary would fail request validation; the guard must reject first.
        BuKeyMatterWeeklyUpdateRequest request = weeklyRequest("已完成", 100, "");

        assertThatThrownBy(() -> service.upsertWeeklyUpdate(11L, week, request, 16L, "yufeng"))
                .isInstanceOf(RuntimeException.class)
                .hasMessage("已完成事项无需新增周进展");

        verify(weeklyUpdateMapper, never()).insert(any(BuKeyMatterWeeklyUpdate.class));
        verify(weeklyUpdateMapper, never()).updateById(any(BuKeyMatterWeeklyUpdate.class));
        verify(matterMapper, never()).updateById(any(BuKeyMatter.class));
    }

    @Test
    void completedMatterAllowsExistingWeeklyCorrectionWithoutReopeningMatter() {
        LocalDate week = LocalDate.of(2026, 8, 3);
        BuKeyMatter matter = matter(11L, "P1", "已完成", 100,
                LocalDate.of(2026, 8, 28));
        LocalDateTime completedAt = LocalDateTime.of(2026, 8, 2, 10, 0);
        matter.setCompletedAt(completedAt);
        BuKeyMatterWeeklyUpdate existing = weekly(21L, 11L, week, "已完成", 100);
        when(matterMapper.selectByIdForUpdate(11L)).thenReturn(matter);
        when(weeklyUpdateMapper.selectList(any(Wrapper.class))).thenReturn(List.of(existing));

        BuKeyMatterWeeklyUpdate saved = service.upsertWeeklyUpdate(
                11L, week, weeklyRequest("推进中", 90, "补充交付说明"), 16L, "yufeng");

        assertThat(saved.getId()).isEqualTo(21L);
        assertThat(saved.getStatus()).isEqualTo("推进中");
        assertThat(saved.getProgress()).isEqualTo(90);
        assertThat(saved.getProgressSummary()).isEqualTo("补充交付说明");
        assertThat(matter.getStatus()).isEqualTo("已完成");
        assertThat(matter.getProgress()).isEqualTo(100);
        assertThat(matter.getCompletedAt()).isEqualTo(completedAt);
        verify(weeklyUpdateMapper).updateById(existing);
        verify(matterMapper, never()).updateById(any(BuKeyMatter.class));
    }

    @Test
    void reopenedMatterCanCreateWeeklyUpdate() {
        LocalDate week = LocalDate.of(2026, 8, 3);
        BuKeyMatter matter = matter(11L, "P1", "推进中", 40,
                LocalDate.of(2026, 8, 28));
        when(matterMapper.selectByIdForUpdate(11L)).thenReturn(matter);
        when(weeklyUpdateMapper.selectList(any(Wrapper.class))).thenReturn(List.of());
        when(weeklyUpdateMapper.insert(any(BuKeyMatterWeeklyUpdate.class))).thenAnswer(invocation -> {
            invocation.<BuKeyMatterWeeklyUpdate>getArgument(0).setId(31L);
            return 1;
        });

        BuKeyMatterWeeklyUpdate saved = service.upsertWeeklyUpdate(
                11L, week, weeklyRequest("有风险", 60, "核心链路联调完成"), 16L, "yufeng");

        assertThat(saved.getId()).isEqualTo(31L);
        assertThat(saved.getKeyMatterId()).isEqualTo(11L);
        assertThat(saved.getProgress()).isEqualTo(60);
        assertThat(matter.getStatus()).isEqualTo("有风险");
        assertThat(matter.getProgress()).isEqualTo(60);
        verify(weeklyUpdateMapper).insert(any(BuKeyMatterWeeklyUpdate.class));
        verify(matterMapper).updateById(matter);
    }

    @Test
    void meetingIncludesOpenMattersAndOnlyThisWeeksCompletedMatters() {
        LocalDate week = LocalDate.of(2026, 8, 3);
        BuKeyMatter open = matter(1L, "P1", "推进中", 60, LocalDate.of(2026, 8, 20));
        BuKeyMatter completedThisWeek = matter(
                2L, "P1", "已完成", 100, LocalDate.of(2026, 8, 5));
        completedThisWeek.setCompletedAt(LocalDateTime.of(2026, 8, 4, 15, 0));
        BuKeyMatter completedEarlier = matter(
                3L, "P1", "已完成", 100, LocalDate.of(2026, 7, 31));
        completedEarlier.setCompletedAt(LocalDateTime.of(2026, 7, 31, 15, 0));
        when(matterMapper.selectList(any(Wrapper.class)))
                .thenReturn(List.of(open, completedThisWeek, completedEarlier));
        when(weeklyUpdateMapper.selectList(any(Wrapper.class))).thenReturn(List.of());

        List<BuKeyMatterView> result = service.meeting(week);

        assertThat(result).extracting(BuKeyMatterView::getId).containsExactly(1L, 2L);
    }

    @Test
    void meetingSortsBlockedAndRiskItemsWithinPriority() {
        LocalDate week = LocalDate.of(2026, 8, 3);
        BuKeyMatter normal = matter(1L, "P1", "推进中", 60, LocalDate.of(2026, 8, 20));
        BuKeyMatter risk = matter(2L, "P1", "有风险", 50, LocalDate.of(2026, 8, 19));
        BuKeyMatter blocked = matter(3L, "P1", "已阻塞", 40, LocalDate.of(2026, 8, 18));
        BuKeyMatter critical = matter(4L, "P0", "推进中", 30, LocalDate.of(2026, 8, 30));
        when(matterMapper.selectList(any(Wrapper.class)))
                .thenReturn(List.of(normal, risk, blocked, critical));
        when(weeklyUpdateMapper.selectList(any(Wrapper.class))).thenReturn(List.of());

        List<BuKeyMatterView> result = service.meeting(week);

        assertThat(result).extracting(BuKeyMatterView::getId)
                .containsExactly(4L, 3L, 2L, 1L);
    }

    private BuKeyMatterRequest request() {
        BuKeyMatterRequest request = new BuKeyMatterRequest();
        request.setTitle("皇家会员体系二期上线");
        request.setDescription("完成核心会员链路切换");
        request.setProjectId(3L);
        request.setOwnerId(7L);
        request.setStartDate(LocalDate.of(2026, 8, 3));
        request.setPlannedCompletionDate(LocalDate.of(2026, 8, 28));
        return request;
    }

    private BuKeyMatter matter(Long id, String priority, String status,
                               int progress, LocalDate plannedCompletionDate) {
        BuKeyMatter matter = new BuKeyMatter();
        matter.setId(id);
        matter.setTitle("事项" + id);
        matter.setOwnerId(7L);
        matter.setProjectId(3L);
        matter.setPriority(priority);
        matter.setStatus(status);
        matter.setProgress(progress);
        matter.setStartDate(LocalDate.of(2026, 8, 1));
        matter.setPlannedCompletionDate(plannedCompletionDate);
        matter.setSortOrder(0);
        matter.setCreatedAt(LocalDateTime.of(2026, 8, 1, 9, 0));
        matter.setUpdatedAt(LocalDateTime.of(2026, 8, 1, 9, 0));
        return matter;
    }

    private BuKeyMatterWeeklyUpdate weekly(Long id, Long matterId, LocalDate week,
                                            String status, int progress) {
        BuKeyMatterWeeklyUpdate update = new BuKeyMatterWeeklyUpdate();
        update.setId(id);
        update.setKeyMatterId(matterId);
        update.setWeekStartDate(week);
        update.setStatus(status);
        update.setProgress(progress);
        update.setProgressSummary("周进展");
        return update;
    }

    private BuKeyMatterWeeklyUpdateRequest weeklyRequest(
            String status, int progress, String summary) {
        BuKeyMatterWeeklyUpdateRequest request = new BuKeyMatterWeeklyUpdateRequest();
        request.setStatus(status);
        request.setProgress(progress);
        request.setProgressSummary(summary);
        request.setIssues("资源排期存在冲突");
        request.setNextWeekPlan("完成灰度验证");
        request.setSupportNeeded("确认上线窗口");
        return request;
    }

    private User activeUser(Long id, String name) {
        User user = new User();
        user.setId(id);
        user.setRealName(name);
        user.setStatus(1);
        return user;
    }

    @Test
    void parseStatusesSplitsCommaAndMergesMultipleValues() {
        assertThat(BuKeyMatterService.parseStatuses("推进中, 有风险", List.of("已阻塞", "推进中")))
                .containsExactly("推进中", "有风险", "已阻塞");
        assertThat(BuKeyMatterService.parseStatuses("  ", null)).isEmpty();
    }

    @Test
    void listSortsByPlannedCompletionDateWithNullsLast() {
        BuKeyMatter later = matter(1L, "P1", "推进中", 50, LocalDate.of(2026, 12, 20));
        BuKeyMatter noDate = matter(2L, "P1", "未开始", 0, null);
        BuKeyMatter earlier = matter(3L, "P0", "有风险", 30, LocalDate.of(2026, 12, 15));
        when(matterMapper.selectList(any())).thenReturn(List.of(later, noDate, earlier));
        when(weeklyUpdateMapper.selectList(any())).thenReturn(List.of());
        when(participantMapper.selectList(any())).thenReturn(List.of());
        when(userMapper.selectBatchIds(any())).thenReturn(List.of(activeUser(7L, "张三")));
        when(projectMapper.selectBatchIds(any())).thenReturn(List.of(project(3L, "项目A")));

        List<BuKeyMatterView> asc = service.list(
                null, List.of("推进中", "有风险", "未开始"), null, null, null, "plannedCompletionDate", "asc");
        assertThat(asc).extracting(BuKeyMatterView::getId).containsExactly(3L, 1L, 2L);

        List<BuKeyMatterView> desc = service.list(
                null, List.of("推进中", "有风险", "未开始"), null, null, null, "plannedCompletionDate", "desc");
        assertThat(desc).extracting(BuKeyMatterView::getId).containsExactly(1L, 3L, 2L);
    }

    @Test
    void deleteSoftDeletesWithAuditTrailAndPreservesMatterRow() {
        BuKeyMatter existing = matter(11L, "P1", "推进中", 40, LocalDate.of(2026, 12, 30));
        existing.setCreatedBy(7L);
        when(matterMapper.selectByIdForUpdate(11L)).thenReturn(existing);

        service.delete(11L, "  重复录入  ", 7L, "creator");

        verify(accessService).requireDelete(existing, 7L, "creator");
        assertThat(existing.getDeletedAt()).isNotNull();
        assertThat(existing.getDeletedBy()).isEqualTo(7L);
        assertThat(existing.getDeleteReason()).isEqualTo("重复录入");
        verify(matterMapper).updateById(existing);
        verify(matterMapper, never()).deleteById(any(Long.class));
        verify(participantMapper, never()).delete(any());
    }

    @Test
    void deleteRejectsUnauthorizedCallerWithoutWritingAuditColumns() {
        BuKeyMatter existing = matter(11L, "P1", "推进中", 40, LocalDate.of(2026, 12, 30));
        existing.setCreatedBy(16L);
        when(matterMapper.selectByIdForUpdate(11L)).thenReturn(existing);
        doThrow(new com.bu.management.exception.ForbiddenOperationException("仅事项创建人或管理员可删除大事儿"))
                .when(accessService).requireDelete(existing, 7L, "other");

        assertThatThrownBy(() -> service.delete(11L, "误点", 7L, "other"))
                .isInstanceOf(com.bu.management.exception.ForbiddenOperationException.class)
                .hasMessage("仅事项创建人或管理员可删除大事儿");
        verify(matterMapper, never()).updateById(any(BuKeyMatter.class));
    }

    @Test
    void getTreatsSoftDeletedMatterAsNotFound() {
        BuKeyMatter deleted = matter(11L, "P1", "推进中", 40, LocalDate.of(2026, 12, 30));
        deleted.setDeletedAt(LocalDateTime.of(2026, 12, 26, 20, 0));
        when(matterMapper.selectById(11L)).thenReturn(deleted);

        assertThatThrownBy(() -> service.get(11L))
                .isInstanceOf(com.bu.management.exception.ResourceNotFoundException.class)
                .hasMessage("大事儿不存在");
    }

    @Test
    void getMyDeadlineRemindersSilentlyReturnsEmptyWhenUserHasNoKeyMatterAccess() {
        LocalDate today = LocalDate.of(2026, 12, 27);
        when(accessService.resolveAccess(99L, "guest"))
                .thenReturn(new com.bu.management.vo.BuKeyMatterAccessView(false, false, false, false));

        BuKeyMatterService.MyDeadlineReminderView view =
                service.getMyDeadlineReminders(99L, "guest", today);

        assertThat(view.today()).isEqualTo(today);
        assertThat(view.dueSoonWindowDays()).isEqualTo(7);
        assertThat(view.overdueCount()).isZero();
        assertThat(view.dueSoonCount()).isZero();
        assertThat(view.overdue()).isEmpty();
        assertThat(view.dueSoon()).isEmpty();
        verify(matterMapper, never()).selectList(any());
    }

    @Test
    void getMyDeadlineRemindersClassifiesAndSortsOverdueAndDueSoonWhileExcludingCompletedPausedDeletedAndOthers() {
        LocalDate today = LocalDate.of(2026, 12, 27);
        when(accessService.resolveAccess(7L, "owner"))
                .thenReturn(new com.bu.management.vo.BuKeyMatterAccessView(true, false, true, true));

        BuKeyMatter overdue2Days = matter(101L, "P1", "推进中", 50, today.minusDays(2));
        BuKeyMatter overdue5DaysP2 = matter(102L, "P2", "有风险", 30, today.minusDays(5));
        BuKeyMatter overdue5DaysP0 = matter(103L, "P0", "已阻塞", 20, today.minusDays(5));
        BuKeyMatter dueToday = matter(201L, "P1", "推进中", 80, today);
        BuKeyMatter dueIn7Days = matter(202L, "P0", "未开始", 10, today.plusDays(7));
        BuKeyMatter dueIn3Days = matter(203L, "P2", "推进中", 60, today.plusDays(3));
        BuKeyMatter dueIn8DaysOutOfWindow = matter(204L, "P0", "推进中", 40, today.plusDays(8));
        BuKeyMatter completedOverdue = matter(301L, "P0", "已完成", 100, today.minusDays(3));
        BuKeyMatter pausedDueToday = matter(302L, "P0", "已暂停", 40, today);
        BuKeyMatter softDeletedOverdue = matter(303L, "P0", "推进中", 40, today.minusDays(1));
        softDeletedOverdue.setDeletedAt(LocalDateTime.of(2026, 12, 26, 18, 0));
        BuKeyMatter otherOwnerOverdue = matter(304L, "P0", "推进中", 40, today.minusDays(4));
        otherOwnerOverdue.setOwnerId(16L);

        Project root = project(1L, "数字零售");
        Project child = project(3L, "会员中心");
        child.setParentId(1L);
        when(projectMapper.selectBatchIds(any())).thenAnswer(invocation -> {
            java.util.Collection<Long> ids = invocation.getArgument(0);
            if (ids.contains(3L)) {
                return List.of(child);
            }
            if (ids.contains(1L)) {
                return List.of(root);
            }
            return List.of();
        });
        when(matterMapper.selectList(any())).thenReturn(List.of(
                overdue2Days,
                overdue5DaysP2,
                overdue5DaysP0,
                dueToday,
                dueIn7Days,
                dueIn3Days,
                dueIn8DaysOutOfWindow,
                completedOverdue,
                pausedDueToday,
                softDeletedOverdue,
                otherOwnerOverdue));

        BuKeyMatterService.MyDeadlineReminderView view =
                service.getMyDeadlineReminders(7L, "owner", today);

        assertThat(view.today()).isEqualTo(today);
        assertThat(view.dueSoonWindowDays()).isEqualTo(7);
        assertThat(view.overdueCount()).isEqualTo(3);
        assertThat(view.overdue())
                .extracting(BuKeyMatterService.DeadlineReminderItem::id)
                .containsExactly(103L, 102L, 101L);
        assertThat(view.overdue().get(0).overdueDays()).isEqualTo(5);
        assertThat(view.overdue().get(0).projectName()).isEqualTo("数字零售-会员中心");
        assertThat(view.overdue().get(2).overdueDays()).isEqualTo(2);

        assertThat(view.dueSoonCount()).isEqualTo(3);
        assertThat(view.dueSoon())
                .extracting(BuKeyMatterService.DeadlineReminderItem::id)
                .containsExactly(201L, 203L, 202L);
        assertThat(view.dueSoon().get(0).remainingDays()).isZero();
        assertThat(view.dueSoon().get(1).remainingDays()).isEqualTo(3);
        assertThat(view.dueSoon().get(2).remainingDays()).isEqualTo(7);
        assertThat(view.dueSoon().get(2).reminderWindowDays()).isEqualTo(7);
    }

    @Test
    void resolveDueSoonLeadDaysCoversAllCycleTiersAndFallbacks() {
        LocalDate start = LocalDate.of(2026, 12, 1);

        assertThat(BuKeyMatterService.resolveDueSoonLeadDays(start, null, start)).isZero();
        assertThat(BuKeyMatterService.resolveDueSoonLeadDays(start, null, start.plusDays(1))).isZero();
        assertThat(BuKeyMatterService.resolveDueSoonLeadDays(start, null, start.plusDays(2))).isEqualTo(1);
        assertThat(BuKeyMatterService.resolveDueSoonLeadDays(start, null, start.plusDays(3))).isEqualTo(1);
        assertThat(BuKeyMatterService.resolveDueSoonLeadDays(start, null, start.plusDays(4))).isEqualTo(2);
        assertThat(BuKeyMatterService.resolveDueSoonLeadDays(start, null, start.plusDays(5))).isEqualTo(2);
        assertThat(BuKeyMatterService.resolveDueSoonLeadDays(start, null, start.plusDays(7))).isEqualTo(2);
        assertThat(BuKeyMatterService.resolveDueSoonLeadDays(start, null, start.plusDays(8))).isEqualTo(3);
        assertThat(BuKeyMatterService.resolveDueSoonLeadDays(start, null, start.plusDays(10))).isEqualTo(3);
        assertThat(BuKeyMatterService.resolveDueSoonLeadDays(start, null, start.plusDays(14))).isEqualTo(3);
        assertThat(BuKeyMatterService.resolveDueSoonLeadDays(start, null, start.plusDays(15))).isEqualTo(5);
        assertThat(BuKeyMatterService.resolveDueSoonLeadDays(start, null, start.plusDays(20))).isEqualTo(5);
        assertThat(BuKeyMatterService.resolveDueSoonLeadDays(start, null, start.plusDays(30))).isEqualTo(5);
        assertThat(BuKeyMatterService.resolveDueSoonLeadDays(start, null, start.plusDays(31))).isEqualTo(7);
        assertThat(BuKeyMatterService.resolveDueSoonLeadDays(start, null, start.plusDays(45))).isEqualTo(7);

        // startDate 为空时降级取 createdAt 对应的北京时间日期（5 天周期 -> 提前 2 天）
        assertThat(BuKeyMatterService.resolveDueSoonLeadDays(
                null, LocalDateTime.of(2026, 12, 22, 23, 30), LocalDate.of(2026, 12, 27)))
                .isEqualTo(2);

        // 无有效起点或起点晚于计划完成日 -> 兜底提前 3 天
        assertThat(BuKeyMatterService.resolveDueSoonLeadDays(null, null, start.plusDays(6)))
                .isEqualTo(3);
        assertThat(BuKeyMatterService.resolveDueSoonLeadDays(start.plusDays(10), null, start.plusDays(5)))
                .isEqualTo(3);
        assertThat(BuKeyMatterService.resolveDueSoonLeadDays(
                null, LocalDateTime.of(2026, 12, 28, 9, 0), LocalDate.of(2026, 12, 25)))
                .isEqualTo(3);
    }

    @Test
    void getMyDeadlineRemindersFiltersByDynamicCycleWindowAndSkipsUnstartedMatters() {
        LocalDate today = LocalDate.of(2026, 12, 27);
        when(accessService.resolveAccess(7L, "owner"))
                .thenReturn(new com.bu.management.vo.BuKeyMatterAccessView(true, false, true, true));

        // 0天周期（当日创建当日到期）-> lead=0，今天触发
        BuKeyMatter sameDayDueToday = matterWithDates(401L, today, today, null);
        // 1天周期（今天开始明天到期）-> lead=0，remaining=1，今天不触发
        BuKeyMatter oneDayDueTomorrow = matterWithDates(402L, today, today.plusDays(1), null);
        // 5天周期刚启动（剩 4 天 > lead 2 天）-> 不触发
        BuKeyMatter fiveDayTooEarly = matterWithDates(403L, today.minusDays(1), today.plusDays(4), null);
        // 5天周期进入 T-2（剩 2 天 <= lead 2 天）-> 触发
        BuKeyMatter fiveDayInWindow = matterWithDates(404L, today.minusDays(3), today.plusDays(2), null);
        // 无 startDate，降级 createdAt（10天周期 -> lead=3，剩 3 天）-> 触发
        BuKeyMatter createdAtTenDayInWindow = matterWithDates(
                405L, null, today.plusDays(3), LocalDateTime.of(2026, 12, 20, 18, 30));
        // 无 startDate，降级 createdAt（5天周期 -> lead=2，剩 3 天）-> 不触发
        BuKeyMatter createdAtFiveDayTooEarly = matterWithDates(
                406L, null, today.plusDays(3), LocalDateTime.of(2026, 12, 25, 9, 0));
        // 未开始事项（明天才开始，3天周期 -> lead=1，剩 4 天）-> 绝不误触发
        BuKeyMatter unstartedFuture = matterWithDates(407L, today.plusDays(1), today.plusDays(4), null);
        // 20天周期在 T-5 边界内 -> 触发；在 T-6 边界外 -> 不触发
        BuKeyMatter twentyDayInWindow = matterWithDates(408L, today.minusDays(15), today.plusDays(5), null);
        BuKeyMatter twentyDayTooEarly = matterWithDates(409L, today.minusDays(14), today.plusDays(6), null);
        // 45天长周期在 T-7 边界内 -> 触发
        BuKeyMatter fortyFiveDayInWindow = matterWithDates(410L, today.minusDays(38), today.plusDays(7), null);
        // 起点晚于计划完成日 -> 兜底提前 3 天（剩 3 天触发，剩 4 天不触发）
        BuKeyMatter invalidStartInFallback = matterWithDates(411L, today.plusDays(10), today.plusDays(3), null);
        invalidStartInFallback.setStatus(null);
        BuKeyMatter invalidStartOutFallback = matterWithDates(412L, today.plusDays(10), today.plusDays(4), null);

        when(matterMapper.selectList(any())).thenReturn(List.of(
                sameDayDueToday,
                oneDayDueTomorrow,
                fiveDayTooEarly,
                fiveDayInWindow,
                createdAtTenDayInWindow,
                createdAtFiveDayTooEarly,
                unstartedFuture,
                twentyDayInWindow,
                twentyDayTooEarly,
                fortyFiveDayInWindow,
                invalidStartInFallback,
                invalidStartOutFallback));

        BuKeyMatterService.MyDeadlineReminderView view =
                service.getMyDeadlineReminders(7L, "owner", today);

        assertThat(view.overdueCount()).isZero();
        assertThat(view.dueSoon())
                .extracting(BuKeyMatterService.DeadlineReminderItem::id)
                .containsExactly(401L, 404L, 405L, 411L, 408L, 410L);
        assertThat(view.dueSoon())
                .extracting(BuKeyMatterService.DeadlineReminderItem::reminderWindowDays)
                .containsExactly(0, 2, 3, 3, 5, 7);
    }

    private BuKeyMatter matterWithDates(
            Long id,
            LocalDate startDate,
            LocalDate plannedCompletionDate,
            LocalDateTime createdAt) {
        BuKeyMatter matter = new BuKeyMatter();
        matter.setId(id);
        matter.setTitle("动态周期事项" + id);
        matter.setOwnerId(7L);
        matter.setPriority("P1");
        matter.setStatus("推进中");
        matter.setProgress(50);
        matter.setStartDate(startDate);
        matter.setPlannedCompletionDate(plannedCompletionDate);
        matter.setCreatedAt(createdAt);
        return matter;
    }

    private Project project(Long id, String name) {
        Project project = new Project();
        project.setId(id);
        project.setName(name);
        return project;
    }
}

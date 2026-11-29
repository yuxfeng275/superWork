package com.bu.management.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.bu.management.config.ProjectContextProperties;
import com.bu.management.entity.Meeting;
import com.bu.management.entity.ProjectFact;
import com.bu.management.mapper.AiFileMapper;
import com.bu.management.mapper.BuKeyMatterMapper;
import com.bu.management.mapper.EmailMessageMapper;
import com.bu.management.mapper.MeetingMapper;
import com.bu.management.mapper.ProjectFactMapper;
import com.bu.management.mapper.ProjectMapper;
import com.bu.management.mapper.YunxiaoWorkitemCacheMapper;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.dao.DuplicateKeyException;

/**
 * 项目事实层：幂等键稳定、同一源对象只更新不重复、会议沿用上传人可见。
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class ProjectFactServiceTest {

    @Mock private ProjectFactMapper factMapper;
    @Mock private AiFileMapper fileMapper;
    @Mock private ProjectMapper projectMapper;
    @Mock private MeetingMapper meetingMapper;
    @Mock private EmailMessageMapper emailMessageMapper;
    @Mock private YunxiaoWorkitemCacheMapper workitemCacheMapper;
    @Mock private BuKeyMatterMapper keyMatterMapper;
    @Mock private ProjectFactAccessGuard projectFactAccessGuard;
    @Mock private MeetingProjectAttributionService meetingAttributionService;

    private ProjectFactService service;

    /** LambdaUpdateWrapper 解列名要有表信息，纯单元测试里自己初始化一次。 */
    @BeforeAll
    static void initTableInfo() {
        com.baomidou.mybatisplus.core.metadata.TableInfoHelper.initTableInfo(
                new org.apache.ibatis.builder.MapperBuilderAssistant(
                        new org.apache.ibatis.session.Configuration(), ""),
                ProjectFact.class);
    }

    @BeforeEach
    void setUp() {
        ProjectContextProperties properties = new ProjectContextProperties();
        properties.setMaxSourceRows(50);
        service = new ProjectFactService(factMapper, projectMapper, meetingMapper,
                emailMessageMapper, workitemCacheMapper, keyMatterMapper, properties,
                new ProjectFactPolicy(projectFactAccessGuard, fileMapper, factMapper), new FactRedactionService(),
                meetingAttributionService);
    }

    @Test
    void dedupeHashIsStableAndDistinct() {
        assertThat(ProjectFactService.dedupeHash("MEETING", "meeting:1"))
                .hasSize(64)
                .isEqualTo(ProjectFactService.dedupeHash("MEETING", "meeting:1"))
                .isNotEqualTo(ProjectFactService.dedupeHash("MEETING", "meeting:2"))
                .isNotEqualTo(ProjectFactService.dedupeHash("EMAIL", "meeting:1"));
    }

    @Test
    void digestKeepsTitleAndTruncates() {
        assertThat(ProjectFactService.digestOf("周会", "讨论了排期")).isEqualTo("周会 · 讨论了排期");
        assertThat(ProjectFactService.digestOf("", "只有正文")).isEqualTo("只有正文");
        assertThat(ProjectFactService.digestOf("标题", "")).isEqualTo("标题");
    }

    @Test
    void ingestMeetingInsertsOnceThenUpdates() {
        Meeting meeting = new Meeting();
        meeting.setId(7L);
        meeting.setProjectId(11L);
        meeting.setOwnerUserId(3L);
        meeting.setTitle("皇家项目周会");
        meeting.setMeetingDate(LocalDate.of(2026, 10, 23));
        meeting.setSummaryJson("{\"summary\":\"排期对齐\"}");
        meeting.setUpdatedAt(LocalDateTime.now());
        when(meetingMapper.selectList(any())).thenReturn(List.of(meeting));
        when(emailMessageMapper.selectList(any())).thenReturn(List.of());
        when(workitemCacheMapper.selectList(any())).thenReturn(List.of());
        when(keyMatterMapper.selectList(any())).thenReturn(List.of());
        when(factMapper.selectOne(any())).thenReturn(null);
        when(factMapper.insert(any(ProjectFact.class))).thenReturn(1);

        int changed = service.ingestProject(11L, LocalDateTime.now().minusDays(1));

        assertThat(changed).isEqualTo(1);
        ArgumentCaptor<ProjectFact> captor = ArgumentCaptor.forClass(ProjectFact.class);
        verify(factMapper).insert(captor.capture());
        ProjectFact inserted = captor.getValue();
        assertThat(inserted.getSourceType()).isEqualTo(ProjectFactService.SOURCE_MEETING);
        assertThat(inserted.getSourceRef()).isEqualTo("meeting:7");
        // 会议 v1 口径：只有上传人可见
        assertThat(inserted.getVisibility()).isEqualTo(ProjectFactService.VISIBILITY_OWNER);
        assertThat(inserted.getDedupeHash()).isEqualTo(ProjectFactService.dedupeHash("MEETING", "meeting:7"));
        assertThat(inserted.getDigest()).contains("皇家项目周会");
    }

    @Test
    void ingestSameMeetingTwiceUpdatesInsteadOfInserting() {
        Meeting meeting = new Meeting();
        meeting.setId(7L);
        meeting.setProjectId(11L);
        meeting.setTitle("皇家项目周会");
        meeting.setMeetingDate(LocalDate.of(2026, 10, 23));
        meeting.setUpdatedAt(LocalDateTime.now());
        when(meetingMapper.selectList(any())).thenReturn(List.of(meeting));
        when(emailMessageMapper.selectList(any())).thenReturn(List.of());
        when(workitemCacheMapper.selectList(any())).thenReturn(List.of());
        when(keyMatterMapper.selectList(any())).thenReturn(List.of());
        ProjectFact existing = new ProjectFact();
        existing.setId(99L);
        when(factMapper.selectOne(any(Wrapper.class))).thenReturn(existing);

        service.ingestProject(11L, LocalDateTime.now().minusDays(1));

        verify(factMapper, never()).insert(any(ProjectFact.class));
        assertThat(existing.getTitle()).isEqualTo("皇家项目周会");
    }

    @Test
    void secondSubmitterCannotStealActorOrVisibility() {
        when(factMapper.selectOne(any(Wrapper.class))).thenReturn(null);
        when(factMapper.insert(any(ProjectFact.class))).thenReturn(1);

        // userA 投递同一份文件：项目可见
        int first = service.appendManual(11L, ProjectFactService.SOURCE_FILE_UPLOAD, "sha256:abc", 3L,
                LocalDateTime.now(), "报价单.xlsx", "第一版内容", ProjectFactService.VISIBILITY_PROJECT);
        assertThat(first).isEqualTo(1);
        ArgumentCaptor<ProjectFact> captor = ArgumentCaptor.forClass(ProjectFact.class);
        verify(factMapper).insert(captor.capture());
        ProjectFact stored = captor.getValue();
        assertThat(stored.getActorId()).isEqualTo(3L);
        assertThat(stored.getVisibility()).isEqualTo(ProjectFactService.VISIBILITY_PROJECT);

        // userB 重传同一 sha256：命中已有事实，行数不变，归属与可见性仍属于 A
        when(factMapper.selectOne(any(Wrapper.class))).thenReturn(stored);
        when(factMapper.updateById(any(ProjectFact.class))).thenReturn(1);
        int second = service.appendManual(11L, ProjectFactService.SOURCE_FILE_UPLOAD, "sha256:abc", 4L,
                LocalDateTime.now().plusMinutes(5), "抄来的报价单.xlsx", "第二版内容",
                ProjectFactService.VISIBILITY_PROJECT);

        assertThat(second).isEqualTo(1);
        verify(factMapper, times(1)).insert(any(ProjectFact.class));
        assertThat(stored.getActorId()).isEqualTo(3L);
        assertThat(stored.getVisibility()).isEqualTo(ProjectFactService.VISIBILITY_PROJECT);
        // 内容仍然可以刷新（幂等不新增行）
        assertThat(stored.getTitle()).isEqualTo("抄来的报价单.xlsx");
        assertThat(stored.getBody()).isEqualTo("第二版内容");
    }

    @Test
    void sameSubmitterCanUpdateOwnFact() {
        when(factMapper.selectOne(any(Wrapper.class))).thenReturn(null);
        when(factMapper.insert(any(ProjectFact.class))).thenReturn(1);
        service.appendManual(11L, ProjectFactService.SOURCE_CHAT_EXPORT, "chat:42", 3L,
                LocalDateTime.now(), "客户群聊记录", "旧内容", ProjectFactService.VISIBILITY_OWNER);
        ArgumentCaptor<ProjectFact> captor = ArgumentCaptor.forClass(ProjectFact.class);
        verify(factMapper).insert(captor.capture());
        ProjectFact stored = captor.getValue();

        when(factMapper.selectOne(any(Wrapper.class))).thenReturn(stored);
        when(factMapper.updateById(any(ProjectFact.class))).thenReturn(1);
        int updated = service.appendManual(11L, ProjectFactService.SOURCE_CHAT_EXPORT, "chat:42", 3L,
                LocalDateTime.now().plusMinutes(5), "客户群聊记录（补全）", "新内容",
                ProjectFactService.VISIBILITY_PROJECT);

        assertThat(updated).isEqualTo(1);
        verify(factMapper, times(1)).insert(any(ProjectFact.class));
        assertThat(stored.getActorId()).isEqualTo(3L);
        assertThat(stored.getTitle()).isEqualTo("客户群聊记录（补全）");
        assertThat(stored.getBody()).isEqualTo("新内容");
        assertThat(stored.getVisibility()).isEqualTo(ProjectFactService.VISIBILITY_PROJECT);
    }

    @Test
    void fileFactInsertRaceFallsBackToExistingFact() {
        ProjectFact existing = new ProjectFact();
        existing.setId(99L);
        existing.setProjectId(11L);
        existing.setSourceType(ProjectFactService.SOURCE_FILE_UPLOAD);
        existing.setSourceRef("file:1");
        existing.setActorId(3L);
        existing.setVisibility(ProjectFactService.VISIBILITY_PROJECT);
        existing.setDedupeHash(ProjectFactService.dedupeHash(
                ProjectFactService.SOURCE_FILE_UPLOAD, "file:1"));
        when(factMapper.selectOne(any(Wrapper.class))).thenReturn(null, existing);
        when(factMapper.insert(any(ProjectFact.class)))
                .thenThrow(new DuplicateKeyException("uk_fact_hash"));
        when(factMapper.updateById(any(ProjectFact.class))).thenReturn(1);

        int changed = service.upsertFileFact(11L, 3L, 1L, "纪要.md", "并发写入的正文",
                LocalDateTime.now(), ProjectFactService.VISIBILITY_PROJECT);

        assertThat(changed).isEqualTo(1);
        verify(factMapper).insert(any(ProjectFact.class));
        verify(factMapper).updateById(existing);
        assertThat(existing.getTitle()).isEqualTo("纪要.md");
        assertThat(existing.getBody()).isEqualTo("并发写入的正文");
        assertThat(existing.getActorId()).isEqualTo(3L);
    }

    @Test
    void appendManualInsertConflictKeepsOriginalReaction() {
        when(factMapper.selectOne(any(Wrapper.class))).thenReturn(null);
        when(factMapper.insert(any(ProjectFact.class)))
                .thenThrow(new DuplicateKeyException("uk_fact_hash"));

        assertThatThrownBy(() -> service.appendManual(11L, ProjectFactService.SOURCE_FILE_UPLOAD,
                "file:1", 3L, LocalDateTime.now(), "纪要.md", "正文",
                ProjectFactService.VISIBILITY_PROJECT))
                .isInstanceOf(DuplicateKeyException.class);
        verify(factMapper, never()).updateById(any(ProjectFact.class));
    }

    @Test
    void queryForNightProjectUsesNightShareablePolicy() {
        ProjectFactPolicy nightPolicy = org.mockito.Mockito.mock(ProjectFactPolicy.class);
        when(nightPolicy.canRead(5L, 11L)).thenReturn(true);
        ProjectFact row = fact(1L, ProjectFactService.VISIBILITY_PROJECT, 3L);
        when(factMapper.selectList(any())).thenReturn(List.of(row));
        when(nightPolicy.visibleForNightProject(5L, 11L, List.of(row))).thenReturn(List.of(row));
        ProjectContextProperties properties = new ProjectContextProperties();
        properties.setMaxSourceRows(50);
        ProjectFactService nightService = new ProjectFactService(factMapper, projectMapper,
                meetingMapper, emailMessageMapper, workitemCacheMapper, keyMatterMapper, properties,
                nightPolicy, new FactRedactionService(), meetingAttributionService);

        assertThat(nightService.queryForNightProject(5L, 11L, null, null, 10))
                .containsExactly(row);
        verify(nightPolicy).visibleForNightProject(5L, 11L, List.of(row));
        verify(nightPolicy, never()).visible(any(), any(), any());
    }

    @Test
    void queryProjectShareableUsesInternalProjectPolicy() {
        ProjectFactPolicy internalPolicy = org.mockito.Mockito.mock(ProjectFactPolicy.class);
        ProjectFact row = fact(1L, ProjectFactService.VISIBILITY_PROJECT, 3L);
        when(factMapper.selectList(any())).thenReturn(List.of(row));
        when(internalPolicy.visibleProjectShareableFiles(11L, List.of(row)))
                .thenReturn(List.of(row));
        ProjectContextProperties properties = new ProjectContextProperties();
        properties.setMaxSourceRows(50);
        ProjectFactService internalService = new ProjectFactService(factMapper, projectMapper,
                meetingMapper, emailMessageMapper, workitemCacheMapper, keyMatterMapper, properties,
                internalPolicy, new FactRedactionService(), meetingAttributionService);

        assertThat(internalService.queryProjectShareable(11L, null, null, 10))
                .containsExactly(row);
        verify(internalPolicy).visibleProjectShareableFiles(11L, List.of(row));
    }

    @Test
    void findVisibleByIdHidesInvisibleAndCrossProject() {
        ProjectFact ownerFact = fact(9L, ProjectFactService.VISIBILITY_OWNER, 3L);
        when(factMapper.selectById(9L)).thenReturn(ownerFact);

        assertThat(service.findVisibleById(3L, 11L, 9L)).isSameAs(ownerFact);
        assertThat(service.findVisibleById(4L, 11L, 9L)).isNull();
        assertThat(service.findVisibleById(3L, 12L, 9L)).isNull();
        assertThat(service.findVisibleById(3L, 11L, 10L)).isNull();
    }

    @Test
    void ingestWithoutProjectIdIsNoop() {
        assertThat(service.ingestProject(null, LocalDateTime.now())).isZero();
        verify(meetingMapper, never()).selectList(any());
    }

    @Test
    void queryForAgentReturnsEmptyForNonMemberWithoutHittingDb() {
        when(projectFactAccessGuard.canRead(7L, 11L)).thenReturn(false);

        assertThat(service.queryForAgent(7L, 11L, null, null, 10)).isEmpty();
        // 准入不通过就不查库（不靠 SQL 条件兼做准入）
        verify(factMapper, never()).selectList(any());
    }

    @Test
    void queryForAgentFiltersByPolicyForMember() {
        when(projectFactAccessGuard.canRead(5L, 11L)).thenReturn(true);
        ProjectFact projectVisible = fact(1L, ProjectFactService.VISIBILITY_PROJECT, 3L);
        ProjectFact othersOwner = fact(2L, ProjectFactService.VISIBILITY_OWNER, 3L);
        ProjectFact company = fact(3L, ProjectFactService.VISIBILITY_COMPANY, 3L);
        when(factMapper.selectList(any())).thenReturn(List.of(projectVisible, othersOwner, company));
        // 成员但非管理者：PRIVATE_COMPANY 按 canWrite 一档判（这里给 true，验证策略真的生效）
        when(projectFactAccessGuard.canWrite(5L, 11L)).thenReturn(true);

        assertThat(service.queryForAgent(5L, 11L, List.of(ProjectFactService.SOURCE_MEETING),
                LocalDateTime.now().minusDays(3), 10))
                .extracting(ProjectFact::getId).containsExactly(1L, 3L);
    }

    @Test
    void queryForAgentHidesPrivateCompanyWhenWriteDenied() {
        when(projectFactAccessGuard.canRead(5L, 11L)).thenReturn(true);
        when(projectFactAccessGuard.canWrite(5L, 11L)).thenReturn(false);
        ProjectFact projectVisible = fact(1L, ProjectFactService.VISIBILITY_PROJECT, 3L);
        ProjectFact company = fact(3L, ProjectFactService.VISIBILITY_COMPANY, 3L);
        when(factMapper.selectList(any())).thenReturn(List.of(projectVisible, company));

        assertThat(service.queryForAgent(5L, 11L, null, null, 10))
                .extracting(ProjectFact::getId).containsExactly(1L);
    }

    @Test
    @DisplayName("保留期清理：只清 body，事实行与 title/digest/source_ref 保留")
    void purgeBodiesOnlyClearsBody() {
        when(factMapper.update(isNull(), any())).thenReturn(3);

        int purged = service.purgeBodies(LocalDateTime.now().minusDays(180),
                List.of(ProjectFactService.SOURCE_FILE_UPLOAD, ProjectFactService.SOURCE_CHAT_EXPORT));

        assertThat(purged).isEqualTo(3);
        ArgumentCaptor<LambdaUpdateWrapper<ProjectFact>> captor =
                ArgumentCaptor.forClass(LambdaUpdateWrapper.class);
        verify(factMapper).update(isNull(), captor.capture());
        // SET 子句只能动 body：标题、摘要、溯源与事实行本身全部保留
        String setSql = captor.getValue().getSqlSet();
        assertThat(setSql).contains("body=").doesNotContain("title", "digest", "source_ref");
        // 且 body 绑的是 null（占位符渲染成 null 参数）
        assertThat(captor.getValue().getParamNameValuePairs().values()).containsNull();
        // WHERE 只限定这两类来源 + 到期时间（列名渲染成属性名，取值看参数表）
        String whereSql = captor.getValue().getSqlSegment();
        assertThat(whereSql).contains("sourceType IN", "happenedAt <");
        assertThat(captor.getValue().getParamNameValuePairs().values())
                .contains(ProjectFactService.SOURCE_FILE_UPLOAD, ProjectFactService.SOURCE_CHAT_EXPORT);
    }

    @Test
    @DisplayName("保留期清理：入参不完整直接 0，不动库")
    void purgeBodiesIgnoresEmptyArguments() {
        assertThat(service.purgeBodies(null, List.of(ProjectFactService.SOURCE_FILE_UPLOAD))).isZero();
        assertThat(service.purgeBodies(LocalDateTime.now(), List.of())).isZero();
        verify(factMapper, never()).update(any(), any());
    }

    @Test
    @DisplayName("质量判定：body 空且 digest 短于 40 算低质")
    void qualityOfUsesBodyAndDigestLength() {
        assertThat(service.qualityOf(factWith(ProjectFactService.VISIBILITY_PROJECT, null, "短标题")))
                .isFalse();
        // 边界：digest 恰好 40 字算合格
        assertThat(service.qualityOf(factWith(ProjectFactService.VISIBILITY_PROJECT, null,
                "一".repeat(40)))).isTrue();
        assertThat(service.qualityOf(factWith(ProjectFactService.VISIBILITY_PROJECT, null,
                "一".repeat(39)))).isFalse();
        // body 有内容：即便 digest 短也算合格（原文还在，能回查）
        assertThat(service.qualityOf(factWith(ProjectFactService.VISIBILITY_PROJECT, "正文", "标题")))
                .isTrue();
        assertThat(service.qualityOf(null)).isFalse();
    }

    private ProjectFact factWith(String visibility, String body, String digest) {
        ProjectFact fact = new ProjectFact();
        fact.setId(1L);
        fact.setProjectId(11L);
        fact.setVisibility(visibility);
        fact.setBody(body);
        fact.setDigest(digest);
        return fact;
    }

    private ProjectFact fact(Long id, String visibility, Long actorId) {
        ProjectFact fact = new ProjectFact();
        fact.setId(id);
        fact.setProjectId(11L);
        fact.setVisibility(visibility);
        fact.setActorId(actorId);
        fact.setTitle("事实" + id);
        return fact;
    }

    @Test
    @DisplayName("夜间可用候选：无项目读权限时零读事实")
    void nightUsableWithoutAccessReadsNothing() {
        when(projectFactAccessGuard.canRead(5L, 11L)).thenReturn(false);

        assertThat(service.queryForNightUsable(5L, 11L, null, null, 10)).isEmpty();
        verify(factMapper, never()).selectList(any());
    }

    @Test
    @DisplayName("夜间可用候选分页过滤：可见性过滤让整页变空后仍能读到下一页公开事实")
    void nightUsablePagesPastInvisibleFullPage() {
        when(projectFactAccessGuard.canRead(5L, 11L)).thenReturn(true);
        List<ProjectFact> invisible = new java.util.ArrayList<>();
        for (long i = 1; i <= 100; i++) {
            ProjectFact fact = new ProjectFact();
            fact.setId(i);
            fact.setProjectId(11L);
            fact.setSourceType("NOTE");
            fact.setVisibility(ProjectFactService.VISIBILITY_OWNER);
            fact.setActorId(999L);
            invisible.add(fact);
        }
        ProjectFact legal = new ProjectFact();
        legal.setId(701L);
        legal.setProjectId(11L);
        legal.setSourceType("NOTE");
        legal.setVisibility(ProjectFactService.VISIBILITY_PROJECT);
        when(factMapper.selectList(any())).thenReturn(invisible, List.of(legal));

        List<ProjectFact> result = service.queryForNightUsable(5L, 11L, null, null, 10);

        assertThat(result).extracting(ProjectFact::getId).containsExactly(701L);
        verify(factMapper, times(2)).selectList(any());
    }

    @Test
    @DisplayName("夜间可用候选分页过滤：前置私有项占满一页后仍能找到后续合法资料")
    void nightUsablePagesPastPrivateFacts() {
        when(projectFactAccessGuard.canRead(5L, 11L)).thenReturn(true);
        when(projectFactAccessGuard.canWrite(5L, 11L)).thenReturn(true);
        List<ProjectFact> privatePrefix = new java.util.ArrayList<>();
        for (long i = 1; i <= 100; i++) {
            ProjectFact fact = new ProjectFact();
            fact.setId(i);
            fact.setProjectId(11L);
            fact.setSourceType("NOTE");
            fact.setVisibility(ProjectFactService.VISIBILITY_OWNER);
            fact.setActorId(5L);
            privatePrefix.add(fact);
        }
        ProjectFact legal = new ProjectFact();
        legal.setId(501L);
        legal.setProjectId(11L);
        legal.setSourceType("NOTE");
        legal.setVisibility(ProjectFactService.VISIBILITY_PROJECT);
        when(factMapper.selectList(any())).thenReturn(privatePrefix, List.of(legal));

        List<ProjectFact> result = service.queryForNightUsable(5L, 11L, null, null, 10);

        assertThat(result).extracting(ProjectFact::getId).containsExactly(501L);
        verify(factMapper, times(2)).selectList(any());
    }
}

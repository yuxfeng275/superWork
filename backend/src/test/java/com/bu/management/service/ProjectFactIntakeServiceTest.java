package com.bu.management.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.bu.management.config.ProjectContextProperties;
import com.bu.management.entity.AiFile;
import com.bu.management.controller.ProjectFactIntakeController;
import com.bu.management.entity.ProjectFact;
import com.bu.management.mapper.AiFileMapper;
import com.bu.management.mapper.BuKeyMatterMapper;
import com.bu.management.mapper.EmailMessageMapper;
import com.bu.management.mapper.MeetingMapper;
import com.bu.management.mapper.ProjectFactMapper;
import com.bu.management.mapper.ProjectMapper;
import com.bu.management.mapper.YunxiaoWorkitemCacheMapper;
import com.bu.management.service.FactSummaryService;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockMultipartFile;
import org.mockito.quality.Strictness;

/**
 * 投递入口：同一文件重传只一条事实、聊天批量写一条且保留每句、可见性缺省为 PROJECT。
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class ProjectFactIntakeServiceTest {

    @Mock private ProjectFactMapper factMapper;
    @Mock private AiFileMapper fileMapper;
    @Mock private ProjectMapper projectMapper;
    @Mock private MeetingMapper meetingMapper;
    @Mock private EmailMessageMapper emailMessageMapper;
    @Mock private YunxiaoWorkitemCacheMapper workitemCacheMapper;
    @Mock private BuKeyMatterMapper keyMatterMapper;
    @Mock private ProjectFactAccessGuard projectFactAccessGuard;
    @Mock private MeetingProjectAttributionService meetingAttributionService;
    @Mock private FileUploadLockService uploadLock;
    @Mock private AiFileService aiFileService;

    @TempDir Path tempDir;

    private ProjectFactStorage storage;
    private ProjectFactPolicy factPolicy;
    private ProjectFactService factService;
    private ProjectFactIntakeService intakeService;

    /** 内存里的一条事实：模拟 dedupe_hash 唯一约束。 */
    private final AtomicReference<ProjectFact> stored = new AtomicReference<>();
    private final AtomicLong idSeq = new AtomicLong(100);

    /** LambdaQueryWrapper 解列名要有表信息，纯单元测试里自己初始化一次。 */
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
        properties.setFactStorageDir(tempDir.resolve("facts").toString());
        properties.setFactMaxFileMb(50);
        properties.setMaxSourceRows(50);
        storage = new ProjectFactStorage(properties);
        factPolicy = new ProjectFactPolicy(projectFactAccessGuard, fileMapper, factMapper);
        factService = new ProjectFactService(factMapper, projectMapper,
                meetingMapper, emailMessageMapper, workitemCacheMapper, keyMatterMapper, properties,
                factPolicy, new FactRedactionService(), meetingAttributionService);
        when(projectFactAccessGuard.canWrite(anyLong(), anyLong())).thenReturn(true);
        when(uploadLock.runLocked(anyLong(), any())).thenAnswer(invocation -> {
            Supplier<?> action = invocation.getArgument(1);
            return action.get();
        });
        intakeService = new ProjectFactIntakeService(factService, storage, factPolicy, uploadLock,
                fileMapper, aiFileService);

        when(factMapper.insert(any(ProjectFact.class))).thenAnswer(inv -> {
            ProjectFact fact = inv.getArgument(0);
            fact.setId(idSeq.incrementAndGet());
            stored.set(fact);
            return 1;
        });
        when(factMapper.updateById(any(ProjectFact.class))).thenAnswer(inv -> {
            stored.set(inv.getArgument(0));
            return 1;
        });
        when(factMapper.selectOne(any())).thenAnswer(inv -> stored.get());
        when(factMapper.selectById(anyLong())).thenAnswer(inv -> stored.get());
    }

    @Test
    void legacyFileTwiceWritesOnlyOneFact() throws Exception {
        byte[] content = "会议纪要第一行\n第二行".getBytes(StandardCharsets.UTF_8);
        String sha = sha256Hex(content);
        ProjectFact legacy = legacyFact(sha, 3L);
        legacy.setVisibility(ProjectFactService.VISIBILITY_PROJECT);
        legacy.setTitle("纪要.md");
        legacy.setBody("会议纪要第一行\n第二行");
        stored.set(legacy);
        when(factMapper.selectList(any())).thenReturn(List.of(legacy));

        ProjectFact first = intakeService.intakeFile(11L, 3L, "纪要.md",
                new ByteArrayInputStream(content), null, null, null);
        ProjectFact second = intakeService.intakeFile(11L, 3L, "纪要.md",
                new ByteArrayInputStream(content), null, null, null);

        // 历史旧键重传：不新增事实，两次都更新原事实
        verify(factMapper, times(0)).insert(any(ProjectFact.class));
        verify(factMapper, times(2)).updateById(any(ProjectFact.class));
        assertThat(first.getSourceRef())
                .startsWith("file:11:")
                .isEqualTo(second.getSourceRef());
        assertThat(second.getSourceType()).isEqualTo(ProjectFactService.SOURCE_FILE_UPLOAD);
        // 文本类文件抽头部正文
        assertThat(second.getBody()).contains("会议纪要第一行");
        assertThat(second.getTitle()).isEqualTo("纪要.md");
        // 落盘文件名 = sha256 前 16 位 + 扩展名
        String name = second.getSourceRef().substring(second.getSourceRef().lastIndexOf(':') + 1);
        Path disk = tempDir.resolve("facts").resolve("11").resolve(name.substring(0, 16) + ".md");
        assertThat(Files.exists(disk)).isTrue();
        assertThat(Files.size(disk)).isEqualTo(content.length);
        verify(uploadLock, times(2)).runLocked(eq(11L), any());
    }

    @Test
    @DisplayName("旧上传：同 SHA 历史 OWNER 属于别人时，move/append/回执前拒绝且清理临时文件")
    void oldIntakeRejectsOtherOwnersLegacyFactBeforeMove() throws Exception {
        byte[] content = "旧上传历史正文".getBytes(StandardCharsets.UTF_8);
        String sha = sha256Hex(content);
        ProjectFact legacy = legacyFact(sha, 6L);
        stored.set(legacy);
        when(factMapper.selectList(any())).thenReturn(List.of(legacy));

        assertThatThrownBy(() -> intakeService.intakeFile(11L, 5L, "纪要.md",
                new ByteArrayInputStream(content), null, null, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("无权");
        verify(factMapper, times(0)).insert(any(ProjectFact.class));
        verify(factMapper, times(0)).updateById(any(ProjectFact.class));
        assertThat(Files.walk(tempDir.resolve("facts")).filter(Files::isRegularFile).toList())
                .isEmpty();
    }

    @Test
    @DisplayName("旧上传：控制器外层放行后锁内撤权，拒绝且零 move/零事实写/临时文件清理")
    void oldIntakeRechecksWritePermissionInsideLock() throws Exception {
        byte[] content = "锁内撤权正文".getBytes(StandardCharsets.UTF_8);
        ProjectFact legacy = legacyFact(sha256Hex(content), 5L);
        legacy.setVisibility(ProjectFactService.VISIBILITY_PROJECT);
        stored.set(legacy);
        when(factMapper.selectList(any())).thenReturn(List.of(legacy));
        // 第一次是控制器外部检查，第二次是拿锁后的复验。
        when(projectFactAccessGuard.canWrite(5L, 11L)).thenReturn(true, false);
        ProjectFactStorage spyStorage = spy(storage);
        ProjectFactIntakeService guarded = new ProjectFactIntakeService(
                factService, spyStorage, factPolicy, uploadLock, fileMapper, aiFileService);
        ProjectFactIntakeController controller = new ProjectFactIntakeController(guarded,
                mock(FactSummaryService.class), projectFactAccessGuard, factPolicy);
        MockMultipartFile file = new MockMultipartFile(
                "file", "纪要.md", "text/plain", content);

        ResponseEntity<?> response = controller.upload(11L, file, null, null, null, 5L);

        assertThat(response.getStatusCode().value()).isEqualTo(400);
        verify(spyStorage, never()).commit(any());
        verify(factMapper, never()).insert(any(ProjectFact.class));
        verify(factMapper, never()).updateById(any(ProjectFact.class));
        assertThat(Files.walk(tempDir.resolve("facts")).filter(Files::isRegularFile).toList())
                .isEmpty();
    }

    @Test
    @DisplayName("旧上传：能读但非原投递人明确收窄时，commit 前拒绝且不更新事实")
    void oldIntakeForeignNarrowingDoesNotMoveOrUpdate() throws Exception {
        byte[] content = "旧上传可读但不可收窄".getBytes(StandardCharsets.UTF_8);
        String sha = sha256Hex(content);
        ProjectFact legacy = legacyFact(sha, 5L);
        legacy.setVisibility(ProjectFactService.VISIBILITY_PROJECT);
        legacy.setTitle("旧标题");
        legacy.setBody("旧正文");
        stored.set(legacy);
        when(factMapper.selectList(any())).thenReturn(List.of(legacy));
        ProjectFactStorage spyStorage = spy(storage);
        ProjectFactIntakeService guarded = new ProjectFactIntakeService(
                factService, spyStorage, factPolicy, uploadLock, fileMapper, aiFileService);

        assertThatThrownBy(() -> guarded.intakeFile(11L, 6L, "纪要.md",
                new ByteArrayInputStream(content), null, ProjectFactService.VISIBILITY_OWNER, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("不能把更窄");
        verify(spyStorage, never()).commit(any());
        verify(factMapper, never()).updateById(any(ProjectFact.class));
        assertThat(stored.get().getTitle()).isEqualTo("旧标题");
        assertThat(stored.get().getBody()).isEqualTo("旧正文");
        assertThat(Files.walk(tempDir.resolve("facts")).filter(Files::isRegularFile).toList())
                .isEmpty();
    }

    @Test
    @DisplayName("投递箱新文件：首次投递走统一存储并保留显式可见性")
    void newFileUsesUnifiedStoreWithExplicitVisibility() throws Exception {
        byte[] content = "旧上传显式可见性".getBytes(StandardCharsets.UTF_8);
        String sha = sha256Hex(content);
        AiFile file = new AiFile();
        file.setId(11L);
        file.setProjectId(11L);
        file.setOwnerUserId(5L);
        file.setVisibility(ProjectFactService.VISIBILITY_PROJECT);
        ProjectFact persisted = new ProjectFact();
        persisted.setId(99L);
        persisted.setProjectId(11L);
        persisted.setSourceType(ProjectFactService.SOURCE_FILE_UPLOAD);
        persisted.setSourceRef("file:11");
        persisted.setActorId(5L);
        persisted.setVisibility(ProjectFactService.VISIBILITY_COMPANY);
        when(fileMapper.selectBatchIds(any())).thenReturn(List.of(file));
        when(aiFileService.storeStagedInLock(anyLong(), anyLong(), anyString(), any(Path.class),
                anyLong(), anyString(), any(), anyString(), any(), any()))
                .thenAnswer(invocation -> {
                    stored.set(persisted);
                    return new AiFileService.StoredFile(file, 99L, false);
                });

        ProjectFact result = intakeService.intakeFile(11L, 5L, "纪要.md",
                new ByteArrayInputStream(content), null, ProjectFactService.VISIBILITY_COMPANY, null);

        assertThat(result.getFileId()).isEqualTo(11L);
        assertThat(result.getVisibility()).isEqualTo(ProjectFactService.VISIBILITY_COMPANY);
        ArgumentCaptor<AiFileService.FactDetails> details =
                ArgumentCaptor.forClass(AiFileService.FactDetails.class);
        verify(aiFileService).storeStagedInLock(anyLong(), anyLong(), anyString(), any(Path.class),
                anyLong(), anyString(), any(), anyString(), any(), details.capture());
        assertThat(details.getValue().visibility())
                .isEqualTo(ProjectFactService.VISIBILITY_COMPANY);
        assertThat(details.getValue().title()).isEqualTo("纪要.md");
    }

    @Test
    @DisplayName("旧上传：普通命名未指定可见性重传，OWNER 保持且走原键")
    void oldIntakeAllowsLegacyOwnerAndKeepsOldReference() throws Exception {
        byte[] content = "旧上传合法正文".getBytes(StandardCharsets.UTF_8);
        String sha = sha256Hex(content);
        ProjectFact legacy = legacyFact(sha, 5L);
        stored.set(legacy);
        when(factMapper.selectList(any())).thenReturn(List.of(legacy));

        ProjectFact result = intakeService.intakeFile(11L, 5L, "纪要.md",
                new ByteArrayInputStream(content), null, null, null);

        assertThat(result.getSourceRef()).isEqualTo("file:11:" + sha);
        assertThat(result.getSourceType()).isEqualTo(ProjectFactService.SOURCE_FILE_UPLOAD);
        assertThat(result.getActorId()).isEqualTo(5L);
        assertThat(result.getVisibility()).isEqualTo(ProjectFactService.VISIBILITY_OWNER);
        assertThat(stored.get().getVisibility()).isEqualTo(ProjectFactService.VISIBILITY_OWNER);
        assertThat(factPolicy.visible(5L, 11L, List.of(result))).containsExactly(result);
        assertThat(factPolicy.visible(6L, 11L, List.of(result))).isEmpty();
        assertThat(Files.exists(tempDir.resolve("facts").resolve("11")
                .resolve(sha.substring(0, 16) + ".md"))).isTrue();
        verify(factMapper).updateById(any(ProjectFact.class));
    }

    @Test
    void chatBatchWritesOneFactKeepingEveryLine() {
        List<ProjectFactIntakeService.ChatMessage> messages = List.of(
                new ProjectFactIntakeService.ChatMessage("张三", "2026-10-23 10:00", "排期今天定"),
                new ProjectFactIntakeService.ChatMessage("李四", "2026-10-23 10:05", "明天给客户答复"));

        ProjectFact fact = intakeService.intakeChat(11L, 3L, messages, null);

        assertThat(fact.getSourceType()).isEqualTo(ProjectFactService.SOURCE_CHAT_EXPORT);
        assertThat(fact.getTitle()).isEqualTo("聊天记录 2 条");
        assertThat(fact.getSourceRef()).startsWith("chat:11:");
        assertThat(fact.getBody())
                .contains("[2026-10-23 10:00] 张三: 排期今天定")
                .contains("[2026-10-23 10:05] 李四: 明天给客户答复");
        verify(factMapper, times(1)).insert(any(ProjectFact.class));

        // 同一段记录重传不新增
        intakeService.intakeChat(11L, 3L, messages, null);
        verify(factMapper, times(1)).insert(any(ProjectFact.class));
        verify(factMapper, times(1)).updateById(any(ProjectFact.class));
    }

    @Test
    void visibilityDefaultsToProject() {
        ProjectFact fact = intakeService.intakeNote(11L, 3L, "客户口头要求", "周五前交付", null);

        assertThat(fact.getVisibility()).isEqualTo(ProjectFactService.VISIBILITY_PROJECT);
        assertThat(fact.getSourceType()).isEqualTo(ProjectFactService.SOURCE_NOTE);
        assertThat(fact.getSourceRef()).startsWith("note:");
        assertThat(fact.getDigest()).contains("客户口头要求");

        ProjectFact company = intakeService.intakeNote(11L, 3L, "内部口径", null, "PRIVATE_COMPANY");
        assertThat(company.getVisibility()).isEqualTo(ProjectFactService.VISIBILITY_COMPANY);
    }

    @Test
    void listWithoutTypesDoesNotNarrowSourceType() {
        when(factMapper.selectList(any())).thenReturn(List.of());

        intakeService.list(11L, null, 50);

        // 不传 types = 不过滤来源：KEY_MATTER / WORKITEM / MEETING / EMAIL 必须照样查得到，
        // 否则制品详情里的证据会全变成「不可见或已删除」
        assertThat(capturedQuerySegment()).doesNotContain("sourceType");
    }

    @Test
    void listWithTypesFiltersToGivenSources() {
        when(factMapper.selectList(any())).thenReturn(List.of());

        intakeService.list(11L, "KEY_MATTER,WORKITEM", 50);

        String segment = capturedQuerySegment();
        assertThat(segment).contains("sourceType");
        verify(factMapper, times(1)).selectList(any());
    }

    /** 取最近一次 selectList 的 where 片段，用来断言到底有没有按来源过滤。 */
    private String capturedQuerySegment() {
        @SuppressWarnings("unchecked")
        ArgumentCaptor<com.baomidou.mybatisplus.core.conditions.Wrapper<ProjectFact>> captor =
                ArgumentCaptor.forClass(com.baomidou.mybatisplus.core.conditions.Wrapper.class);
        verify(factMapper).selectList(captor.capture());
        return captor.getValue().getSqlSegment();
    }

    @Test
    void noteRequiresTitleAndChatRequiresMessages() {
        assertThatThrownBy(() -> intakeService.intakeNote(11L, 3L, " ", "正文", null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("标题");
        assertThatThrownBy(() -> intakeService.intakeChat(11L, 3L, List.of(), null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("聊天记录");
    }

    private ProjectFact legacyFact(String sha, Long actorId) {
        ProjectFact fact = new ProjectFact();
        fact.setId(501L);
        fact.setProjectId(11L);
        fact.setSourceType(ProjectFactService.SOURCE_FILE_UPLOAD);
        fact.setSourceRef("file:11:" + sha);
        fact.setActorId(actorId);
        fact.setVisibility(ProjectFactService.VISIBILITY_OWNER);
        fact.setHappenedAt(java.time.LocalDateTime.now().minusDays(1));
        fact.setTitle("旧事实");
        fact.setDigest("旧事实");
        fact.setDedupeHash(ProjectFactService.dedupeHash(
                ProjectFactService.SOURCE_FILE_UPLOAD, fact.getSourceRef()));
        return fact;
    }

    private static String sha256Hex(byte[] content) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(content));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}

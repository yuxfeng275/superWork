package com.bu.management.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.bu.management.entity.AiFile;
import com.bu.management.entity.ProjectFact;
import com.bu.management.mapper.AiFileMapper;
import com.bu.management.mapper.ProjectFactMapper;
import com.bu.management.service.objectstore.ObjectStore;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDateTime;
import java.util.HexFormat;
import java.util.List;
import java.util.function.Supplier;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.apache.ibatis.session.Configuration;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.test.util.ReflectionTestUtils;

/**
 * 文件原文/列表/重复投递的可见性边界：列表条件先于 LIMIT，下载在打开 ObjectStore 前判定，
 * 重复投递命中既有档案时在读取对象和返回 IDs 前判定。
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class AiFileServiceVisibilityTest {

    private static final Long PROJECT_ID = 11L;
    private static final Long MEMBER_ID = 5L;
    private static final Long OTHER_OWNER_ID = 6L;

    @Mock private AiFileMapper fileMapper;
    @Mock private ObjectStore objectStore;
    @Mock private ProjectFactAccessGuard accessGuard;
    @Mock private ProjectFactService factService;
    @Mock private ProjectFactMapper factMapper;
    @Mock private FileUploadLockService uploadLock;

    private AiFileService service;

    @BeforeAll
    static void initTableInfo() {
        TableInfoHelper.initTableInfo(
                new MapperBuilderAssistant(new Configuration(), ""), AiFile.class);
    }

    @BeforeEach
    void setUp() {
        ProjectFactPolicy policy = new ProjectFactPolicy(accessGuard, fileMapper, factMapper);
        when(uploadLock.runLocked(anyLong(), any())).thenAnswer(invocation -> {
            Supplier<?> action = invocation.getArgument(1);
            return action.get();
        });
        service = new AiFileService(fileMapper, objectStore, accessGuard, factService, policy,
                uploadLock);
        ReflectionTestUtils.setField(service, "maxFileMb", 5);
        when(accessGuard.canRead(MEMBER_ID, PROJECT_ID)).thenReturn(true);
        when(accessGuard.canWrite(MEMBER_ID, PROJECT_ID)).thenReturn(true);
        when(accessGuard.isProjectManager(MEMBER_ID, PROJECT_ID)).thenReturn(false);
    }

    @Test
    @DisplayName("列表：普通成员不带 PRIVATE_COMPANY 全量条件，限域交给 SQL 先于 LIMIT")
    void listUsesScopedQueryWithLimit() {
        when(fileMapper.selectVisibleByProject(anyLong(), anyLong(), anyBoolean(), anyInt()))
                .thenReturn(List.of());

        service.list(MEMBER_ID, PROJECT_ID, 10);

        verify(fileMapper).selectVisibleByProject(PROJECT_ID, MEMBER_ID, false, 10);
    }

    @Test
    @DisplayName("列表：项目负责人/管理角色才放开 PRIVATE_COMPANY 全量条件")
    void listAllowsPrivateCompanyForManager() {
        when(accessGuard.isProjectManager(MEMBER_ID, PROJECT_ID)).thenReturn(true);
        when(fileMapper.selectVisibleByProject(anyLong(), anyLong(), anyBoolean(), anyInt()))
                .thenReturn(List.of());

        service.list(MEMBER_ID, PROJECT_ID, 10);

        verify(fileMapper).selectVisibleByProject(PROJECT_ID, MEMBER_ID, true, 10);
    }

    @Test
    @DisplayName("下载：文件 OWNER/撤权时在 ObjectStore 打开前拒绝")
    void downloadRejectsBeforeOpeningObjectStore() {
        AiFile owned = file(31L, OTHER_OWNER_ID, ProjectFactService.VISIBILITY_OWNER);
        when(fileMapper.selectById(31L)).thenReturn(owned);

        assertThatThrownBy(() -> service.download(MEMBER_ID, 31L))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("无权");
        verifyNoInteractions(objectStore);

        AiFile projectFile = file(32L, OTHER_OWNER_ID, ProjectFactService.VISIBILITY_PROJECT);
        when(fileMapper.selectById(32L)).thenReturn(projectFile);
        when(accessGuard.canRead(MEMBER_ID, PROJECT_ID)).thenReturn(false);

        assertThatThrownBy(() -> service.download(MEMBER_ID, 32L))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("无权");
        verifyNoInteractions(objectStore);

        // file=PROJECT + 事实=OWNER（非原投递人）：同样在打开 ObjectStore 前拒绝
        AiFile projectWithOwnerFact = file(33L, OTHER_OWNER_ID,
                ProjectFactService.VISIBILITY_PROJECT);
        when(fileMapper.selectById(33L)).thenReturn(projectWithOwnerFact);
        when(accessGuard.canRead(MEMBER_ID, PROJECT_ID)).thenReturn(true);
        when(factMapper.selectList(any())).thenReturn(List.of(
                ownerFact(33L, OTHER_OWNER_ID)));

        assertThatThrownBy(() -> service.download(MEMBER_ID, 33L))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("无权");
        verifyNoInteractions(objectStore);
    }

    @Test
    @DisplayName("重复投递：既有 OWNER 档案对非投递人不读对象、不回 IDs")
    void duplicateUploadDoesNotLeakOwnerFile() {
        AiFile owned = file(41L, OTHER_OWNER_ID, ProjectFactService.VISIBILITY_OWNER);
        when(fileMapper.selectOne(any())).thenReturn(owned);

        assertThatThrownBy(() -> store())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("无权");
        verifyNoInteractions(objectStore);
        verify(factService, never()).find(anyString(), anyString());
        verify(factService, never()).upsertFileFact(anyLong(), anyLong(), anyLong(), anyString(),
                anyString(), any(), anyString(), anyBoolean());
        verify(fileMapper, never()).updateById(any(AiFile.class));
    }

    @Test
    @DisplayName("重复投递：文件 PROJECT 但事实 OWNER 时也不读对象、不回 IDs")
    void duplicateUploadDoesNotLeakNarrowerFact() {
        AiFile projectFile = file(42L, OTHER_OWNER_ID, ProjectFactService.VISIBILITY_PROJECT);
        when(fileMapper.selectOne(any())).thenReturn(projectFile);
        when(factMapper.selectList(any())).thenReturn(List.of(ownerFact(42L, OTHER_OWNER_ID)));

        assertThatThrownBy(() -> store())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("无权");
        verifyNoInteractions(objectStore);
        verify(factService, never()).upsertFileFact(anyLong(), anyLong(), anyLong(), anyString(),
                anyString(), any(), anyString(), anyBoolean());
        verify(fileMapper, never()).updateById(any(AiFile.class));
    }

    @Test
    @DisplayName("统一上传：没有 ai_file 行时，合法旧 OWNER 事实对其他成员在写对象前拒绝")
    void unifiedUploadRejectsLegacyOwnerFactBeforeWritingObject() {
        when(fileMapper.selectOne(any())).thenReturn(null);
        String sha = sha256Hex("同一份内容".getBytes(StandardCharsets.UTF_8));
        when(factMapper.selectList(any())).thenReturn(List.of(legacyFact(sha, OTHER_OWNER_ID)));

        assertThatThrownBy(() -> store())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("无权");
        verifyNoInteractions(objectStore);
        verify(fileMapper, never()).insert(any(AiFile.class));
        verify(factService, never()).upsertFileFact(anyLong(), anyLong(), anyLong(), anyString(),
                anyString(), any(), anyString(), anyBoolean());
    }

    @Test
    @DisplayName("统一上传：合法旧 OWNER 事实的原投递人仍可正常建档")
    void unifiedUploadAllowsLegacyOwner() {
        when(fileMapper.selectOne(any())).thenReturn(null);
        String sha = sha256Hex("同一份内容".getBytes(StandardCharsets.UTF_8));
        when(factMapper.selectList(any())).thenReturn(List.of(legacyFact(sha, MEMBER_ID)));
        when(fileMapper.insert(any(AiFile.class))).thenAnswer(invocation -> {
            AiFile file = invocation.getArgument(0);
            file.setId(51L);
            return 1;
        });
        when(factService.upsertFileFact(anyLong(), anyLong(), anyLong(), anyString(), anyString(),
                any(), anyString(), anyBoolean())).thenReturn(1);
        ProjectFact fact = new ProjectFact();
        fact.setId(88L);
        when(factService.find(ProjectFactService.SOURCE_FILE_UPLOAD, "file:51"))
                .thenReturn(fact);
        when(factService.findVisibleById(anyLong(), anyLong(), anyLong())).thenReturn(fact);

        AiFileService.StoredFile stored = store();

        assertThat(stored.file().getId()).isEqualTo(51L);
        assertThat(stored.factId()).isEqualTo(88L);
        assertThat(stored.deduped()).isFalse();
        verify(fileMapper).insert(any(AiFile.class));
        verify(factService).upsertFileFact(anyLong(), anyLong(), anyLong(), anyString(),
                anyString(), any(), anyString(), anyBoolean());
    }

    private AiFileService.StoredFile store() {
        byte[] content = "同一份内容".getBytes(StandardCharsets.UTF_8);
        return service.store(MEMBER_ID, PROJECT_ID, "新名字.txt",
                new ByteArrayInputStream(content), "text/plain", content.length, "UPLOAD", null);
    }

    private ProjectFact legacyFact(String sha, Long actorId) {
        ProjectFact fact = new ProjectFact();
        fact.setId(501L);
        fact.setProjectId(PROJECT_ID);
        fact.setSourceType(ProjectFactService.SOURCE_FILE_UPLOAD);
        fact.setSourceRef("file:" + PROJECT_ID + ":" + sha);
        fact.setActorId(actorId);
        fact.setVisibility(ProjectFactService.VISIBILITY_OWNER);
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

    private ProjectFact ownerFact(Long fileId, Long actorId) {
        ProjectFact fact = new ProjectFact();
        fact.setId(99L + fileId);
        fact.setProjectId(PROJECT_ID);
        fact.setSourceType(ProjectFactService.SOURCE_FILE_UPLOAD);
        fact.setSourceRef("file:" + fileId);
        fact.setActorId(actorId);
        fact.setVisibility(ProjectFactService.VISIBILITY_OWNER);
        return fact;
    }

    private AiFile file(Long id, Long ownerUserId, String visibility) {
        AiFile file = new AiFile();
        file.setId(id);
        file.setProjectId(PROJECT_ID);
        file.setOwnerUserId(ownerUserId);
        file.setFilename("旧名字.md");
        file.setContentType("text/markdown");
        file.setSizeBytes(4L);
        file.setSha256("a".repeat(64));
        file.setObjectKey("11/aa/" + "a".repeat(64));
        file.setSource("UPLOAD");
        file.setVisibility(visibility);
        file.setCreatedAt(LocalDateTime.now().minusDays(1));
        file.setUpdatedAt(LocalDateTime.now().minusDays(1));
        return file;
    }

}

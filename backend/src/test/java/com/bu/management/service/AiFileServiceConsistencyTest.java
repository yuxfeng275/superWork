package com.bu.management.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.baomidou.mybatisplus.core.conditions.AbstractWrapper;
import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.bu.management.config.ProjectContextProperties;
import com.bu.management.entity.AiFile;
import com.bu.management.entity.ProjectFact;
import com.bu.management.mapper.AiFileMapper;
import com.bu.management.mapper.BuKeyMatterMapper;
import com.bu.management.mapper.EmailMessageMapper;
import com.bu.management.mapper.MeetingMapper;
import com.bu.management.mapper.ProjectFactMapper;
import com.bu.management.mapper.ProjectMapper;
import com.bu.management.mapper.YunxiaoWorkitemCacheMapper;
import com.bu.management.service.objectstore.LocalObjectStore;
import com.bu.management.service.objectstore.ObjectStore;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.apache.ibatis.session.Configuration;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.test.util.ReflectionTestUtils;

/**
 * 统一空间落盘的一致性：用内存表 + 真实本地对象存储模拟持久化，验证并发、失败重试和老引用。
 *
 * <p>不做真实文件/凭据/外网访问；这里只证明 data id、对象键与 {@code file:<id>} 事实在
 * 同项目重复、不同项目、中断后重试时始终指向同一份可下载内容。
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class AiFileServiceConsistencyTest {

    private static final byte[] CONTENT =
            "合拍统一空间并发去重验证正文\n第二行用于摘要。".getBytes(StandardCharsets.UTF_8);

    @Mock private AiFileMapper fileMapper;
    @Mock private ProjectFactAccessGuard accessGuard;
    @Mock private ProjectFactMapper factMapper;
    @Mock private ProjectMapper projectMapper;
    @Mock private MeetingMapper meetingMapper;
    @Mock private EmailMessageMapper emailMessageMapper;
    @Mock private YunxiaoWorkitemCacheMapper workitemCacheMapper;
    @Mock private BuKeyMatterMapper keyMatterMapper;
    @Mock private MeetingProjectAttributionService meetingAttributionService;
    @Mock private FileUploadLockService uploadLock;

    @TempDir Path tempDir;

    private AiFileService service;
    private ProjectFactService factService;
    private ProjectFactPolicy factPolicy;

    /** 键 = projectId|sha256，模拟 uk_file_sha。 */
    private final Map<String, AiFile> files = new HashMap<>();
    /** 键 = dedupe_hash，模拟 uk_fact_hash。 */
    private final Map<String, ProjectFact> facts = new HashMap<>();
    private final AtomicLong fileIds = new AtomicLong(10);
    private final AtomicLong factIds = new AtomicLong(100);
    private final AtomicInteger fileInsertFailures = new AtomicInteger();
    private final Object fileLock = new Object();
    private final Object factLock = new Object();

    /** LambdaQueryWrapper 解列名要有表信息；测试里显式初始化，才能从 wrapper 取到参数。 */
    @BeforeAll
    static void initTableInfo() {
        TableInfoHelper.initTableInfo(
                new MapperBuilderAssistant(new Configuration(), ""), AiFile.class);
        TableInfoHelper.initTableInfo(
                new MapperBuilderAssistant(new Configuration(), ""), ProjectFact.class);
    }

    @BeforeEach
    void setUp() {
        ProjectContextProperties properties = new ProjectContextProperties();
        properties.setMaxSourceRows(50);
        factPolicy = new ProjectFactPolicy(accessGuard, fileMapper, factMapper);
        factService = new ProjectFactService(factMapper, projectMapper, meetingMapper,
                emailMessageMapper, workitemCacheMapper, keyMatterMapper, properties,
                factPolicy, new FactRedactionService(), meetingAttributionService);
        when(uploadLock.runLocked(anyLong(), any())).thenAnswer(invocation -> {
            Supplier<?> action = invocation.getArgument(1);
            return action.get();
        });
        service = new AiFileService(fileMapper, new LocalObjectStore(tempDir), accessGuard,
                factService, factPolicy, uploadLock);
        ReflectionTestUtils.setField(service, "maxFileMb", 5);
        when(accessGuard.canWrite(anyLong(), anyLong())).thenReturn(true);
        when(accessGuard.canRead(anyLong(), anyLong())).thenReturn(true);

        when(fileMapper.selectOne(any())).thenAnswer(invocation -> {
            Wrapper<?> wrapper = invocation.getArgument(0);
            Long projectId = longParam(wrapper);
            String sha = stringParam(wrapper, 64);
            synchronized (fileLock) {
                return files.get(fileKey(projectId, sha));
            }
        });
        when(fileMapper.insert(any(AiFile.class))).thenAnswer(invocation -> {
            AiFile file = invocation.getArgument(0);
            if (consume(fileInsertFailures)) {
                throw new IllegalStateException("模拟元数据写失败");
            }
            synchronized (fileLock) {
                String key = fileKey(file.getProjectId(), file.getSha256());
                if (files.containsKey(key)) {
                    throw new DuplicateKeyException("uk_file_sha");
                }
                file.setId(fileIds.incrementAndGet());
                files.put(key, file);
            }
            return 1;
        });
        when(fileMapper.updateById(any(AiFile.class))).thenAnswer(invocation -> {
            AiFile file = invocation.getArgument(0);
            synchronized (fileLock) {
                files.put(fileKey(file.getProjectId(), file.getSha256()), file);
            }
            return 1;
        });
        when(fileMapper.selectById(anyLong())).thenAnswer(invocation -> {
            Long id = invocation.getArgument(0);
            synchronized (fileLock) {
                return files.values().stream()
                        .filter(file -> id.equals(file.getId()))
                        .findFirst()
                        .orElse(null);
            }
        });
        when(fileMapper.selectBatchIds(any())).thenAnswer(invocation -> {
            synchronized (fileLock) {
                return new ArrayList<>(files.values());
            }
        });
        when(fileMapper.selectList(any())).thenAnswer(invocation -> {
            synchronized (fileLock) {
                return new ArrayList<>(files.values());
            }
        });

        when(factMapper.selectOne(any())).thenAnswer(invocation -> {
            Wrapper<?> wrapper = invocation.getArgument(0);
            String hash = stringParam(wrapper, 64);
            synchronized (factLock) {
                return facts.get(hash);
            }
        });
        when(factMapper.insert(any(ProjectFact.class))).thenAnswer(invocation -> {
            ProjectFact fact = invocation.getArgument(0);
            synchronized (factLock) {
                if (facts.containsKey(fact.getDedupeHash())) {
                    throw new DuplicateKeyException("uk_fact_hash");
                }
                fact.setId(factIds.incrementAndGet());
                facts.put(fact.getDedupeHash(), fact);
            }
            return 1;
        });
        when(factMapper.updateById(any(ProjectFact.class))).thenAnswer(invocation -> {
            ProjectFact fact = invocation.getArgument(0);
            synchronized (factLock) {
                facts.put(fact.getDedupeHash(), fact);
            }
            return 1;
        });
        when(factMapper.selectById(anyLong())).thenAnswer(invocation -> {
            Long id = invocation.getArgument(0);
            synchronized (factLock) {
                return facts.values().stream()
                        .filter(fact -> id.equals(fact.getId()))
                        .findFirst()
                        .orElse(null);
            }
        });
        when(factMapper.selectList(any())).thenReturn(List.of());
    }

    @Test
    @DisplayName("同项目同字节并发投递：同一 fileId、同一对象键、同一 factId")
    void sameProjectConcurrentUploadsConvergeToOneFileAndFact() throws Exception {
        int threads = 8;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<AiFileService.StoredFile>> futures = new ArrayList<>(threads);
        for (int i = 0; i < threads; i++) {
            final int index = i;
            futures.add(pool.submit(() -> {
                ready.countDown();
                if (!start.await(5, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("并发起点超时");
                }
                return store(index % 2 == 0 ? 7L : 8L, 1L,
                        index % 2 == 0 ? "会议纪要.md" : "会议纪要.txt",
                        CONTENT, index % 2 == 0 ? "UPLOAD" : "EMAIL", "ref-" + index);
            }));
        }
        assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
        start.countDown();
        List<AiFileService.StoredFile> results = new ArrayList<>(threads);
        try {
            for (Future<AiFileService.StoredFile> future : futures) {
                results.add(future.get(15, TimeUnit.SECONDS));
            }
        } finally {
            pool.shutdownNow();
        }

        Set<Long> fileIds = results.stream()
                .map(result -> result.file().getId())
                .collect(Collectors.toSet());
        Set<Long> factIds = results.stream()
                .map(AiFileService.StoredFile::factId)
                .collect(Collectors.toSet());
        assertThat(fileIds).hasSize(1);
        assertThat(factIds).hasSize(1).doesNotContainNull();

        Long fileId = fileIds.iterator().next();
        Long factId = factIds.iterator().next();
        AiFile storedFile;
        synchronized (fileLock) {
            assertThat(files).hasSize(1);
            storedFile = files.values().iterator().next();
        }
        assertThat(storedFile.getId()).isEqualTo(fileId);
        String sha = sha256Hex(CONTENT);
        assertThat(storedFile.getObjectKey())
                .isEqualTo("1/" + sha.substring(0, 2) + "/" + sha);
        assertThat(Files.readAllBytes(tempDir.resolve(storedFile.getObjectKey())))
                .isEqualTo(CONTENT);
        // 同内容不同文件名/扩展名也只写一把 canonical 键，不留输家扩展名孤儿对象。
        assertThat(Files.walk(tempDir).filter(Files::isRegularFile).count()).isEqualTo(1);

        ProjectFact storedFact;
        synchronized (factLock) {
            assertThat(facts).hasSize(1);
            storedFact = facts.values().iterator().next();
        }
        assertThat(storedFact.getId()).isEqualTo(factId);
        assertThat(storedFact.getSourceRef()).isEqualTo("file:" + fileId);
        assertThat(storedFact.getProjectId()).isEqualTo(1L);
    }

    @Test
    @DisplayName("不同项目同字节不合并：各自 fileId、对象键与事实")
    void sameBytesInDifferentProjectsStaySeparate() throws Exception {
        AiFileService.StoredFile first = store(7L, 1L, "a.md", CONTENT, "UPLOAD", null);
        AiFileService.StoredFile second = store(7L, 2L, "b.md", CONTENT, "UPLOAD", null);

        assertThat(first.file().getId()).isNotEqualTo(second.file().getId());
        assertThat(first.factId()).isNotEqualTo(second.factId());
        String sha = sha256Hex(CONTENT);
        String canonicalSuffix = sha.substring(0, 2) + "/" + sha;
        assertThat(first.file().getObjectKey()).isEqualTo("1/" + canonicalSuffix);
        assertThat(second.file().getObjectKey()).isEqualTo("2/" + canonicalSuffix);
        assertThat(Files.readAllBytes(tempDir.resolve(first.file().getObjectKey())))
                .isEqualTo(CONTENT);
        assertThat(Files.readAllBytes(tempDir.resolve(second.file().getObjectKey())))
                .isEqualTo(CONTENT);

        synchronized (fileLock) {
            assertThat(files).hasSize(2);
        }
        synchronized (factLock) {
            assertThat(facts).hasSize(2);
            assertThat(facts.values().stream().map(ProjectFact::getProjectId)
                    .collect(Collectors.toSet())).containsExactlyInAnyOrder(1L, 2L);
            assertThat(facts.values().stream().map(ProjectFact::getSourceRef)
                    .collect(Collectors.toSet())).containsExactlyInAnyOrder(
                            "file:" + first.file().getId(), "file:" + second.file().getId());
        }
    }

    @Test
    @DisplayName("既有已持久档案缺事实：按原投递人补齐，不新建档案")
    void retryAfterPersistedFileWithoutFactKeepsOwner() {
        String sha = sha256Hex(CONTENT);
        String objectKey = "1/" + sha.substring(0, 2) + "/" + sha;
        AiFile row = existingFile(41L, 1L, 7L, "原稿.md", sha, objectKey);
        synchronized (fileLock) {
            files.put(fileKey(1L, sha), row);
        }

        AiFileService.StoredFile retry = store(8L, 1L, "转发稿.txt", CONTENT, "EMAIL", "msg-9");

        assertThat(retry.deduped()).isTrue();
        assertThat(retry.file().getId()).isEqualTo(row.getId());
        assertThat(retry.file().getFilename()).isEqualTo("原稿.md");
        assertThat(retry.file().getOwnerUserId()).isEqualTo(7L);
        assertThat(retry.factId()).isNotNull();
        synchronized (fileLock) {
            assertThat(files).hasSize(1);
        }
        synchronized (factLock) {
            assertThat(facts).hasSize(1);
            ProjectFact fact = facts.values().iterator().next();
            assertThat(fact.getId()).isEqualTo(retry.factId());
            assertThat(fact.getSourceRef()).isEqualTo("file:" + row.getId());
            // 重试者是 8，但事实归属必须沿用首次投递人 7。
            assertThat(fact.getActorId()).isEqualTo(7L);
        }
        verify(fileMapper, never()).insert(any(AiFile.class));
    }

    @Test
    @DisplayName("元数据写失败：不返回成功；重试只落一行并补齐事实")
    void retryAfterMetadataWriteFailureCreatesOneFileAndFact() throws Exception {
        fileInsertFailures.set(1);

        assertThatThrownBy(() -> store(7L, 1L, "原稿.md", CONTENT, "UPLOAD", null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("文件投递失败");
        synchronized (fileLock) {
            assertThat(files).isEmpty();
        }
        synchronized (factLock) {
            assertThat(facts).isEmpty();
        }

        AiFileService.StoredFile retry = store(7L, 1L, "原稿.md", CONTENT, "UPLOAD", null);

        assertThat(retry.deduped()).isFalse();
        assertThat(retry.file().getId()).isNotNull();
        assertThat(retry.factId()).isNotNull();
        synchronized (fileLock) {
            assertThat(files).hasSize(1);
        }
        synchronized (factLock) {
            assertThat(facts).hasSize(1);
        }
        assertThat(Files.readAllBytes(tempDir.resolve(retry.file().getObjectKey())))
                .isEqualTo(CONTENT);
    }

    @Test
    @DisplayName("元数据已存在但对象缺失：按老 object_key 补写，重试仍返回同一档案")
    void dedupeRepairsMissingObjectAtExistingKey() throws Exception {
        String sha = sha256Hex(CONTENT);
        String oldKey = "1/" + sha.substring(0, 2) + "/" + sha + ".md";
        AiFile old = existingFile(41L, 1L, 7L, "旧稿.md", sha, oldKey);
        synchronized (fileLock) {
            files.put(fileKey(1L, sha), old);
        }
        assertThat(Files.exists(tempDir.resolve(oldKey))).isFalse();

        AiFileService.StoredFile retry = store(8L, 1L, "新稿.txt", CONTENT, "EMAIL", "msg-1");

        assertThat(retry.deduped()).isTrue();
        assertThat(retry.file().getId()).isEqualTo(41L);
        assertThat(retry.file().getFilename()).isEqualTo("旧稿.md");
        assertThat(retry.file().getObjectKey()).isEqualTo(oldKey);
        assertThat(retry.factId()).isNotNull();
        assertThat(Files.readAllBytes(tempDir.resolve(oldKey))).isEqualTo(CONTENT);

        AiFileService.DownloadedFile downloaded = service.download(7L, 41L);
        assertThat(downloaded.file().getObjectKey()).isEqualTo(oldKey);
        try (InputStream content = downloaded.content()) {
            assertThat(content.readAllBytes()).isEqualTo(CONTENT);
        }
    }

    @Test
    @DisplayName("对象读取超时/权限故障按失败保留，不盲覆盖也不返回成功")
    void unreadableObjectIsNotOverwritten() {
        String sha = sha256Hex(CONTENT);
        String key = "1/" + sha.substring(0, 2) + "/" + sha + ".md";
        AiFile old = existingFile(42L, 1L, 7L, "旧稿.md", sha, key);
        synchronized (fileLock) {
            files.put(fileKey(1L, sha), old);
        }

        UnreadableObjectStore readTimeout = new UnreadableObjectStore(false);
        assertThatThrownBy(() -> serviceWith(readTimeout).store(8L, 1L, "新稿.txt",
                new ByteArrayInputStream(CONTENT), "text/markdown", CONTENT.length, "EMAIL", "msg-2"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("文件投递失败");
        assertThat(readTimeout.puts).isZero();

        UnreadableObjectStore permissionDenied = new UnreadableObjectStore(true);
        assertThatThrownBy(() -> serviceWith(permissionDenied).store(8L, 1L, "新稿.txt",
                new ByteArrayInputStream(CONTENT), "text/markdown", CONTENT.length, "EMAIL", "msg-3"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("文件投递失败");
        assertThat(permissionDenied.puts).isZero();

        assertThat(Files.exists(tempDir.resolve(key))).isFalse();
        synchronized (factLock) {
            assertThat(facts).isEmpty();
        }
    }

    @Test
    @DisplayName("已有对象截断或同长错内容：流式校验失败，不覆盖、不写事实")
    void corruptedExistingObjectIsRejectedWithoutOverwrite() throws Exception {
        String sha = sha256Hex(CONTENT);
        String key = "1/" + sha.substring(0, 2) + "/" + sha + ".md";
        AiFile old = existingFile(43L, 1L, 7L, "旧稿.md", sha, key);
        synchronized (fileLock) {
            files.put(fileKey(1L, sha), old);
        }
        Files.createDirectories(tempDir.resolve(key).getParent());

        CountingObjectStore store = new CountingObjectStore(new LocalObjectStore(tempDir));
        AiFileService candidate = serviceWith(store);

        Files.write(tempDir.resolve(key), Arrays.copyOf(CONTENT, CONTENT.length - 3));
        assertRejectedWithoutPut(candidate, store);

        byte[] sameLengthWrong = CONTENT.clone();
        sameLengthWrong[0] ^= 0x01;
        Files.write(tempDir.resolve(key), sameLengthWrong);
        assertRejectedWithoutPut(candidate, store);

        assertThat(store.puts).isZero();
        synchronized (factLock) {
            assertThat(facts).isEmpty();
        }
    }

    @Test
    @DisplayName("已有对象读到一半异常：失败且不覆盖、不写事实")
    void midReadFailureIsRejectedWithoutOverwrite() {
        String sha = sha256Hex(CONTENT);
        String key = "1/" + sha.substring(0, 2) + "/" + sha + ".md";
        AiFile old = existingFile(44L, 1L, 7L, "旧稿.md", sha, key);
        synchronized (fileLock) {
            files.put(fileKey(1L, sha), old);
        }

        MidReadFailureObjectStore store = new MidReadFailureObjectStore();
        assertThatThrownBy(() -> serviceWith(store).store(8L, 1L, "新稿.txt",
                new ByteArrayInputStream(CONTENT), "text/markdown", CONTENT.length, "EMAIL", "msg-4"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("文件投递失败");
        assertThat(store.puts).isZero();
        synchronized (factLock) {
            assertThat(facts).isEmpty();
        }
    }

    @Test
    @DisplayName("旧 file:project:sha 事实保留，新投递只新增 file:id 事实")
    void legacyFileFactReferenceRemainsUsable() {
        String legacyRef = "file:1:" + sha256Hex(CONTENT);
        ProjectFact legacy = new ProjectFact();
        legacy.setId(501L);
        legacy.setProjectId(1L);
        legacy.setSourceType(ProjectFactService.SOURCE_FILE_UPLOAD);
        legacy.setSourceRef(legacyRef);
        legacy.setActorId(3L);
        legacy.setHappenedAt(LocalDateTime.now().minusDays(2));
        legacy.setTitle("旧投递");
        legacy.setBody("旧正文");
        legacy.setDigest("旧投递");
        legacy.setVisibility(ProjectFactService.VISIBILITY_PROJECT);
        legacy.setDedupeHash(ProjectFactService.dedupeHash(
                ProjectFactService.SOURCE_FILE_UPLOAD, legacyRef));
        legacy.setCreatedAt(LocalDateTime.now().minusDays(2));
        legacy.setUpdatedAt(LocalDateTime.now().minusDays(2));
        synchronized (factLock) {
            facts.put(legacy.getDedupeHash(), legacy);
        }

        AiFileService.StoredFile stored = store(7L, 1L, "新稿.md", CONTENT, "UPLOAD", null);

        // 历史 legacy 事实优先复用，不新增 canonical 事实。
        assertThat(stored.factId()).isEqualTo(501L);
        synchronized (factLock) {
            assertThat(facts).hasSize(1);
            ProjectFact untouched = facts.get(legacy.getDedupeHash());
            assertThat(untouched).isSameAs(legacy);
            assertThat(untouched.getId()).isEqualTo(501L);
            assertThat(untouched.getSourceRef()).isEqualTo(legacyRef);
            assertThat(untouched.getTitle()).isEqualTo("旧投递");
            assertThat(untouched.getBody()).isEqualTo("旧正文");
        }
    }

    private void assertRejectedWithoutPut(AiFileService candidate, CountingObjectStore store) {
        assertThatThrownBy(() -> candidate.store(8L, 1L, "新稿.txt",
                new ByteArrayInputStream(CONTENT), "text/markdown", CONTENT.length, "EMAIL", "msg-5"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("文件投递失败");
        assertThat(store.puts).isZero();
    }

    private AiFileService.StoredFile store(long userId, long projectId, String filename,
            byte[] content, String source, String sourceRef) {
        return service.store(userId, projectId, filename, new ByteArrayInputStream(content),
                "text/markdown", content.length, source, sourceRef);
    }

    private AiFileService serviceWith(ObjectStore objectStore) {
        AiFileService other = new AiFileService(fileMapper, objectStore, accessGuard, factService,
                factPolicy, uploadLock);
        ReflectionTestUtils.setField(other, "maxFileMb", 5);
        return other;
    }

    private static AiFile existingFile(long id, long projectId, long ownerUserId,
            String filename, String sha, String objectKey) {
        AiFile file = new AiFile();
        file.setId(id);
        file.setProjectId(projectId);
        file.setOwnerUserId(ownerUserId);
        file.setFilename(filename);
        file.setContentType("text/markdown");
        file.setSizeBytes((long) CONTENT.length);
        file.setSha256(sha);
        file.setObjectKey(objectKey);
        file.setSource("UPLOAD");
        file.setVisibility(ProjectFactService.VISIBILITY_PROJECT);
        file.setCreatedAt(LocalDateTime.now().minusDays(1));
        file.setUpdatedAt(LocalDateTime.now().minusDays(1));
        return file;
    }

    private static String fileKey(Long projectId, String sha) {
        return projectId + "|" + sha;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> params(Wrapper<?> wrapper) {
        // eq() 的值在 getSqlSegment() 时才真正写进 paramNameValuePairs。
        wrapper.getSqlSegment();
        return ((AbstractWrapper<?, ?, ?>) wrapper).getParamNameValuePairs();
    }

    private static Long longParam(Wrapper<?> wrapper) {
        return params(wrapper).values().stream()
                .filter(Long.class::isInstance)
                .map(Long.class::cast)
                .findFirst()
                .orElse(null);
    }

    private static String stringParam(Wrapper<?> wrapper, int length) {
        return params(wrapper).values().stream()
                .filter(String.class::isInstance)
                .map(String.class::cast)
                .filter(value -> value.length() == length)
                .findFirst()
                .orElse(null);
    }

    private static boolean consume(AtomicInteger remaining) {
        while (true) {
            int current = remaining.get();
            if (current <= 0) {
                return false;
            }
            if (remaining.compareAndSet(current, current - 1)) {
                return true;
            }
        }
    }

    private static String sha256Hex(byte[] content) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(content));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 不可用", e);
        }
    }

    /** 合成一个对象存储：stat 或 open 失败，put 只计数，用来证明故障时不会盲覆盖。 */
    private static final class UnreadableObjectStore implements ObjectStore {

        private final boolean statFails;
        private int puts;

        private UnreadableObjectStore(boolean statFails) {
            this.statFails = statFails;
        }

        @Override
        public void put(String key, Path source, String contentType) {
            puts++;
        }

        @Override
        public boolean isMissing(String key) throws Exception {
            if (statFails) {
                throw new IOException("模拟对象存储权限不足");
            }
            return false;
        }

        @Override
        public InputStream open(String key) throws Exception {
            throw new IOException("模拟对象读取超时");
        }

        @Override
        public void delete(String key) {
        }
    }

    /** 包装真实本地对象存储，统计 put 次数，证明校验失败时没有补写。 */
    private static final class CountingObjectStore implements ObjectStore {

        private final ObjectStore delegate;
        private int puts;

        private CountingObjectStore(ObjectStore delegate) {
            this.delegate = delegate;
        }

        @Override
        public void put(String key, Path source, String contentType) throws Exception {
            puts++;
            delegate.put(key, source, contentType);
        }

        @Override
        public boolean isMissing(String key) throws Exception {
            return delegate.isMissing(key);
        }

        @Override
        public InputStream open(String key) throws Exception {
            return delegate.open(key);
        }

        @Override
        public void delete(String key) throws Exception {
            delegate.delete(key);
        }
    }

    /** 合成一个读到一半就抛 IOException 的对象流，put 只计数。 */
    private static final class MidReadFailureObjectStore implements ObjectStore {

        private int puts;

        @Override
        public void put(String key, Path source, String contentType) {
            puts++;
        }

        @Override
        public boolean isMissing(String key) {
            return false;
        }

        @Override
        public InputStream open(String key) {
            return new InputStream() {
                private int served;

                @Override
                public int read() throws IOException {
                    if (served >= 8) {
                        throw new IOException("模拟读取中途异常");
                    }
                    served++;
                    return 'x';
                }

                @Override
                public int read(byte[] buffer, int offset, int length) throws IOException {
                    if (served >= 8) {
                        throw new IOException("模拟读取中途异常");
                    }
                    int count = Math.min(length, 8 - served);
                    Arrays.fill(buffer, offset, offset + count, (byte) 'x');
                    served += count;
                    return count;
                }
            };
        }

        @Override
        public void delete(String key) {
        }
    }
}

package com.bu.management.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.MybatisSqlSessionFactoryBuilder;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.bu.management.config.ProjectContextProperties;
import com.bu.management.entity.AiFile;
import com.bu.management.entity.Project;
import com.bu.management.entity.ProjectFact;
import com.bu.management.mapper.AiFileMapper;
import com.bu.management.mapper.BuKeyMatterMapper;
import com.bu.management.mapper.EmailMessageMapper;
import com.bu.management.mapper.MeetingMapper;
import com.bu.management.mapper.ProjectFactMapper;
import com.bu.management.mapper.ProjectMapper;
import com.bu.management.mapper.YunxiaoWorkitemCacheMapper;
import com.bu.management.service.objectstore.LocalObjectStore;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.lang.reflect.InvocationTargetException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.HexFormat;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.session.SqlSessionFactory;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mybatis.spring.SqlSessionTemplate;
import org.mybatis.spring.transaction.SpringManagedTransactionFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.test.util.ReflectionTestUtils;

/**
 * 统一上传的真实事务落库：事实失败时新档案/事实一起回滚，物理对象仍按内容地址保留；
 * 后续成功提交一条档案一条事实，重复投递返回同 IDs；已提交的旧“档案缺事实”按原 owner 补齐。
 */
class AiFileTransactionPersistenceTest {

    private static final Long PROJECT = 11L;
    private static final byte[] CONTENT = "真实事务合成正文".getBytes(StandardCharsets.UTF_8);

    @TempDir Path tempDir;

    private JdbcDataSource dataSource;
    private Connection keeper;
    private SqlSessionTemplate sqlSessionTemplate;

    private AiFileMapper fileMapper;
    private ProjectFactMapper factMapper;
    private AiFileService aiFileService;
    private ProjectFactService factService;
    private ProjectFactIntakeService intakeService;
    private final AtomicBoolean failNextFactInsert = new AtomicBoolean();

    @BeforeAll
    static void initTableInfo() {
        TableInfoHelper.initTableInfo(
                new MapperBuilderAssistant(new MybatisConfiguration(), ""), AiFile.class);
        TableInfoHelper.initTableInfo(
                new MapperBuilderAssistant(new MybatisConfiguration(), ""), ProjectFact.class);
        TableInfoHelper.initTableInfo(
                new MapperBuilderAssistant(new MybatisConfiguration(), ""), Project.class);
    }

    @BeforeEach
    void setUp() throws SQLException {
        String database = "ai_file_tx_" + UUID.randomUUID().toString().replace("-", "");
        dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:" + database
                + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;LOCK_TIMEOUT=30000;NON_KEYWORDS=USER");
        dataSource.setUser("sa");
        dataSource.setPassword("");
        keeper = dataSource.getConnection();
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        jdbc.execute("CREATE TABLE project (id BIGINT PRIMARY KEY, name VARCHAR(100))");
        jdbc.update("INSERT INTO project (id, name) VALUES (?, ?)", PROJECT, "项目");
        createSchemas(jdbc);

        MybatisConfiguration configuration = new MybatisConfiguration();
        configuration.setMapUnderscoreToCamelCase(true);
        configuration.setEnvironment(new Environment(
                "ai-file-tx-test", new SpringManagedTransactionFactory(), dataSource));
        configuration.addMapper(AiFileMapper.class);
        configuration.addMapper(ProjectFactMapper.class);
        configuration.addMapper(ProjectMapper.class);
        SqlSessionFactory factory = new MybatisSqlSessionFactoryBuilder().build(configuration);
        sqlSessionTemplate = new SqlSessionTemplate(factory);
        fileMapper = sqlSessionTemplate.getMapper(AiFileMapper.class);
        ProjectFactMapper rawFactMapper = sqlSessionTemplate.getMapper(ProjectFactMapper.class);
        ProjectMapper projectMapper = sqlSessionTemplate.getMapper(ProjectMapper.class);
        factMapper = mock(ProjectFactMapper.class, invocation -> {
            if ("insert".equals(invocation.getMethod().getName())
                    && failNextFactInsert.compareAndSet(true, false)) {
                throw new IllegalStateException("模拟事实写失败");
            }
            try {
                return invocation.getMethod().invoke(rawFactMapper, invocation.getArguments());
            } catch (InvocationTargetException e) {
                throw e.getCause();
            }
        });

        ProjectFactAccessGuard accessGuard = mock(ProjectFactAccessGuard.class);
        when(accessGuard.canWrite(anyLong(), anyLong())).thenReturn(true);
        when(accessGuard.canRead(anyLong(), anyLong())).thenReturn(true);
        ProjectFactPolicy policy = new ProjectFactPolicy(accessGuard, fileMapper, factMapper);
        ProjectContextProperties properties = new ProjectContextProperties();
        properties.setMaxSourceRows(50);
        factService = new ProjectFactService(factMapper, projectMapper,
                mock(MeetingMapper.class), mock(EmailMessageMapper.class),
                mock(YunxiaoWorkitemCacheMapper.class), mock(BuKeyMatterMapper.class), properties,
                policy, new FactRedactionService(), mock(MeetingProjectAttributionService.class));
        FileUploadLockService uploadLock = new FileUploadLockService(projectMapper,
                new DataSourceTransactionManager(dataSource));
        aiFileService = new AiFileService(fileMapper, new LocalObjectStore(tempDir), accessGuard,
                factService, policy, uploadLock);
        ReflectionTestUtils.setField(aiFileService, "maxFileMb", 50);
        ProjectContextProperties intakeProperties = new ProjectContextProperties();
        intakeProperties.setFactStorageDir(tempDir.resolve("intake-facts").toString());
        intakeProperties.setFactMaxFileMb(50);
        intakeService = new ProjectFactIntakeService(factService, new ProjectFactStorage(intakeProperties),
                policy, uploadLock, fileMapper, aiFileService);
    }

    @AfterEach
    void tearDown() throws SQLException {
        if (keeper != null) {
            keeper.close();
        }
    }

    @Test
    @DisplayName("首次文件显式未知 visibility：写入前拒绝，零档案/事实/对象")
    void unknownVisibilityRejectedBeforeWrites() throws Exception {
        byte[] content = "未知范围合成正文".getBytes(StandardCharsets.UTF_8);

        for (String invalid : java.util.List.of("UNKNOWN", "PROJECT\t", "\t", " PROJECT\t ")) {
            assertThatThrownBy(() -> intakeService.intakeFile(PROJECT, 7L, "纪要.md",
                    new ByteArrayInputStream(content), null, invalid, null))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("无法确认文件可见性");
        }

        assertThat(fileMapper.selectCount(null)).isZero();
        assertThat(factMapper.selectCount(null)).isZero();
        assertThat(Files.walk(tempDir).filter(Files::isRegularFile).toList()).isEmpty();
    }

    @Test
    @DisplayName("正规小写/普通空格可见性通过，纯空格敏感名仍走默认 OWNER")
    void validVisibilityNormalizationStillWorks() throws Exception {
        ProjectFact lower = intakeService.intakeFile(PROJECT, 7L, "普通.md",
                new ByteArrayInputStream("小写范围正文".getBytes(StandardCharsets.UTF_8)),
                null, " private_company ", null);
        assertThat(lower.getVisibility()).isEqualTo(ProjectFactService.VISIBILITY_COMPANY);

        ProjectFact spacedDefault = intakeService.intakeFile(PROJECT, 7L, "工资单.xlsx",
                new ByteArrayInputStream("敏感默认正文".getBytes(StandardCharsets.UTF_8)),
                null, "   ", null);
        assertThat(spacedDefault.getVisibility()).isEqualTo(ProjectFactService.VISIBILITY_OWNER);
        assertThat(fileMapper.selectCount(null)).isEqualTo(2L);
        assertThat(factMapper.selectCount(null)).isEqualTo(2L);
    }

    @Test
    @DisplayName("投递箱新文件：真实落 ai_file + file:<id> 事实，回执含 fileId/factId 与显式范围")
    void webIntakeCreatesCanonicalFileAndFactReceipt() throws Exception {
        byte[] content = "投递箱真实事务正文".getBytes(StandardCharsets.UTF_8);
        ProjectFact first = intakeService.intakeFile(PROJECT, 7L, "纪要.md",
                new ByteArrayInputStream(content), "客户确认", "PRIVATE_COMPANY",
                LocalDateTime.of(2026, 9, 1, 9, 30));

        assertThat(first.getFileId()).isNotNull();
        assertThat(first.getProjectId()).isEqualTo(PROJECT);
        assertThat(first.getSourceType()).isEqualTo(ProjectFactService.SOURCE_FILE_UPLOAD);
        assertThat(first.getSourceRef()).isEqualTo("file:" + first.getFileId());
        assertThat(first.getVisibility()).isEqualTo(ProjectFactService.VISIBILITY_COMPANY);
        assertThat(first.getTitle()).contains("纪要.md", "客户确认");
        assertThat(first.getBody()).contains("客户确认", "投递箱真实事务正文");
        assertThat(fileMapper.selectCount(null)).isEqualTo(1L);
        assertThat(factMapper.selectCount(null)).isEqualTo(1L);
        AiFile file = fileMapper.selectById(first.getFileId());
        assertThat(file.getOwnerUserId()).isEqualTo(7L);
        assertThat(fileMapper.selectById(first.getFileId()).getObjectKey()).contains("/");

        ProjectFact second = intakeService.intakeFile(PROJECT, 7L, "纪要.md",
                new ByteArrayInputStream(content), "二次说明", "PRIVATE_COMPANY", null);
        assertThat(second.getFileId()).isEqualTo(first.getFileId());
        assertThat(second.getId()).isEqualTo(first.getId());
        assertThat(fileMapper.selectCount(null)).isEqualTo(1L);
        assertThat(factMapper.selectCount(null)).isEqualTo(1L);
        assertThat(factMapper.selectById(first.getId()).getBody()).contains("二次说明");
    }

    @Test
    @DisplayName("投递箱敏感名未显式选择：真实落 OWNER，不因重传变宽")
    void webIntakeSensitiveDefaultStaysOwner() throws Exception {
        byte[] content = "工资单合成正文".getBytes(StandardCharsets.UTF_8);
        ProjectFact first = intakeService.intakeFile(PROJECT, 7L, "工资单.xlsx",
                new ByteArrayInputStream(content), null, null, null);
        assertThat(first.getVisibility()).isEqualTo(ProjectFactService.VISIBILITY_OWNER);
        assertThat(first.getFileId()).isNotNull();

        ProjectFact second = intakeService.intakeFile(PROJECT, 7L, "工资单.xlsx",
                new ByteArrayInputStream(content), null, ProjectFactService.VISIBILITY_PROJECT, null);
        assertThat(second.getVisibility()).isEqualTo(ProjectFactService.VISIBILITY_OWNER);
        assertThat(second.getFileId()).isEqualTo(first.getFileId());
        assertThat(second.getActorId()).isEqualTo(7L);
    }

    @Test
    @DisplayName("他人不能给缺事实旧档案补备注/窄范围；主线无说明修复仍按原 owner")
    void foreignFactlessFileWithNoteIsRejectedButRepairStillWorks() throws Exception {
        String sha = sha256Hex(CONTENT);
        String objectKey = PROJECT + "/" + sha.substring(0, 2) + "/" + sha;
        AiFile existing = new AiFile();
        existing.setProjectId(PROJECT);
        existing.setOwnerUserId(7L);
        existing.setFilename("旧档案.md");
        existing.setContentType("text/markdown");
        existing.setSizeBytes((long) CONTENT.length);
        existing.setSha256(sha);
        existing.setObjectKey(objectKey);
        existing.setSource("UPLOAD");
        existing.setVisibility(ProjectFactService.VISIBILITY_PROJECT);
        existing.setCreatedAt(LocalDateTime.now().minusDays(1));
        existing.setUpdatedAt(LocalDateTime.now().minusDays(1));
        fileMapper.insert(existing);

        assertThatThrownBy(() -> intakeService.intakeFile(PROJECT, 8L, "纪要.md",
                new ByteArrayInputStream(CONTENT), "我补一条说明",
                ProjectFactService.VISIBILITY_PROJECT, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("单独");
        assertThat(fileMapper.selectCount(null)).isEqualTo(1L);
        assertThat(factMapper.selectCount(null)).isZero();
        assertThat(Files.exists(tempDir.resolve(objectKey))).isFalse();

        // 统一入口无 FactDetails（邮件/同步/旧修复）继续按已提交原 owner 补齐。
        AiFileService.StoredFile repaired = store(8L, "修复.md");
        ProjectFact fact = factMapper.selectById(repaired.factId());
        assertThat(fact.getActorId()).isEqualTo(7L);
        assertThat(repaired.file().getId()).isEqualTo(existing.getId());
        assertThat(factMapper.selectCount(null)).isEqualTo(1L);
    }

    @Test
    @DisplayName("已有备注不被普通重传或无备注重传覆盖，仍返回同 ID")
    void existingNoteSurvivesOrdinaryAndBlankReupload() throws Exception {
        byte[] content = "保留备注合成正文".getBytes(StandardCharsets.UTF_8);
        ProjectFact first = intakeService.intakeFile(PROJECT, 7L, "纪要.md",
                new ByteArrayInputStream(content), "客户原话：周五前给",
                ProjectFactService.VISIBILITY_PROJECT, null);
        String firstBody = factMapper.selectById(first.getId()).getBody();
        String firstTitle = factMapper.selectById(first.getId()).getTitle();

        AiFileService.StoredFile ordinary = aiFileService.store(8L, PROJECT, "普通重传.md",
                new ByteArrayInputStream(content), "text/markdown", content.length, "UPLOAD", null);
        assertThat(ordinary.file().getId()).isEqualTo(first.getFileId());
        assertThat(ordinary.factId()).isEqualTo(first.getId());
        ProjectFact afterOrdinary = factMapper.selectById(first.getId());
        assertThat(afterOrdinary.getBody()).isEqualTo(firstBody);
        assertThat(afterOrdinary.getTitle()).isEqualTo(firstTitle);

        ProjectFact blank = intakeService.intakeFile(PROJECT, 7L, "无备注.md",
                new ByteArrayInputStream(content), null, ProjectFactService.VISIBILITY_PROJECT, null);
        assertThat(blank.getId()).isEqualTo(first.getId());
        assertThat(blank.getFileId()).isEqualTo(first.getFileId());
        ProjectFact afterBlank = factMapper.selectById(first.getId());
        assertThat(afterBlank.getBody()).isEqualTo(firstBody);
        assertThat(afterBlank.getTitle()).isEqualTo(firstTitle);
    }

    @Test
    @DisplayName("legacy 旧事实的人写备注不被无备注重传覆盖")
    void legacyNoteSurvivesBlankReupload() throws Exception {
        byte[] content = "旧备注保留正文".getBytes(StandardCharsets.UTF_8);
        String sha = sha256Hex(content);
        ProjectFact legacy = new ProjectFact();
        legacy.setProjectId(PROJECT);
        legacy.setSourceType(ProjectFactService.SOURCE_FILE_UPLOAD);
        legacy.setSourceRef("file:" + PROJECT + ":" + sha);
        legacy.setActorId(7L);
        legacy.setHappenedAt(LocalDateTime.now().minusDays(1));
        legacy.setTitle("客户旧标题");
        legacy.setBody("客户旧备注");
        legacy.setDigest("客户旧备注");
        legacy.setVisibility(ProjectFactService.VISIBILITY_PROJECT);
        legacy.setDedupeHash(ProjectFactService.dedupeHash(
                ProjectFactService.SOURCE_FILE_UPLOAD, legacy.getSourceRef()));
        legacy.setCreatedAt(LocalDateTime.now().minusDays(1));
        legacy.setUpdatedAt(LocalDateTime.now().minusDays(1));
        factMapper.insert(legacy);

        ProjectFact result = intakeService.intakeFile(PROJECT, 7L, "无备注.md",
                new ByteArrayInputStream(content), null, ProjectFactService.VISIBILITY_PROJECT, null);

        assertThat(result.getId()).isEqualTo(legacy.getId());
        assertThat(result.getTitle()).isEqualTo("客户旧标题");
        assertThat(result.getBody()).isEqualTo("客户旧备注");
    }

    @Test
    @DisplayName("legacy-only 普通统一入口补档案：owner 取旧事实原投递人，不取本次重传者")
    void legacyOnlyOrdinaryEntryKeepsOriginalOwner() throws Exception {
        String sha = sha256Hex(CONTENT);
        ProjectFact legacy = new ProjectFact();
        legacy.setProjectId(PROJECT);
        legacy.setSourceType(ProjectFactService.SOURCE_FILE_UPLOAD);
        legacy.setSourceRef("file:" + PROJECT + ":" + sha);
        legacy.setActorId(7L);
        legacy.setHappenedAt(LocalDateTime.now().minusDays(1));
        legacy.setTitle("旧标题");
        legacy.setBody("旧备注");
        legacy.setDigest("旧备注");
        legacy.setVisibility(ProjectFactService.VISIBILITY_PROJECT);
        legacy.setDedupeHash(ProjectFactService.dedupeHash(
                ProjectFactService.SOURCE_FILE_UPLOAD, legacy.getSourceRef()));
        legacy.setCreatedAt(LocalDateTime.now().minusDays(1));
        legacy.setUpdatedAt(LocalDateTime.now().minusDays(1));
        factMapper.insert(legacy);

        AiFileService.StoredFile result = aiFileService.store(8L, PROJECT, "补档案.md",
                new ByteArrayInputStream(CONTENT), "text/markdown", CONTENT.length, "UPLOAD", null);

        AiFile file = fileMapper.selectById(result.file().getId());
        assertThat(file.getOwnerUserId()).isEqualTo(7L);
        assertThat(result.factId()).isEqualTo(legacy.getId());
        assertThat(factMapper.selectCount(null)).isEqualTo(1L);
        assertThat(fileMapper.selectCount(null)).isEqualTo(1L);
        assertThat(Files.readAllBytes(tempDir.resolve(file.getObjectKey()))).isEqualTo(CONTENT);
    }

    @Test
    @DisplayName("已有 ai_file 但缺 canonical 事实、已有 legacy 事实时复用 legacy，不造第二条")
    void canonicalFileWithLegacyFactDoesNotCreateSecondFact() throws Exception {
        String sha = sha256Hex(CONTENT);
        String objectKey = PROJECT + "/" + sha.substring(0, 2) + "/" + sha;
        AiFile file = new AiFile();
        file.setProjectId(PROJECT);
        file.setOwnerUserId(7L);
        file.setFilename("旧档案.md");
        file.setContentType("text/markdown");
        file.setSizeBytes((long) CONTENT.length);
        file.setSha256(sha);
        file.setObjectKey(objectKey);
        file.setSource("UPLOAD");
        file.setVisibility(ProjectFactService.VISIBILITY_PROJECT);
        file.setCreatedAt(LocalDateTime.now().minusDays(1));
        file.setUpdatedAt(LocalDateTime.now().minusDays(1));
        fileMapper.insert(file);

        ProjectFact legacy = new ProjectFact();
        legacy.setProjectId(PROJECT);
        legacy.setSourceType(ProjectFactService.SOURCE_FILE_UPLOAD);
        legacy.setSourceRef("file:" + PROJECT + ":" + sha);
        legacy.setActorId(7L);
        legacy.setHappenedAt(LocalDateTime.now().minusDays(1));
        legacy.setTitle("旧事实");
        legacy.setBody("旧说明");
        legacy.setDigest("旧说明");
        legacy.setVisibility(ProjectFactService.VISIBILITY_PROJECT);
        legacy.setDedupeHash(ProjectFactService.dedupeHash(
                ProjectFactService.SOURCE_FILE_UPLOAD, legacy.getSourceRef()));
        legacy.setCreatedAt(LocalDateTime.now().minusDays(1));
        legacy.setUpdatedAt(LocalDateTime.now().minusDays(1));
        factMapper.insert(legacy);

        ProjectFact result = intakeService.intakeFile(PROJECT, 7L, "新名.md",
                new ByteArrayInputStream(CONTENT), null, null, null);

        assertThat(result.getSourceRef()).isEqualTo(legacy.getSourceRef());
        assertThat(result.getFileId()).isEqualTo(file.getId());
        ProjectFact detail = intakeService.findVisibleFact(7L, PROJECT, legacy.getId());
        assertThat(detail).isNotNull();
        assertThat(detail.getFileId()).isEqualTo(file.getId());
        ProjectFact listed = factService.queryForAgent(7L, PROJECT, null, null, 50).stream()
                .filter(item -> legacy.getId().equals(item.getId()))
                .findFirst().orElse(null);
        assertThat(listed).isNotNull();
        assertThat(listed.getFileId()).isEqualTo(file.getId());
        try (InputStream in = aiFileService.download(7L, file.getId()).content()) {
            assertThat(in.readAllBytes()).isEqualTo(CONTENT);
        }
        assertThat(factMapper.selectCount(null)).isEqualTo(1L);
        assertThat(fileMapper.selectCount(null)).isEqualTo(1L);
        assertThat(Files.readAllBytes(tempDir.resolve(objectKey))).isEqualTo(CONTENT);

        // 普通统一入口由另一个人重试：仍复用同一 fileId/factId 和可下载 bytes。
        AiFileService.StoredFile ordinary = aiFileService.store(8L, PROJECT, "普通入口重试.md",
                new ByteArrayInputStream(CONTENT), "text/markdown", CONTENT.length, "UPLOAD", null);
        assertThat(ordinary.file().getId()).isEqualTo(file.getId());
        assertThat(ordinary.factId()).isEqualTo(legacy.getId());
        assertThat(factMapper.selectCount(null)).isEqualTo(1L);
        assertThat(Files.readAllBytes(tempDir.resolve(objectKey))).isEqualTo(CONTENT);

        // 混合路径收到 FactDetails：无备注也要走原事实的较窄范围判断。
        assertThatThrownBy(() -> intakeService.intakeFile(PROJECT, 8L, "他人收窄.md",
                new ByteArrayInputStream(CONTENT), null, ProjectFactService.VISIBILITY_OWNER, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("不能把更窄");
        ProjectFact narrowed = intakeService.intakeFile(PROJECT, 7L, "本人收窄.md",
                new ByteArrayInputStream(CONTENT), null, ProjectFactService.VISIBILITY_OWNER, null);
        assertThat(narrowed.getId()).isEqualTo(legacy.getId());
        assertThat(narrowed.getVisibility()).isEqualTo(ProjectFactService.VISIBILITY_OWNER);
        ProjectFact afterNarrow = factMapper.selectById(legacy.getId());
        assertThat(afterNarrow.getTitle()).isEqualTo("旧事实");
        assertThat(afterNarrow.getBody()).isEqualTo("旧说明");
        assertThat(factMapper.selectCount(null)).isEqualTo(1L);
        assertThat(intakeService.findVisibleFact(8L, PROJECT, legacy.getId())).isNull();
    }

    @Test
    @DisplayName("两入口既有档案：其他人收窄说明被拒，同范围说明保留原归属")
    void foreignFactDetailsCannotNarrowExistingCanonicalFact() throws Exception {
        byte[] content = "隐私说明合成正文".getBytes(StandardCharsets.UTF_8);
        ProjectFact first = intakeService.intakeFile(PROJECT, 7L, "纪要.md",
                new ByteArrayInputStream(content), "首版公开", ProjectFactService.VISIBILITY_PROJECT, null);
        ProjectFact before = factMapper.selectById(first.getId());

        assertThatThrownBy(() -> intakeService.intakeFile(PROJECT, 8L, "纪要.md",
                new ByteArrayInputStream(content), "别人更窄的说明",
                ProjectFactService.VISIBILITY_OWNER, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("不能把更窄");
        ProjectFact rejected = factMapper.selectById(first.getId());
        assertThat(rejected.getVisibility()).isEqualTo(ProjectFactService.VISIBILITY_PROJECT);
        assertThat(rejected.getBody()).isEqualTo(before.getBody());
        assertThat(rejected.getTitle()).isEqualTo(before.getTitle());

        ProjectFact sameRange = intakeService.intakeFile(PROJECT, 8L, "纪要.md",
                new ByteArrayInputStream(content), "同范围补充",
                ProjectFactService.VISIBILITY_PROJECT, null);
        assertThat(sameRange.getId()).isEqualTo(first.getId());
        assertThat(sameRange.getActorId()).isEqualTo(7L);
        assertThat(sameRange.getBody()).contains("同范围补充");
        assertThat(fileMapper.selectCount(null)).isEqualTo(1L);
        assertThat(factMapper.selectCount(null)).isEqualTo(1L);
    }

    @Test
    @DisplayName("真实事务：首次事实失败回滚档案/事实；对象可恢复；后续成功与幂等同 IDs")
    void firstFactFailureRollsBackDbThenRetrySucceeds() throws Exception {
        String sha = sha256Hex(CONTENT);
        String objectKey = PROJECT + "/" + sha.substring(0, 2) + "/" + sha;
        failNextFactInsert.set(true);

        assertThatThrownBy(() -> store(7L, "首次.md"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("文件投递失败");
        assertThat(fileMapper.selectCount(null)).isZero();
        assertThat(factMapper.selectCount(null)).isZero();
        // 对象先于事实写入，内容地址键仍在；后续可复用/可恢复。
        assertThat(Files.readAllBytes(tempDir.resolve(objectKey))).isEqualTo(CONTENT);

        AiFileService.StoredFile success = store(8L, "重试.md");
        assertThat(success.deduped()).isFalse();
        assertThat(fileMapper.selectCount(null)).isEqualTo(1L);
        assertThat(factMapper.selectCount(null)).isEqualTo(1L);
        AiFile stored = fileMapper.selectById(success.file().getId());
        assertThat(stored.getOwnerUserId()).isEqualTo(8L);
        ProjectFact fact = factMapper.selectById(success.factId());
        assertThat(fact.getActorId()).isEqualTo(8L);

        AiFileService.StoredFile again = store(8L, "再传.txt");
        assertThat(again.deduped()).isTrue();
        assertThat(again.file().getId()).isEqualTo(success.file().getId());
        assertThat(again.factId()).isEqualTo(success.factId());
        assertThat(fileMapper.selectCount(null)).isEqualTo(1L);
        assertThat(factMapper.selectCount(null)).isEqualTo(1L);
    }

    @Test
    @DisplayName("真实事务：已提交旧档案缺事实时按原投递人补齐，不新建档案")
    void existingCommittedFileWithoutFactBackfillsOriginalOwner() throws Exception {
        String sha = sha256Hex(CONTENT);
        String objectKey = PROJECT + "/" + sha.substring(0, 2) + "/" + sha;
        AiFile existing = new AiFile();
        existing.setProjectId(PROJECT);
        existing.setOwnerUserId(7L);
        existing.setFilename("旧档案.md");
        existing.setContentType("text/markdown");
        existing.setSizeBytes((long) CONTENT.length);
        existing.setSha256(sha);
        existing.setObjectKey(objectKey);
        existing.setSource("UPLOAD");
        existing.setVisibility(ProjectFactService.VISIBILITY_PROJECT);
        existing.setCreatedAt(LocalDateTime.now().minusDays(1));
        existing.setUpdatedAt(LocalDateTime.now().minusDays(1));
        fileMapper.insert(existing);

        AiFileService.StoredFile result = store(8L, "补事实.txt");

        assertThat(result.deduped()).isTrue();
        assertThat(result.file().getId()).isEqualTo(existing.getId());
        assertThat(result.file().getOwnerUserId()).isEqualTo(7L);
        assertThat(fileMapper.selectCount(null)).isEqualTo(1L);
        assertThat(factMapper.selectCount(null)).isEqualTo(1L);
        ProjectFact fact = factMapper.selectById(result.factId());
        assertThat(fact.getActorId()).isEqualTo(7L);
        assertThat(Files.readAllBytes(tempDir.resolve(objectKey))).isEqualTo(CONTENT);
    }

    private AiFileService.StoredFile store(long userId, String filename) {
        return aiFileService.store(userId, PROJECT, filename, new ByteArrayInputStream(CONTENT),
                "text/markdown", CONTENT.length, "UPLOAD", null);
    }

    private void createSchemas(JdbcTemplate jdbc) {
        jdbc.execute("""
                CREATE TABLE ai_file (
                    id BIGINT AUTO_INCREMENT PRIMARY KEY,
                    project_id BIGINT NOT NULL,
                    owner_user_id BIGINT NOT NULL,
                    filename VARCHAR(300) NOT NULL,
                    content_type VARCHAR(120),
                    size_bytes BIGINT NOT NULL,
                    sha256 CHAR(64) NOT NULL,
                    object_key VARCHAR(300) NOT NULL,
                    source VARCHAR(24) NOT NULL,
                    source_ref VARCHAR(255),
                    visibility VARCHAR(16),
                    deleted_at TIMESTAMP,
                    created_at TIMESTAMP NOT NULL,
                    updated_at TIMESTAMP NOT NULL,
                    UNIQUE (project_id, sha256)
                )
                """);
        jdbc.execute("""
                CREATE TABLE project_fact (
                    id BIGINT AUTO_INCREMENT PRIMARY KEY,
                    project_id BIGINT NOT NULL,
                    source_type VARCHAR(32) NOT NULL,
                    source_ref VARCHAR(255) NOT NULL,
                    actor_id BIGINT,
                    happened_at TIMESTAMP,
                    title VARCHAR(300),
                    body TEXT,
                    digest VARCHAR(1000),
                    visibility VARCHAR(16),
                    dedupe_hash CHAR(64) NOT NULL UNIQUE,
                    created_at TIMESTAMP,
                    updated_at TIMESTAMP
                )
                """);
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

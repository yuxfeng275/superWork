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
        ProjectFactService factService = new ProjectFactService(factMapper, projectMapper,
                mock(MeetingMapper.class), mock(EmailMessageMapper.class),
                mock(YunxiaoWorkitemCacheMapper.class), mock(BuKeyMatterMapper.class), properties,
                policy, new FactRedactionService(), mock(MeetingProjectAttributionService.class));
        FileUploadLockService uploadLock = new FileUploadLockService(projectMapper,
                new DataSourceTransactionManager(dataSource));
        aiFileService = new AiFileService(fileMapper, new LocalObjectStore(tempDir), accessGuard,
                factService, policy, uploadLock);
        ReflectionTestUtils.setField(aiFileService, "maxFileMb", 50);
    }

    @AfterEach
    void tearDown() throws SQLException {
        if (keeper != null) {
            keeper.close();
        }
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

package com.bu.management.mapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.MybatisSqlSessionFactoryBuilder;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.bu.management.entity.AiFile;
import com.bu.management.entity.ProjectFact;
import com.bu.management.service.AiFileService;
import com.bu.management.service.AiRunAccessService;
import com.bu.management.service.FactSummaryService;
import com.bu.management.service.ProjectFactAccessGuard;
import com.bu.management.service.ProjectFactPolicy;
import com.bu.management.service.ProjectFactService;
import com.bu.management.service.ProjectMemberService;
import com.bu.management.service.ProjectSpaceService;
import com.bu.management.service.SysRoleService;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.session.SqlSessionFactory;
import org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * 真实 H2 (MODE=MySQL) SQL 集成单测：验证 {@code ESCAPE '!'} LIKE 转义与
 * {@link ProjectSpaceMapper} 全部聚合/拦截查询（含空集合、受限 ai_file 与规范/旧版兄弟事实）。
 */
class ProjectSpaceSqlTest {

    private static final Long PROJECT_ID = 11L;
    private static final Long MEMBER_ID = 5L;
    private static final Long OTHER_ID = 6L;
    private static final String SHA_A = "a".repeat(64);
    private static final String SHA_B = "b".repeat(64);
    private static final String SHA_DEL = "d".repeat(64);

    private Connection keeper;
    private SqlSession sqlSession;
    private ProjectSpaceMapper spaceMapper;
    private ProjectFactMapper factMapper;
    private AiFileMapper fileMapper;
    private JdbcTemplate jdbc;

    @BeforeAll
    static void initTableInfo() {
        TableInfoHelper.initTableInfo(
                new MapperBuilderAssistant(new MybatisConfiguration(), ""), AiFile.class);
        TableInfoHelper.initTableInfo(
                new MapperBuilderAssistant(new MybatisConfiguration(), ""), ProjectFact.class);
    }

    @BeforeEach
    void setUp() throws SQLException {
        String db = "project_space_sql_" + UUID.randomUUID().toString().replace("-", "");
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:" + db
                + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;LOCK_TIMEOUT=30000;NON_KEYWORDS=USER");
        ds.setUser("sa");
        ds.setPassword("");
        keeper = ds.getConnection();
        jdbc = new JdbcTemplate(ds);
        createSchema();
        seedData();

        MybatisConfiguration cfg = new MybatisConfiguration();
        cfg.setMapUnderscoreToCamelCase(true);
        cfg.setEnvironment(new Environment("project-space-sql-test", new JdbcTransactionFactory(), ds));
        cfg.addMapper(ProjectSpaceMapper.class);
        cfg.addMapper(ProjectFactMapper.class);
        cfg.addMapper(AiFileMapper.class);
        SqlSessionFactory factory = new MybatisSqlSessionFactoryBuilder().build(cfg);
        sqlSession = factory.openSession(true);
        spaceMapper = sqlSession.getMapper(ProjectSpaceMapper.class);
        factMapper = sqlSession.getMapper(ProjectFactMapper.class);
        fileMapper = sqlSession.getMapper(AiFileMapper.class);
    }

    @AfterEach
    void tearDown() throws SQLException {
        if (sqlSession != null) {
            sqlSession.close();
        }
        if (keeper != null) {
            keeper.close();
        }
    }

    @Test
    @DisplayName("listFacts 在 H2 MODE=MySQL 下执行 ESCAPE '!' 精准匹配特殊字符 100%_a\\b!c")
    void listFactsEscapesLikeWildcardsOnH2() {
        ProjectFactAccessGuard accessGuard = mock(ProjectFactAccessGuard.class);
        when(accessGuard.canRead(MEMBER_ID, PROJECT_ID)).thenReturn(true);
        when(accessGuard.canWrite(MEMBER_ID, PROJECT_ID)).thenReturn(true);
        ProjectFactPolicy policy = new ProjectFactPolicy(accessGuard, fileMapper, factMapper);

        ProjectSpaceService service = new ProjectSpaceService(
                mock(ProjectMapper.class),
                mock(ProjectMemberMapper.class),
                factMapper,
                mock(AiArtifactMapper.class),
                mock(UserMapper.class),
                spaceMapper,
                accessGuard,
                policy,
                mock(ProjectFactService.class),
                mock(AiFileService.class),
                mock(FactSummaryService.class),
                mock(ProjectMemberService.class),
                mock(AiRunAccessService.class),
                mock(SysRoleService.class)
        );

        ProjectSpaceService.FactPageVO result = service.listFacts(
                MEMBER_ID, PROJECT_ID, null, "100%_a\\b!c", null, 1, 20);

        assertThat(result.total()).isEqualTo(1L);
        assertThat(result.list()).extracting(ProjectFact::getId).containsExactly(1L);
    }

    @Test
    @DisplayName("ProjectSpaceMapper 全部聚合与拦截 SQL 在空集合与受限文件/兄弟事实场景下结果准确")
    void mapperAggregationsHandleEmptyIdsAndRestrictedFiles() {
        // 空集合安全返回空列表，不报 SQL 语法错误
        assertThat(spaceMapper.countVisibleFactsByProject(List.of(), MEMBER_ID, null)).isEmpty();
        assertThat(spaceMapper.countShareableFilesByProject(List.of())).isEmpty();
        assertThat(spaceMapper.countEnabledReposByProject(List.of())).isEmpty();
        assertThat(spaceMapper.countArtifactsInReviewByProject(List.of())).isEmpty();
        assertThat(spaceMapper.countActiveRunsByProject(List.of())).isEmpty();

        // 可见事实：
        // 1 (EMAIL PROJECT) + 2 (EMAIL PROJECT) + 3 (NOTE PRIVATE_COMPANY) + 4 (NOTE OWNER by MEMBER)
        // 排除：5 (NOTE OWNER by OTHER), 6 (FILE_UPLOAD linked to PRIVATE_COMPANY ai_file 101 by OTHER),
        //      7 (FILE_UPLOAD canonical PROJECT, but legacy sibling 8 is OWNER by OTHER), 8 (OWNER by OTHER),
        //      9 (FILE_UPLOAD linked to deleted ai_file 103)
        List<ProjectSpaceMapper.ProjectCountRow> visibleFacts =
                spaceMapper.countVisibleFactsByProject(List.of(PROJECT_ID), MEMBER_ID, null);
        assertThat(visibleFacts).hasSize(1);
        assertThat(visibleFacts.get(0).getCnt()).isEqualTo(4L);

        // 可共享文件：仅 100 (PROJECT 且无受限关联事实)；排除 101 (PRIVATE_COMPANY), 102 (有关联 OWNER 事实), 103 (已删)
        List<ProjectSpaceMapper.ProjectCountRow> shareableFiles =
                spaceMapper.countShareableFilesByProject(List.of(PROJECT_ID));
        assertThat(shareableFiles).hasSize(1);
        assertThat(shareableFiles.get(0).getCnt()).isEqualTo(1L);

        // 启用代码仓 / 待审制品 / 活跃运行
        assertThat(spaceMapper.countEnabledReposByProject(List.of(PROJECT_ID)).get(0).getCnt()).isEqualTo(1L);
        assertThat(spaceMapper.countArtifactsInReviewByProject(List.of(PROJECT_ID)).get(0).getCnt()).isEqualTo(1L);
        assertThat(spaceMapper.countActiveRunsByProject(List.of(PROJECT_ID)).get(0).getCnt()).isEqualTo(1L);

        // 被拦截事实：3(PRIVATE_COMPANY), 4(OWNER), 5(OWNER), 6(关联未删 PRIVATE_COMPANY 文件 101),
        //           7(关联未删文件 102 且兄弟事实 8 为 OWNER), 8(OWNER)；不计入 9(关联已删文件 103)
        assertThat(spaceMapper.countBlockedFacts(PROJECT_ID)).isEqualTo(6L);
        // 被拦截文件：101(PRIVATE_COMPANY), 102(关联 OWNER 事实 8)；不计入已删 103
        assertThat(spaceMapper.countBlockedFiles(PROJECT_ID)).isEqualTo(2L);
    }

    private void createSchema() {
        jdbc.execute("""
                CREATE TABLE ai_file (
                    id BIGINT PRIMARY KEY,
                    project_id BIGINT NOT NULL,
                    owner_user_id BIGINT NOT NULL,
                    filename VARCHAR(300) NOT NULL,
                    content_type VARCHAR(120),
                    size_bytes BIGINT NOT NULL,
                    sha256 CHAR(64) NOT NULL,
                    object_key VARCHAR(300) NOT NULL,
                    source VARCHAR(24) NOT NULL,
                    source_ref VARCHAR(255),
                    visibility VARCHAR(32),
                    deleted_at TIMESTAMP,
                    created_at TIMESTAMP NOT NULL,
                    updated_at TIMESTAMP NOT NULL
                )
                """);
        jdbc.execute("""
                CREATE TABLE project_fact (
                    id BIGINT PRIMARY KEY,
                    project_id BIGINT NOT NULL,
                    source_type VARCHAR(32) NOT NULL,
                    source_ref VARCHAR(255),
                    actor_id BIGINT,
                    happened_at TIMESTAMP,
                    title VARCHAR(300),
                    body TEXT,
                    digest TEXT,
                    visibility VARCHAR(32),
                    dedupe_hash CHAR(64),
                    created_at TIMESTAMP NOT NULL,
                    updated_at TIMESTAMP NOT NULL
                )
                """);
        jdbc.execute("""
                CREATE TABLE project_git_repo (
                    id BIGINT PRIMARY KEY,
                    project_id BIGINT NOT NULL,
                    enabled INT NOT NULL
                )
                """);
        jdbc.execute("""
                CREATE TABLE ai_artifact (
                    id BIGINT PRIMARY KEY,
                    project_id BIGINT NOT NULL,
                    status VARCHAR(32) NOT NULL
                )
                """);
        jdbc.execute("""
                CREATE TABLE ai_run (
                    id BIGINT PRIMARY KEY,
                    project_id BIGINT NOT NULL,
                    status VARCHAR(32) NOT NULL
                )
                """);
    }

    private void seedData() {
        Timestamp now = Timestamp.valueOf(LocalDateTime.now());
        // Files
        insertFile(100L, OTHER_ID, "open.md", SHA_A.replaceFirst("a", "0"), "PROJECT", null, now);
        insertFile(101L, OTHER_ID, "secret.xlsx", SHA_A, "PRIVATE_COMPANY", null, now);
        insertFile(102L, OTHER_ID, "sibling.pdf", SHA_B, "PROJECT", null, now);
        insertFile(103L, OTHER_ID, "deleted.pdf", SHA_DEL, "PRIVATE_COMPANY", now, now);

        // Facts
        insertFact(1L, "EMAIL", "email:1", OTHER_ID, "指标 100%_a\\b!c 验收", "PROJECT", now);
        insertFact(2L, "EMAIL", "email:2", OTHER_ID, "指标 1000Xa\\b!c 验收", "PROJECT", now);
        insertFact(3L, "NOTE", "note:3", OTHER_ID, "公司内部结论", "PRIVATE_COMPANY", now);
        insertFact(4L, "NOTE", "note:4", MEMBER_ID, "本人私有草稿", "OWNER", now);
        insertFact(5L, "NOTE", "note:5", OTHER_ID, "他人私有草稿", "OWNER", now);
        insertFact(6L, "FILE_UPLOAD", "file:101", OTHER_ID, "机密文件上传", "PROJECT", now);
        insertFact(7L, "FILE_UPLOAD", "file:102", OTHER_ID, "规范文件事实", "PROJECT", now);
        insertFact(8L, "FILE_UPLOAD", "file:" + PROJECT_ID + ":" + SHA_B, OTHER_ID, "旧版私有文件事实", "OWNER", now);
        insertFact(9L, "FILE_UPLOAD", "file:103", OTHER_ID, "已删文件事实", "PROJECT", now);

        // Repos, Artifacts, Runs
        jdbc.update("INSERT INTO project_git_repo (id, project_id, enabled) VALUES (1, ?, 1)", PROJECT_ID);
        jdbc.update("INSERT INTO project_git_repo (id, project_id, enabled) VALUES (2, ?, 0)", PROJECT_ID);
        jdbc.update("INSERT INTO ai_artifact (id, project_id, status) VALUES (1, ?, 'IN_REVIEW')", PROJECT_ID);
        jdbc.update("INSERT INTO ai_artifact (id, project_id, status) VALUES (2, ?, 'APPLIED')", PROJECT_ID);
        jdbc.update("INSERT INTO ai_run (id, project_id, status) VALUES (1, ?, 'RUNNING')", PROJECT_ID);
        jdbc.update("INSERT INTO ai_run (id, project_id, status) VALUES (2, ?, 'SUCCEEDED')", PROJECT_ID);
    }

    private void insertFile(Long id, Long ownerId, String filename, String sha,
                            String visibility, Timestamp deletedAt, Timestamp now) {
        jdbc.update("""
                INSERT INTO ai_file (id, project_id, owner_user_id, filename, content_type,
                    size_bytes, sha256, object_key, source, visibility, deleted_at, created_at, updated_at)
                VALUES (?, ?, ?, ?, 'text/plain', 100, ?, ?, 'UPLOAD', ?, ?, ?, ?)
                """, id, PROJECT_ID, ownerId, filename, sha, "k/" + id, visibility, deletedAt, now, now);
    }

    private void insertFact(Long id, String sourceType, String sourceRef, Long actorId,
                            String title, String visibility, Timestamp now) {
        jdbc.update("""
                INSERT INTO project_fact (id, project_id, source_type, source_ref, actor_id,
                    happened_at, title, body, digest, visibility, dedupe_hash, created_at, updated_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """, id, PROJECT_ID, sourceType, sourceRef, actorId, now, title, title, title,
                visibility, String.format("%064d", id), now, now);
    }
}

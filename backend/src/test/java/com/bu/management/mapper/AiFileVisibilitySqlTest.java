package com.bu.management.mapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.MybatisSqlSessionFactoryBuilder;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.bu.management.entity.AiFile;
import com.bu.management.entity.ProjectFact;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.session.SqlSessionFactory;
import org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory;
import org.junit.jupiter.api.BeforeAll;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import com.bu.management.service.ProjectFactAccessGuard;
import com.bu.management.service.ProjectFactPolicy;

/**
 * 文件列表 SQL：文件可见性 + 当前/历史文件事实在 LIMIT 之前一起过滤。
 *
 * <p>用独立 H2 内存库执行生产 {@link AiFileMapper#selectVisibleByProject}，不启动 Spring。
 */
class AiFileVisibilitySqlTest {

    private static final Long PROJECT = 11L;
    private static final Long MEMBER = 5L;
    private static final Long MANAGER = 3L;
    private static final Long OTHER_OWNER = 6L;

    private JdbcDataSource dataSource;
    private Connection keeper;
    private SqlSession sqlSession;
    private AiFileMapper fileMapper;
    private ProjectFactMapper factMapper;
    private JdbcTemplate jdbcTemplate;

    @BeforeAll
    static void initTableInfo() {
        TableInfoHelper.initTableInfo(
                new MapperBuilderAssistant(new MybatisConfiguration(), ""), AiFile.class);
        TableInfoHelper.initTableInfo(
                new MapperBuilderAssistant(new MybatisConfiguration(), ""), ProjectFact.class);
    }

    @BeforeEach
    void setUp() throws SQLException {
        String database = "ai_file_visibility_" + UUID.randomUUID().toString().replace("-", "");
        dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:" + database
                + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;LOCK_TIMEOUT=30000;NON_KEYWORDS=USER");
        dataSource.setUser("sa");
        dataSource.setPassword("");
        keeper = dataSource.getConnection();
        jdbcTemplate = new JdbcTemplate(dataSource);
        createSchema();
        seedData();

        MybatisConfiguration configuration = new MybatisConfiguration();
        configuration.setMapUnderscoreToCamelCase(true);
        configuration.setEnvironment(new Environment(
                "ai-file-visibility-test", new JdbcTransactionFactory(), dataSource));
        configuration.addMapper(AiFileMapper.class);
        configuration.addMapper(ProjectFactMapper.class);
        SqlSessionFactory factory = new MybatisSqlSessionFactoryBuilder().build(configuration);
        sqlSession = factory.openSession(true);
        fileMapper = sqlSession.getMapper(AiFileMapper.class);
        factMapper = sqlSession.getMapper(ProjectFactMapper.class);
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
    @DisplayName("普通成员：文件 PROJECT + 任一事实 OWNER/PRIVATE_COMPANY/未知都隐藏，且先过滤后 LIMIT")
    void memberVisibilityFiltersAssociatedFactsBeforeLimit() {
        List<Long> visible = ids(fileMapper.selectVisibleByProject(PROJECT, MEMBER, false, 100));
        assertThat(visible).containsExactlyInAnyOrder(1L, 5L, 9L, 11L, 12L, 15L, 16L, 24L);

        // 最新的 2/3/4/6/7/8/10 都不可见；LIMIT 2 仍应拿到过滤后的可见行，而不是先截前 2 行。
        List<Long> limited = ids(fileMapper.selectVisibleByProject(PROJECT, MEMBER, false, 2));
        assertThat(limited).hasSize(2);
        assertThat(limited).allMatch(id -> List.of(1L, 5L, 9L, 11L, 12L, 15L, 16L, 24L).contains(id));
    }

    @Test
    @DisplayName("项目负责人：仅放开 PRIVATE_COMPANY，不放开别人的 OWNER")
    void managerSeesPrivateCompanyButNotOthersOwner() {
        List<Long> visible = ids(fileMapper.selectVisibleByProject(PROJECT, MANAGER, true, 100));
        assertThat(visible).containsExactlyInAnyOrder(1L, 7L, 8L, 9L, 11L, 12L, 13L, 16L, 24L);
    }

    @Test
    @DisplayName("真实 SQL 与 Java policy 对大小写/空格/未知口径一致")
    void sqlAndPolicyAgreeOnVisibilityLiterals() {
        ProjectFactAccessGuard guard = mock(ProjectFactAccessGuard.class);
        when(guard.canRead(anyLong(), anyLong())).thenReturn(true);
        when(guard.isProjectManager(MANAGER, PROJECT)).thenReturn(true);
        ProjectFactPolicy policy = new ProjectFactPolicy(guard, fileMapper, factMapper);
        List<AiFile> allFiles = fileMapper.selectList(null);

        assertPolicyMatchesSql(policy, allFiles, MEMBER, false);
        assertPolicyMatchesSql(policy, allFiles, MANAGER, true);
    }

    private void assertPolicyMatchesSql(ProjectFactPolicy policy, List<AiFile> allFiles,
            Long userId, boolean includePrivateCompany) {
        Set<Long> sqlIds = new HashSet<>(ids(
                fileMapper.selectVisibleByProject(PROJECT, userId, includePrivateCompany, 100)));
        Set<Long> policyIds = new HashSet<>();
        for (AiFile file : allFiles) {
            if (policy.canReadFileContent(userId, PROJECT, file)) {
                policyIds.add(file.getId());
            }
        }
        assertThat(policyIds).containsExactlyInAnyOrderElementsOf(sqlIds);
    }

    private void createSchema() {
        jdbcTemplate.execute("""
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
                    visibility VARCHAR(16),
                    deleted_at TIMESTAMP,
                    created_at TIMESTAMP NOT NULL,
                    updated_at TIMESTAMP NOT NULL
                )
                """);
        jdbcTemplate.execute("""
                CREATE TABLE project_fact (
                    id BIGINT PRIMARY KEY,
                    project_id BIGINT NOT NULL,
                    source_type VARCHAR(32) NOT NULL,
                    source_ref VARCHAR(255) NOT NULL,
                    actor_id BIGINT,
                    happened_at TIMESTAMP,
                    title VARCHAR(300),
                    body TEXT,
                    digest VARCHAR(1000),
                    visibility VARCHAR(16),
                    dedupe_hash CHAR(64),
                    created_at TIMESTAMP,
                    updated_at TIMESTAMP
                )
                """);
    }

    private void seedData() {
        LocalDateTime base = LocalDateTime.of(2026, 1, 1, 0, 0);
        String sha = "a".repeat(64);
        // 1: 无事实的 PROJECT 老档案 -> 可见
        insertFile(1L, OTHER_OWNER, "PROJECT", sha, base.plusMinutes(1));
        // 2: 新版 file:<id> 事实 OWNER(别人) -> 隐藏
        insertFile(2L, OTHER_OWNER, "PROJECT", "b".repeat(64), base.plusMinutes(2));
        insertFact(21L, PROJECT, "file:2", OTHER_OWNER, "OWNER");
        // 3: 旧版 file:<project>:<sha> 事实 OWNER(别人) -> 隐藏
        String sha3 = "c".repeat(64);
        insertFile(3L, OTHER_OWNER, "PROJECT", sha3, base.plusMinutes(3));
        insertFact(31L, PROJECT, "file:" + PROJECT + ":" + sha3, OTHER_OWNER, "OWNER");
        // 4: 新旧事实同时存在，任一 OWNER -> 隐藏
        String sha4 = "d".repeat(64);
        insertFile(4L, OTHER_OWNER, "PROJECT", sha4, base.plusMinutes(4));
        insertFact(41L, PROJECT, "file:4", OTHER_OWNER, "PROJECT");
        insertFact(42L, PROJECT, "file:" + PROJECT + ":" + sha4, OTHER_OWNER, "OWNER");
        // 5: 文件 OWNER(本人) -> 可见
        insertFile(5L, MEMBER, "OWNER", "e".repeat(64), base.plusMinutes(5));
        // 6: 文件 OWNER(别人) -> 隐藏
        insertFile(6L, OTHER_OWNER, "OWNER", "f".repeat(64), base.plusMinutes(6));
        // 7: 文件 PRIVATE_COMPANY(别人) -> 普通成员隐藏、负责人可见
        insertFile(7L, OTHER_OWNER, "PRIVATE_COMPANY", "1".repeat(64), base.plusMinutes(7));
        // 8: 文件 PROJECT + 事实 PRIVATE_COMPANY(别人) -> 普通成员隐藏、负责人可见
        String sha8 = "2".repeat(64);
        insertFile(8L, OTHER_OWNER, "PROJECT", sha8, base.plusMinutes(8));
        insertFact(81L, PROJECT, "file:8", OTHER_OWNER, "PRIVATE_COMPANY");
        // 9: 事实 PRIVATE_COMPANY 的 actor 是本人 -> 本人可见
        String sha9 = "3".repeat(64);
        insertFile(9L, OTHER_OWNER, "PROJECT", sha9, base.plusMinutes(9));
        insertFact(91L, PROJECT, "file:" + PROJECT + ":" + sha9, MEMBER, "PRIVATE_COMPANY");
        // 10: 未知事实口径 -> 保守隐藏
        insertFile(10L, OTHER_OWNER, "PROJECT", "4".repeat(64), base.plusMinutes(10));
        insertFact(101L, PROJECT, "file:10", OTHER_OWNER, "UNKNOWN_SCOPE");
        // 11: 跨项目事实不参与本文件关联 -> 可见
        insertFile(11L, OTHER_OWNER, "PROJECT", "5".repeat(64), base.plusMinutes(11));
        insertFact(111L, 12L, "file:" + PROJECT + ":" + "5".repeat(64), OTHER_OWNER, "OWNER");
        // 12: 大小写/空格归一后是 PROJECT -> 可见
        insertFile(12L, OTHER_OWNER, " project ", "6".repeat(64), base.plusMinutes(12));
        insertFact(121L, PROJECT, "file:12", OTHER_OWNER, "project");
        // 13: 归一后是 PRIVATE_COMPANY -> 普通成员隐藏、负责人可见
        insertFile(13L, OTHER_OWNER, "PRIVATE_COMPANY ", "7".repeat(64), base.plusMinutes(13));
        insertFact(131L, PROJECT, "file:13", OTHER_OWNER, "private_company ");
        // 14: 归一后事实是 OWNER(别人) -> 隐藏
        insertFile(14L, OTHER_OWNER, "PROJECT", "8".repeat(64), base.plusMinutes(14));
        insertFact(141L, PROJECT, "file:14", OTHER_OWNER, " owner ");
        // 15: 文件归一后是 OWNER(本人) -> 本人可见
        insertFile(15L, MEMBER, "OWNER ", "9".repeat(64), base.plusMinutes(15));
        // 16: 空文件可见性按老 PROJECT
        insertFile(16L, OTHER_OWNER, "", "0".repeat(64), base.plusMinutes(16));
        // 17: 未知文件可见性 -> 拒绝
        insertFile(17L, OTHER_OWNER, "UNKNOWN ", "a".repeat(63) + "0", base.plusMinutes(17));
        // 18: 与 PROJECT 在 accent-insensitive collation 下可能等价的重音值 -> 拒绝
        insertFile(18L, OTHER_OWNER, "PROJÉCT", "b".repeat(63) + "1", base.plusMinutes(18));
        // 19: 文件 PROJECT，但事实为同类的重音未知值 -> 拒绝
        insertFile(19L, OTHER_OWNER, "PROJECT", "c".repeat(63) + "2", base.plusMinutes(19));
        insertFact(191L, PROJECT, "file:19", OTHER_OWNER, "PROJÉCT");
        // 20: 控制字节尾缀，长度看似合法但字节不等 -> 拒绝
        insertFile(20L, OTHER_OWNER, "PROJECT\u0001", "d".repeat(63) + "3", base.plusMinutes(20));
        // 21: 文件 PROJECT，但事实带控制字节 -> 拒绝
        insertFile(21L, OTHER_OWNER, "PROJECT", "e".repeat(63) + "4", base.plusMinutes(21));
        insertFact(211L, PROJECT, "file:21", OTHER_OWNER, "PROJECT\u0001");
        // 22/23: TAB 不是 SQL TRIM 的空格，保留后为未知值 -> 拒绝
        insertFile(22L, OTHER_OWNER, "PROJECT\t", "f".repeat(63) + "5", base.plusMinutes(22));
        insertFile(23L, OTHER_OWNER, " \t ", "g".repeat(63) + "6", base.plusMinutes(23));
        // 24: 纯半角空格按老 PROJECT -> 可见
        insertFile(24L, OTHER_OWNER, "   ", "h".repeat(63) + "7", base.plusMinutes(24));
        // 25: 文件 PROJECT，但事实带 TAB -> 拒绝
        insertFile(25L, OTHER_OWNER, "PROJECT", "i".repeat(63) + "8", base.plusMinutes(25));
        insertFact(251L, PROJECT, "file:25", OTHER_OWNER, "PROJECT\t");
        // 26: Unicode 长 s 若先折大小写可能变成已知词，必须先按字节拒绝
        insertFile(26L, OTHER_OWNER, "PROJEC\u017F", "j".repeat(63) + "9", base.plusMinutes(26));
    }

    private void insertFile(Long id, Long owner, String visibility, String sha, LocalDateTime createdAt) {
        jdbcTemplate.update("""
                INSERT INTO ai_file (id, project_id, owner_user_id, filename, content_type,
                    size_bytes, sha256, object_key, source, visibility, created_at, updated_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """, id, PROJECT, owner, "f" + id + ".md", "text/markdown", 1L, sha,
                PROJECT + "/" + sha.substring(0, 2) + "/" + sha, "UPLOAD", visibility,
                createdAt, createdAt);
    }

    private void insertFact(Long id, Long projectId, String sourceRef, Long actorId, String visibility) {
        jdbcTemplate.update("""
                INSERT INTO project_fact (id, project_id, source_type, source_ref, actor_id, visibility)
                VALUES (?, ?, 'FILE_UPLOAD', ?, ?, ?)
                """, id, projectId, sourceRef, actorId, visibility);
    }

    private static List<Long> ids(List<AiFile> files) {
        return files.stream().map(AiFile::getId).toList();
    }
}

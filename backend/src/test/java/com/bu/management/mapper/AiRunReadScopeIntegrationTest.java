package com.bu.management.mapper;

import static org.assertj.core.api.Assertions.assertThat;

import com.bu.management.entity.AiRun;
import java.io.IOException;
import java.io.InputStream;
import java.sql.Connection;
import java.sql.Date;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.util.List;
import java.util.UUID;
import javax.sql.DataSource;
import org.apache.ibatis.builder.xml.XMLMapperBuilder;
import org.apache.ibatis.io.Resources;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.session.Configuration;
import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.session.SqlSessionFactory;
import org.apache.ibatis.session.SqlSessionFactoryBuilder;
import org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * 用合成数据验证运行面 SQL 的读取范围：普通成员本人、同项目他人、项目负责人、
 * 仍有效的评审指派、撤权、管理员、无项目归属、显式筛选和 LIMIT 前限域。
 *
 * <p>本测试不启动 Spring 应用、不加载调度器，也不使用 application-test.yml 中的共享库。
 * 每个测试创建独立 H2 内存库，并用最小 MyBatis 装配直接解析生产
 * {@code mapper/AiRunMapper.xml}，保证执行的是真实 SQL 而不是 Mockito 桩。
 */
class AiRunReadScopeIntegrationTest {

    private static final long MANAGER = 3L;
    private static final long MEMBER = 5L;
    private static final long SAME_PROJECT_MEMBER = 6L;
    private static final long REVIEWER = 5L;
    private static final long WORLD_ADMIN = 99L;

    private static final long PROJECT = 11L;
    private static final long FOREIGN_PROJECT = 12L;
    private static final long GATED_FOREIGN_PROJECT = 13L;

    private JdbcDataSource dataSource;
    private Connection keeper;
    private SqlSession sqlSession;
    private AiRunMapper runMapper;
    private JdbcTemplate jdbcTemplate;

    @BeforeEach
    void setUp() throws IOException, SQLException {
        String database = "ai_run_read_scope_" + UUID.randomUUID().toString().replace("-", "");
        dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:" + database
                + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;LOCK_TIMEOUT=30000;NON_KEYWORDS=USER");
        dataSource.setUser("sa");
        dataSource.setPassword("");

        // 保持一条连接让独立内存库活到本测试结束；最后一个连接关闭后库自动释放。
        keeper = dataSource.getConnection();
        jdbcTemplate = new JdbcTemplate(dataSource);
        createSchema();
        seedData();

        SqlSessionFactory factory = buildSqlSessionFactory(dataSource);
        sqlSession = factory.openSession(true);
        runMapper = sqlSession.getMapper(AiRunMapper.class);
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

    private SqlSessionFactory buildSqlSessionFactory(DataSource dataSource) throws IOException {
        Configuration configuration = new Configuration();
        configuration.setMapUnderscoreToCamelCase(true);
        configuration.setEnvironment(new Environment(
                "ai-run-read-scope-test", new JdbcTransactionFactory(), dataSource));
        try (InputStream mapperXml = Resources.getResourceAsStream("mapper/AiRunMapper.xml")) {
            new XMLMapperBuilder(mapperXml, configuration, "mapper/AiRunMapper.xml",
                    configuration.getSqlFragments()).parse();
        }
        return new SqlSessionFactoryBuilder().build(configuration);
    }

    private void createSchema() {
        jdbcTemplate.execute("CREATE TABLE project (id BIGINT PRIMARY KEY, manager_id BIGINT)");
        jdbcTemplate.execute("""
                CREATE TABLE project_member (
                    project_id BIGINT NOT NULL,
                    user_id BIGINT NOT NULL
                )
                """);
        jdbcTemplate.execute("""
                CREATE TABLE ai_gate (
                    id BIGINT PRIMARY KEY,
                    run_id BIGINT NOT NULL,
                    assignee_user_id BIGINT NOT NULL,
                    status VARCHAR(16) NOT NULL,
                    due_at DATETIME NULL
                )
                """);
        jdbcTemplate.execute("""
                CREATE TABLE ai_run (
                    id BIGINT PRIMARY KEY,
                    run_no VARCHAR(32) NOT NULL,
                    kind VARCHAR(24) NOT NULL,
                    sop_code VARCHAR(64) NOT NULL,
                    sop_version INT NOT NULL,
                    project_id BIGINT,
                    owner_user_id BIGINT NOT NULL,
                    biz_date DATE NOT NULL,
                    trigger_source VARCHAR(24) NOT NULL,
                    status VARCHAR(16) NOT NULL,
                    epoch INT NOT NULL DEFAULT 0,
                    attempt INT NOT NULL DEFAULT 0,
                    started_at TIMESTAMP NULL,
                    finished_at TIMESTAMP NULL,
                    created_at TIMESTAMP NOT NULL,
                    updated_at TIMESTAMP NOT NULL
                )
                """);
        jdbcTemplate.execute("""
                CREATE TABLE ai_run_node (
                    id BIGINT PRIMARY KEY,
                    run_id BIGINT NOT NULL,
                    status VARCHAR(16) NOT NULL
                )
                """);
        jdbcTemplate.execute("""
                CREATE TABLE ai_invocation (
                    id BIGINT PRIMARY KEY,
                    run_id BIGINT NOT NULL,
                    status VARCHAR(16) NOT NULL
                )
                """);
    }

    private void seedData() {
        jdbcTemplate.update("INSERT INTO project (id, manager_id) VALUES (?, ?)", PROJECT, MANAGER);
        jdbcTemplate.update("INSERT INTO project (id, manager_id) VALUES (?, ?)", FOREIGN_PROJECT, 4L);
        jdbcTemplate.update("INSERT INTO project (id, manager_id) VALUES (?, ?)", GATED_FOREIGN_PROJECT, 8L);
        jdbcTemplate.update("INSERT INTO project_member (project_id, user_id) VALUES (?, ?)", PROJECT, MEMBER);
        jdbcTemplate.update("INSERT INTO project_member (project_id, user_id) VALUES (?, ?)", PROJECT, SAME_PROJECT_MEMBER);
        jdbcTemplate.update("INSERT INTO project_member (project_id, user_id) VALUES (?, ?)", PROJECT, 9L);
        jdbcTemplate.update("INSERT INTO project_member (project_id, user_id) VALUES (?, ?)", PROJECT, 10L);

        insertRun(1L, PROJECT, MEMBER, "SUCCEEDED", "2026-01-01 00:00:01");
        insertRun(2L, PROJECT, SAME_PROJECT_MEMBER, "SUCCEEDED", "2026-01-01 00:00:02");
        insertRun(3L, FOREIGN_PROJECT, 9L, "SUCCEEDED", "2026-01-01 00:00:03");
        insertRun(4L, PROJECT, MANAGER, "SUCCEEDED", "2026-01-01 00:00:04");
        insertRun(5L, null, 9L, "SUCCEEDED", "2026-01-01 00:00:05");
        insertRun(6L, GATED_FOREIGN_PROJECT, 7L, "SUCCEEDED", "2026-01-01 00:00:06");
        insertRun(7L, PROJECT, 7L, "SUCCEEDED", "2026-01-01 00:00:07");
        insertRun(8L, PROJECT, 7L, "SUCCEEDED", "2026-01-01 00:00:08");
        insertRun(9L, PROJECT, SAME_PROJECT_MEMBER, "RUNNING", "2026-01-01 00:00:09");
        insertRun(55L, FOREIGN_PROJECT, 11L, "SUCCEEDED", "2026-01-01 00:00:10");

        insertGate(101L, 7L, REVIEWER, "PENDING", Timestamp.valueOf("2099-01-01 00:00:00"));
        insertGate(102L, 8L, REVIEWER, "APPROVED");
        insertGate(103L, 6L, REVIEWER, "PENDING");
    }

    @Test
    @DisplayName("普通成员只看到本人发起且仍在项目内的 run，不看同项目他人的 run")
    void ordinaryMemberSeesOnlyOwnRuns() {
        assertThat(visibleIds(SAME_PROJECT_MEMBER, null, null, false, false))
                .containsExactly(9L, 2L);
    }

    @Test
    @DisplayName("普通成员失去项目准入后，本人 run 与评审指派都不再可见")
    void revokedProjectAccessHidesOwnAndReviewerRuns() {
        jdbcTemplate.update("DELETE FROM project_member WHERE project_id = ? AND user_id = ?",
                PROJECT, MEMBER);

        assertThat(visibleIds(MEMBER, null, null, false, false)).isEmpty();
    }

    @Test
    @DisplayName("无项目归属的本人 run 默认不给普通用户；管理员仍可见")
    void runWithoutProjectIsAdminOnly() {
        assertThat(visibleIds(9L, null, null, false, false)).isEmpty();
        assertThat(visibleIds(WORLD_ADMIN, null, null, true, false)).contains(5L);
    }

    @Test
    @DisplayName("项目负责人可看自己管理项目的全部 run，但不看别的项目")
    void projectManagerSeesManagedProjects() {
        assertThat(visibleIds(MANAGER, null, null, false, false))
                .containsExactly(9L, 8L, 7L, 4L, 2L, 1L);
        assertThat(visibleIds(MANAGER, FOREIGN_PROJECT, null, false, false)).isEmpty();
    }

    @Test
    @DisplayName("评审人只看到仍 PENDING 的指派且仍有项目准入的 run")
    void reviewerSeesOnlyPendingAssignmentsWithProjectAccess() {
        assertThat(visibleIds(REVIEWER, null, null, false, false))
                .containsExactly(7L, 1L);
        assertThat(visibleIds(REVIEWER, null, null, false, false))
                .doesNotContain(6L, 8L);
    }

    @Test
    @DisplayName("已到 due_at 但仍 PENDING 的指派不再作为列表或详情依据")
    void expiredPendingAssignmentNoLongerAuthorizesListOrDetail() {
        Timestamp now = databaseNow();
        setGateDueAt(101L, new Timestamp(now.getTime() - 60_000L));
        insertGate(104L, 8L, REVIEWER, "PENDING", new Timestamp(now.getTime() - 1_000L));

        // 场景就是主控指出的缺口：闸门还没被巡检改成 EXPIRED，但读取不能再认它
        assertThat(gateStatus(101L)).isEqualTo("PENDING");
        assertThat(gateStatus(104L)).isEqualTo("PENDING");
        assertThat(visibleIds(REVIEWER, null, null, false, false)).containsExactly(1L);
        assertThat(runMapper.selectVisibleRunById(7L, REVIEWER, false, false)).isNull();
        assertThat(runMapper.selectVisibleRunById(8L, REVIEWER, false, false)).isNull();
    }

    @Test
    @DisplayName("未到期与无截止的 PENDING 指派仍可作为列表和详情依据")
    void unexpiredAndNoDuePendingAssignmentsStillAuthorize() {
        Timestamp now = databaseNow();
        setGateDueAt(101L, new Timestamp(now.getTime() + 3_600_000L));
        insertGate(104L, 8L, REVIEWER, "PENDING", null);

        assertThat(visibleIds(REVIEWER, null, null, false, false)).containsExactly(8L, 7L, 1L);
        assertThat(runMapper.selectVisibleRunById(7L, REVIEWER, false, false).getId())
                .isEqualTo(7L);
        assertThat(runMapper.selectVisibleRunById(8L, REVIEWER, false, false).getId())
                .isEqualTo(8L);
    }

    @Test
    @DisplayName("指派已处理或过期后不再扩大评审人的读取范围")
    void resolvedAssignmentNoLongerVisible() {
        jdbcTemplate.update("UPDATE ai_gate SET status = 'APPROVED' WHERE id = ?", 101L);

        assertThat(visibleIds(REVIEWER, null, null, false, false))
                .containsExactly(1L);
    }

    @Test
    @DisplayName("管理员可见所有 run，包括无项目归属的历史记录")
    void adminSeesEverything() {
        assertThat(visibleIds(WORLD_ADMIN, null, null, true, false))
                .contains(5L, 3L, 6L, 7L, 55L)
                .hasSize(10);
    }

    @Test
    @DisplayName("显式 projectId/status 只能收窄，不能扩大范围")
    void explicitFiltersOnlyNarrow() {
        assertThat(visibleIds(SAME_PROJECT_MEMBER, PROJECT, null, false, false))
                .containsExactly(9L, 2L);
        assertThat(visibleIds(SAME_PROJECT_MEMBER, FOREIGN_PROJECT, null, false, false)).isEmpty();
        assertThat(visibleIds(SAME_PROJECT_MEMBER, null, "SUCCEEDED", false, false))
                .containsExactly(2L);
        assertThat(visibleIds(WORLD_ADMIN, FOREIGN_PROJECT, null, true, false))
                .containsExactly(55L, 3L);

        // kind/bizDate 仍是同一授权范围内的补充收窄；放在原方法内保持固定权限用例清单不变。
        jdbcTemplate.update("UPDATE ai_run SET kind='SYNC_CHECK', biz_date='2026-12-04' WHERE id=1");
        assertThat(runMapper.selectVisibleRuns(MEMBER, null, null,
                "SYNC_CHECK", java.time.LocalDate.of(2026, 12, 4), false, false))
                .extracting(AiRun::getId).containsExactly(1L);
        assertThat(runMapper.selectVisibleRuns(MEMBER, null, null,
                "SYNC_CHECK", java.time.LocalDate.of(2026, 12, 5), false, false)).isEmpty();
        assertThat(runMapper.selectVisibleRuns(MEMBER, null, null,
                "NIGHT_BATCH", java.time.LocalDate.of(2026, 12, 4), false, false)).isEmpty();
    }

    @Test
    @DisplayName("project:manage 只影响项目准入，不把普通角色变成可看全项目的管理员")
    void projectManageOnlyAppliesToOwnOrAssignedRuns() {
        assertThat(visibleIds(11L, null, null, false, true)).containsExactly(55L);
        assertThat(visibleIds(11L, null, null, false, true)).doesNotContain(3L, 6L);
    }

    @Test
    @DisplayName("先限域再 LIMIT 50：55 条更新的他人 run 不会挤掉自己的旧 run")
    void scopeIsAppliedBeforeLimit() {
        for (int i = 0; i < 55; i++) {
            insertRun(200L + i, PROJECT, MEMBER, "SUCCEEDED",
                    String.format("2026-03-01 00:%02d:%02d", i / 60, i % 60));
        }
        insertRun(300L, PROJECT, 10L, "SUCCEEDED", "2024-01-01 00:00:00");

        assertThat(visibleIds(10L, null, null, false, false)).containsExactly(300L);
    }

    @Test
    @DisplayName("详情使用与列表相同的范围：他人 run、无项目 run、已处理指派都查不到")
    void detailUsesSameScope() {
        assertThat(runMapper.selectVisibleRunById(2L, SAME_PROJECT_MEMBER, false, false).getId())
                .isEqualTo(2L);
        assertThat(runMapper.selectVisibleRunById(1L, SAME_PROJECT_MEMBER, false, false)).isNull();
        assertThat(runMapper.selectVisibleRunById(7L, REVIEWER, false, false).getId())
                .isEqualTo(7L);
        assertThat(runMapper.selectVisibleRunById(8L, REVIEWER, false, false)).isNull();
        assertThat(runMapper.selectVisibleRunById(6L, REVIEWER, false, false)).isNull();
        assertThat(runMapper.selectVisibleRunById(5L, WORLD_ADMIN, true, false).getId())
                .isEqualTo(5L);
    }

    @Test
    @DisplayName("指标聚合 SQL：遵循 visibleScope、时间窗、unknownRuns 与调用计数，无权项目返回 0")
    void metricsQueriesRespectScopeWindowAndUnknownStates() {
        java.time.LocalDateTime since = java.time.LocalDateTime.of(2026, 1, 1, 0, 0, 0);
        jdbcTemplate.update("UPDATE ai_run SET started_at = ?, finished_at = ? WHERE id = 1",
                Timestamp.valueOf("2026-01-01 00:00:01"), Timestamp.valueOf("2026-01-01 00:00:11"));
        jdbcTemplate.update("UPDATE ai_run SET started_at = ?, finished_at = ? WHERE id = 2",
                Timestamp.valueOf("2026-01-01 00:00:10"), Timestamp.valueOf("2026-01-01 00:00:05"));
        jdbcTemplate.update("INSERT INTO ai_run_node (id, run_id, status) VALUES (1, 1, 'UNKNOWN')");
        jdbcTemplate.update("INSERT INTO ai_invocation (id, run_id, status) VALUES (1, 1, 'SUCCEEDED')");
        jdbcTemplate.update("INSERT INTO ai_invocation (id, run_id, status) VALUES (2, 2, 'STARTED')");
        jdbcTemplate.update("INSERT INTO ai_invocation (id, run_id, status) VALUES (3, 3, 'UNKNOWN')");
        insertRun(400L, PROJECT, MANAGER, "FAILED", "2025-12-01 00:00:00");

        // 无权项目返回全 0，不泄露 run #3 与 invocation #3
        AiRunMapper.RunMetricsSummaryRow denied = runMapper.selectVisibleRunMetrics(
                MEMBER, FOREIGN_PROJECT, since, false, false);
        assertThat(denied.getTotalRuns()).isZero();
        AiRunMapper.InvocationMetricsRow deniedInv = runMapper.selectVisibleInvocationMetrics(
                MEMBER, FOREIGN_PROJECT, since, false, false);
        assertThat(deniedInv.getTotalInvocations()).isZero();

        // 项目负责人看到 PROJECT 时间窗内 6 条（#1,#2,#4,#7,#8,#9），不包含窗口外 #400 与他项目 #3/#6/#55
        AiRunMapper.RunMetricsSummaryRow mgrSummary = runMapper.selectVisibleRunMetrics(
                MANAGER, PROJECT, since, false, false);
        assertThat(mgrSummary.getTotalRuns()).isEqualTo(6L);
        assertThat(mgrSummary.getSucceededRuns()).isEqualTo(5L);
        assertThat(mgrSummary.getRunningRuns()).isEqualTo(1L);
        assertThat(mgrSummary.getUnknownRuns()).isEqualTo(2L);

        // 耗时样本仅返回 finished_at >= started_at 的 run #1，排除倒挂的 run #2
        assertThat(runMapper.selectVisibleRunDurations(MANAGER, PROJECT, since, false, false))
                .hasSize(1);

        AiRunMapper.InvocationMetricsRow mgrInv = runMapper.selectVisibleInvocationMetrics(
                MANAGER, PROJECT, since, false, false);
        assertThat(mgrInv.getTotalInvocations()).isEqualTo(2L);
        assertThat(mgrInv.getUnknownInvocations()).isEqualTo(1L);
    }

    private List<Long> visibleIds(Long userId, Long projectId, String status,
                                  boolean globalAdmin, boolean projectManage) {
        return runMapper.selectVisibleRuns(userId, projectId, status, null, null, globalAdmin, projectManage)
                .stream()
                .map(AiRun::getId)
                .toList();
    }

    private void insertRun(long id, Long projectId, long ownerUserId, String status,
                           String createdAt) {
        Timestamp at = Timestamp.valueOf(createdAt);
        jdbcTemplate.update("""
                INSERT INTO ai_run (
                    id, run_no, kind, sop_code, sop_version, project_id, owner_user_id,
                    biz_date, trigger_source, status, epoch, attempt, created_at, updated_at
                ) VALUES (?, ?, 'NIGHT_BATCH', 'night-batch', 1, ?, ?, ?, 'API', ?, 0, 0, ?, ?)
                """, id, "NR-" + id, projectId, ownerUserId,
                Date.valueOf("2026-01-01"), status, at, at);
    }

    private void insertGate(long id, long runId, long assigneeUserId, String status) {
        insertGate(id, runId, assigneeUserId, status, null);
    }

    private void insertGate(long id, long runId, long assigneeUserId, String status,
                            Timestamp dueAt) {
        jdbcTemplate.update("""
                INSERT INTO ai_gate (id, run_id, assignee_user_id, status, due_at)
                VALUES (?, ?, ?, ?, ?)
                """, id, runId, assigneeUserId, status, dueAt);
    }

    private void setGateDueAt(long id, Timestamp dueAt) {
        jdbcTemplate.update("UPDATE ai_gate SET due_at = ? WHERE id = ?", dueAt, id);
    }

    private String gateStatus(long id) {
        return jdbcTemplate.queryForObject(
                "SELECT status FROM ai_gate WHERE id = ?", String.class, id);
    }

    private Timestamp databaseNow() {
        return jdbcTemplate.queryForObject("SELECT NOW()", Timestamp.class);
    }

}

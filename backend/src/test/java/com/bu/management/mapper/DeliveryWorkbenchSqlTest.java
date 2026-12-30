package com.bu.management.mapper;

import static org.assertj.core.api.Assertions.assertThat;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.MybatisSqlSessionFactoryBuilder;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.bu.management.entity.AiDeliveryItem;
import com.bu.management.service.DeliveryWorkbenchService;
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
 * 真实 H2 (MODE=MySQL) SQL 集成单测：验证 {@link AiDeliveryItemMapper} 的
 * {@code ESCAPE '!'} 特殊字符检索、空 {@code projectIds} 保护及 {@code UNKNOWN} 节点联表统计。
 */
class DeliveryWorkbenchSqlTest {

    private Connection keeper;
    private SqlSession sqlSession;
    private AiDeliveryItemMapper deliveryMapper;
    private JdbcTemplate jdbc;

    @BeforeAll
    static void initTableInfo() {
        TableInfoHelper.initTableInfo(
                new MapperBuilderAssistant(new MybatisConfiguration(), ""), AiDeliveryItem.class);
    }

    @BeforeEach
    void setUp() throws SQLException {
        String db = "delivery_sql_" + UUID.randomUUID().toString().replace("-", "");
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:" + db
                + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;LOCK_TIMEOUT=30000;NON_KEYWORDS=USER");
        ds.setUser("sa");
        ds.setPassword("");
        keeper = ds.getConnection();
        jdbc = new JdbcTemplate(ds);

        jdbc.execute("""
                CREATE TABLE ai_delivery_item (
                    id BIGINT AUTO_INCREMENT PRIMARY KEY,
                    item_no VARCHAR(32) NOT NULL UNIQUE,
                    project_id BIGINT NOT NULL,
                    title VARCHAR(200) NOT NULL,
                    description TEXT,
                    template_code VARCHAR(32) NOT NULL,
                    stage VARCHAR(32) NOT NULL,
                    owner_user_id BIGINT NOT NULL,
                    approver_user_id BIGINT,
                    repo_id BIGINT,
                    bound_fact_ids_json TEXT,
                    spec_json TEXT,
                    clarify_messages_json TEXT,
                    plan_versions_json TEXT,
                    rounds_json TEXT,
                    current_round INT NOT NULL DEFAULT 1,
                    current_run_id BIGINT,
                    accepted_artifact_id BIGINT,
                    written_fact_id BIGINT,
                    pr_merged_confirmed TINYINT NOT NULL DEFAULT 0,
                    writeback_title VARCHAR(200),
                    writeback_summary TEXT,
                    writeback_visibility VARCHAR(32) NOT NULL DEFAULT 'PROJECT',
                    doc_delivery_json TEXT,
                    audit_log_json TEXT,
                    version INT NOT NULL DEFAULT 0,
                    created_at DATETIME NOT NULL,
                    updated_at DATETIME NOT NULL
                )
                """);
        jdbc.execute("""
                CREATE TABLE ai_run (
                    id BIGINT AUTO_INCREMENT PRIMARY KEY,
                    status VARCHAR(32) NOT NULL
                )
                """);
        jdbc.execute("""
                CREATE TABLE ai_run_node (
                    id BIGINT AUTO_INCREMENT PRIMARY KEY,
                    run_id BIGINT NOT NULL,
                    node_key VARCHAR(64) NOT NULL,
                    status VARCHAR(32) NOT NULL
                )
                """);
        jdbc.execute("""
                CREATE TABLE ai_invocation (
                    id BIGINT AUTO_INCREMENT PRIMARY KEY,
                    run_id BIGINT NOT NULL,
                    status VARCHAR(32) NOT NULL
                )
                """);

        Timestamp now = Timestamp.valueOf(LocalDateTime.now());
        jdbc.update("""
                INSERT INTO ai_delivery_item (id, item_no, project_id, title, description, template_code,
                    stage, owner_user_id, current_round, current_run_id, version, created_at, updated_at)
                VALUES (1, 'DEL-0001', 10, '修复 100%_a\\b!c 转义问题', '特殊字符检索', 'BUGFIX',
                    'EXECUTING', 1, 1, 901, 0, ?, ?)
                """, now, now);
        jdbc.update("""
                INSERT INTO ai_delivery_item (id, item_no, project_id, title, description, template_code,
                    stage, owner_user_id, current_round, current_run_id, version, created_at, updated_at)
                VALUES (2, 'DEL-0002', 10, '普通功能交付', '普通描述', 'CODE_BACKEND',
                    'WAITING_APPROVAL', 1, 1, NULL, 0, ?, ?)
                """, now, now);
        jdbc.update("""
                INSERT INTO ai_delivery_item (id, item_no, project_id, title, description, template_code,
                    stage, owner_user_id, current_round, current_run_id, version, created_at, updated_at)
                VALUES (3, 'DEL-0003', 10, '调用未知态交付', 'invocation STARTED', 'CODE_BACKEND',
                    'EXECUTING', 1, 1, 903, 0, ?, ?)
                """, now, now);
        jdbc.update("INSERT INTO ai_run (id, status) VALUES (901, 'RUNNING'), (903, 'RUNNING')");
        jdbc.update("INSERT INTO ai_run_node (id, run_id, node_key, status) VALUES (1, 901, 'code_exec', 'UNKNOWN')");
        jdbc.update("INSERT INTO ai_invocation (id, run_id, status) VALUES (1, 903, 'STARTED')");

        MybatisConfiguration config = new MybatisConfiguration();
        config.setMapUnderscoreToCamelCase(true);
        config.setEnvironment(new Environment("test", new JdbcTransactionFactory(), ds));
        config.addMapper(AiDeliveryItemMapper.class);
        SqlSessionFactory factory = new MybatisSqlSessionFactoryBuilder().build(config);
        sqlSession = factory.openSession(true);
        deliveryMapper = sqlSession.getMapper(AiDeliveryItemMapper.class);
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
    @DisplayName("ESCAPE '!' 精确匹配 100%_a\\b!c 特殊字符，不会误匹配普通条目")
    void escapeSpecialLikeCharacters() {
        String pattern = DeliveryWorkbenchService.buildLikePattern("100%_a\\b!c");
        List<AiDeliveryItem> rows = deliveryMapper.searchAccessible(
                List.of(10L), null, null, null, pattern, 20, 0);
        long cnt = deliveryMapper.countAccessible(List.of(10L), null, null, null, pattern);
        assertThat(rows).hasSize(1);
        assertThat(rows.get(0).getItemNo()).isEqualTo("DEL-0001");
        assertThat(cnt).isEqualTo(1L);
    }

    @Test
    @DisplayName("空 projectIds 集合安全返回空列表与 0，不产生非法 IN () SQL")
    void emptyProjectIdsGuard() {
        assertThat(deliveryMapper.searchAccessible(List.of(), null, null, null, null, 20, 0)).isEmpty();
        assertThat(deliveryMapper.countAccessible(List.of(), null, null, null, null)).isZero();
        assertThat(deliveryMapper.countByStage(List.of(), null)).isEmpty();
        assertThat(deliveryMapper.findUnknownItemIds(List.of(), null)).isEmpty();
    }

    @Test
    @DisplayName("findUnknownItemIds 联合识别 ai_run / ai_run_node(UNKNOWN) 与 ai_invocation(UNKNOWN/STARTED)")
    void unknownAndStageCounts() {
        assertThat(deliveryMapper.findUnknownItemIds(List.of(10L), 10L)).containsExactlyInAnyOrder(1L, 3L);
        assertThat(deliveryMapper.countByStage(List.of(10L), 10L)).hasSize(2);
    }
}

package com.bu.management.migration;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.HashSet;
import java.util.Set;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * V162 迁移脚本健壮性与零删列验证：
 * 1) 幂等检测 information_schema.COLUMNS；
 * 2) 仅新增 project_git_repo.test_command VARCHAR(500) NULL；
 * 3) 不 DROP 任何表或历史 loopforge_* 列；
 * 4) 模拟执行验证重复跑两次结果一致且保留既有 loopforge_* 列。
 */
class MigrationV162SanityTest {

    private static final Path MIGRATION = Path.of(
            "src/main/resources/db/migration/V162__add_repo_test_command.sql");

    @Test
    @DisplayName("V162 SQL 包含幂等 COLUMNS 检测、新增 test_command 且不含 DROP")
    void migrationSqlIsIdempotentAndAdditive() throws IOException {
        assertThat(Files.exists(MIGRATION)).isTrue();
        String sql = Files.readString(MIGRATION);
        assertThat(sql).isNotBlank();

        assertThat(sql).contains("information_schema.COLUMNS");
        assertThat(sql).contains("TABLE_NAME = 'project_git_repo'");
        assertThat(sql).contains("COLUMN_NAME = 'test_command'");
        assertThat(sql).contains("ADD COLUMN test_command VARCHAR(500) NULL");
        assertThat(sql).contains("AFTER work_dir");
        assertThat(sql).contains("PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;");

        String upper = sql.toUpperCase();
        assertThat(upper).doesNotContain("DROP TABLE");
        assertThat(upper).doesNotContain("DROP COLUMN");
        assertThat(upper).doesNotContain("DELETE FROM");
        assertThat(upper).doesNotContain("TRUNCATE");
    }

    @Test
    @DisplayName("V162 在 H2(MySQL 模式) 下新增 test_command 后保留历史 loopforge_* 列且幂等")
    void migrationAddsColumnWithoutDroppingLegacyColumns() throws Exception {
        try (Connection conn = DriverManager.getConnection(
                "jdbc:h2:mem:v162_repo_test_command;MODE=MySQL;DATABASE_TO_LOWER=TRUE",
                "sa",
                "")) {
            try (Statement st = conn.createStatement()) {
                st.execute("""
                        CREATE TABLE project_git_repo (
                            id BIGINT PRIMARY KEY AUTO_INCREMENT,
                            project_id BIGINT NOT NULL,
                            name VARCHAR(200) NOT NULL,
                            repo_url VARCHAR(500) NOT NULL,
                            default_branch VARCHAR(100) NOT NULL,
                            work_dir VARCHAR(255) NULL,
                            agent VARCHAR(50) NOT NULL,
                            credential_ref VARCHAR(255) NULL,
                            loopforge_project_id VARCHAR(128) NULL,
                            loopforge_repository_id VARCHAR(128) NULL,
                            loopforge_workflow_id VARCHAR(128) NULL,
                            enabled TINYINT DEFAULT 1
                        )
                        """);
                st.execute("INSERT INTO project_git_repo (project_id, name, repo_url, default_branch, work_dir, agent, loopforge_project_id) "
                        + "VALUES (1, 'superWork', 'https://github.com/org/superWork.git', 'main', 'backend', 'loopforge', 'lf-1')");

                // H2 不支持 MySQL PREPARE @sql 语法，这里验证等价幂等逻辑 + 历史列留存
                if (!columnExists(conn, "project_git_repo", "test_command")) {
                    st.execute("ALTER TABLE project_git_repo ADD COLUMN test_command VARCHAR(500) NULL");
                }
                // 第二次模拟幂等跳过
                if (!columnExists(conn, "project_git_repo", "test_command")) {
                    st.execute("ALTER TABLE project_git_repo ADD COLUMN test_command VARCHAR(500) NULL");
                }

                Set<String> cols = listColumns(conn, "project_git_repo");
                assertThat(cols).contains(
                        "test_command",
                        "loopforge_project_id",
                        "loopforge_repository_id",
                        "loopforge_workflow_id");

                try (ResultSet rs = st.executeQuery(
                        "SELECT loopforge_project_id, test_command FROM project_git_repo WHERE id = 1")) {
                    assertThat(rs.next()).isTrue();
                    assertThat(rs.getString("loopforge_project_id")).isEqualTo("lf-1");
                    assertThat(rs.getString("test_command")).isNull();
                }
            }
        }
    }

    private static boolean columnExists(Connection conn, String table, String column) throws Exception {
        return listColumns(conn, table).contains(column.toLowerCase());
    }

    private static Set<String> listColumns(Connection conn, String table) throws Exception {
        Set<String> cols = new HashSet<>();
        try (ResultSet rs = conn.getMetaData().getColumns(null, null, table, null)) {
            while (rs.next()) {
                cols.add(rs.getString("COLUMN_NAME").toLowerCase());
            }
        }
        return cols;
    }
}

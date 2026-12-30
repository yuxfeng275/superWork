package com.bu.management.migration;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * V163 迁移脚本健壮性与行为验证：
 * 将「知识库」（/knowledge）移入顶级「AI 交付」（/sec-delivery）第 4 位、
 * 保留子菜单字段与既有授权、不碰其他菜单、零越权父授权与重复执行幂等。
 */
class MigrationV163SanityTest {

    private static final Path MIGRATION = Path.of(
            "src/main/resources/db/migration/V163__move_knowledge_under_ai_delivery.sql");

    @Test
    @DisplayName("V163 迁移文件存在且包含目标变量、子菜单迁移与零越权父授权")
    void migrationSqlContainsExpectedClauses() throws IOException {
        assertThat(Files.exists(MIGRATION)).isTrue();
        String sql = Files.readString(MIGRATION);
        assertThat(sql).isNotBlank();

        assertThat(sql).contains("SET @sec_delivery_id =");
        assertThat(sql).contains("WHERE path = '/sec-delivery'");
        assertThat(sql).contains("SET @knowledge_menu_id =");
        assertThat(sql).contains("WHERE path = '/knowledge'");
        assertThat(sql).contains("parent_id = @sec_delivery_id");
        assertThat(sql).contains("sort_order = 4");
        assertThat(sql).contains("INSERT IGNORE INTO sys_role_menu (role_id, menu_id)");
        assertThat(sql).contains("m.id = @knowledge_menu_id");

        String upper = sql.toUpperCase();
        assertThat(upper).doesNotContain("DELETE FROM SYS_ROLE_MENU");
        assertThat(upper).doesNotContain("DELETE FROM SYS_MENU");
        assertThat(sql).doesNotContain("WHERE path = '/system'");
    }

    @Test
    @DisplayName("V163 在 H2(MySQL 模式) 连续执行两次完全幂等，且严格保留原字段、不动老菜单、零越权父授权")
    void migrationExecutesIdempotentlyOnH2WithoutPrivilegeEscalation() throws Exception {
        String migrationSql = Files.readString(MIGRATION);

        try (Connection conn = DriverManager.getConnection(
                "jdbc:h2:mem:v163_menu_migration;MODE=MySQL;DATABASE_TO_LOWER=TRUE",
                "sa",
                "")) {
            try (Statement st = conn.createStatement()) {
                st.execute("""
                        CREATE TABLE sys_menu (
                            id BIGINT PRIMARY KEY AUTO_INCREMENT,
                            parent_id BIGINT DEFAULT 0,
                            name VARCHAR(50) NOT NULL,
                            icon VARCHAR(100),
                            path VARCHAR(200),
                            component VARCHAR(200),
                            sort_order INT DEFAULT 0,
                            visible TINYINT DEFAULT 1,
                            status TINYINT DEFAULT 1
                        )
                        """);
                st.execute("""
                        CREATE TABLE sys_role_menu (
                            id BIGINT PRIMARY KEY AUTO_INCREMENT,
                            role_id BIGINT NOT NULL,
                            menu_id BIGINT NOT NULL,
                            UNIQUE (role_id, menu_id)
                        )
                        """);

                // 模拟 V161 迁移后的菜单状态
                st.execute("INSERT INTO sys_menu (id, parent_id, name, icon, path, component, sort_order, visible, status) VALUES "
                        + "(40, 0, 'AI 交付', 'BranchesOutlined', '/sec-delivery', NULL, 3, 1, 1),"
                        + "(101, 40, '项目空间', 'Folder', '/project-space', 'ProjectSpaceView', 1, 1, 1),"
                        + "(102, 40, '需求交付', 'BranchesOutlined', '/delivery', 'DeliveryWorkbenchView', 2, 1, 1),"
                        + "(103, 40, 'AI 运行记录', 'BranchesOutlined', '/ai-runs', 'AiRunsView', 3, 1, 1),"
                        + "(50, 0, '系统', 'SettingOutlined', '/system', NULL, 6, 1, 1),"
                        + "(51, 50, '用户管理', 'UserOutlined', '/system/users', 'UsersView', 1, 1, 1),"
                        + "(60, 50, '知识库', 'BookOutlined', '/knowledge', 'KnowledgeView', 108, 1, 1),"
                        + "(30, 0, '销售管理', 'TrendCharts', '/sec-sales', NULL, 4, 1, 1)");

                // 角色 1：已有 /sec-delivery + 3 个子菜单 + /system + /knowledge + /system/users
                // 角色 2：仅有 /system + /knowledge（无 /sec-delivery，验证仅补授 /sec-delivery，不越权新增其他子菜单且保留 /system）
                // 角色 3：仅有 /system + /system/users（无 /knowledge，绝不能获得 /sec-delivery）
                // 角色 4：仅有 /sec-sales（无关角色，绝不能获得 /sec-delivery）
                st.execute("INSERT INTO sys_role_menu (role_id, menu_id) VALUES "
                        + "(1, 40), (1, 101), (1, 102), (1, 103), (1, 50), (1, 51), (1, 60),"
                        + "(2, 50), (2, 60),"
                        + "(3, 50), (3, 51),"
                        + "(4, 30)");
            }

            // 连续执行两次验证幂等性
            executeScript(conn, migrationSql);
            executeScript(conn, migrationSql);

            // 1. /knowledge 仅更新 parent_id 与 sort_order，保留全部原字段与 id
            assertMenuRow(conn, "/knowledge", 60L, 40L, "知识库", "BookOutlined", "KnowledgeView", 4, 1, 1);

            // 2. 其他菜单（含 /sec-delivery、已有 3 个子菜单、/system、/system/users、/sec-sales）未被改动
            assertMenuRow(conn, "/sec-delivery", 40L, 0L, "AI 交付", "BranchesOutlined", null, 3, 1, 1);
            assertMenuRow(conn, "/project-space", 101L, 40L, "项目空间", "Folder", "ProjectSpaceView", 1, 1, 1);
            assertMenuRow(conn, "/delivery", 102L, 40L, "需求交付", "BranchesOutlined", "DeliveryWorkbenchView", 2, 1, 1);
            assertMenuRow(conn, "/ai-runs", 103L, 40L, "AI 运行记录", "BranchesOutlined", "AiRunsView", 3, 1, 1);
            assertMenuRow(conn, "/system", 50L, 0L, "系统", "SettingOutlined", null, 6, 1, 1);
            assertMenuRow(conn, "/system/users", 51L, 50L, "用户管理", "UserOutlined", "UsersView", 1, 1, 1);
            assertMenuRow(conn, "/sec-sales", 30L, 0L, "销售管理", "TrendCharts", null, 4, 1, 1);

            // 3. 零越权父授权 + 保留既有 /system 与子菜单授权
            assertThat(queryLongs(conn, "SELECT menu_id FROM sys_role_menu WHERE role_id = 1 ORDER BY menu_id"))
                    .containsExactly(40L, 50L, 51L, 60L, 101L, 102L, 103L);
            assertThat(queryLongs(conn, "SELECT menu_id FROM sys_role_menu WHERE role_id = 2 ORDER BY menu_id"))
                    .containsExactly(40L, 50L, 60L);
            assertThat(queryLongs(conn, "SELECT menu_id FROM sys_role_menu WHERE role_id = 3 ORDER BY menu_id"))
                    .containsExactly(50L, 51L);
            assertThat(queryLongs(conn, "SELECT menu_id FROM sys_role_menu WHERE role_id = 4 ORDER BY menu_id"))
                    .containsExactly(30L);
        }
    }

    private static void assertMenuRow(
            Connection conn,
            String path,
            long expectedId,
            long expectedParentId,
            String expectedName,
            String expectedIcon,
            String expectedComponent,
            int expectedSortOrder,
            int expectedVisible,
            int expectedStatus) throws Exception {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT id, parent_id, name, icon, component, sort_order, visible, status FROM sys_menu WHERE path = ?")) {
            ps.setString(1, path);
            try (ResultSet rs = ps.executeQuery()) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getLong("id")).isEqualTo(expectedId);
                assertThat(rs.getLong("parent_id")).isEqualTo(expectedParentId);
                assertThat(rs.getString("name")).isEqualTo(expectedName);
                assertThat(rs.getString("icon")).isEqualTo(expectedIcon);
                assertThat(rs.getString("component")).isEqualTo(expectedComponent);
                assertThat(rs.getInt("sort_order")).isEqualTo(expectedSortOrder);
                assertThat(rs.getInt("visible")).isEqualTo(expectedVisible);
                assertThat(rs.getInt("status")).isEqualTo(expectedStatus);
                assertThat(rs.next()).isFalse();
            }
        }
    }

    private static List<Long> queryLongs(Connection conn, String sql) throws Exception {
        List<Long> result = new ArrayList<>();
        try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            while (rs.next()) {
                result.add(rs.getLong(1));
            }
        }
        return result;
    }

    private static void executeScript(Connection conn, String sql) throws Exception {
        StringBuilder cleaned = new StringBuilder();
        for (String line : sql.split("\n")) {
            if (!line.trim().startsWith("--")) {
                cleaned.append(line).append('\n');
            }
        }
        try (Statement st = conn.createStatement()) {
            for (String raw : cleaned.toString().split(";")) {
                String stmt = raw.trim();
                if (!stmt.isEmpty()) {
                    st.execute(stmt);
                }
            }
        }
    }
}

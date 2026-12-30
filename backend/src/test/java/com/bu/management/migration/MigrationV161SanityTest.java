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
 * V161 迁移脚本健壮性与行为验证：
 * 新建顶级「AI 交付」（/sec-delivery）菜单、迁入 3 个 AI 交付子菜单、零越权父授权与重复执行幂等。
 */
class MigrationV161SanityTest {

    private static final Path MIGRATION = Path.of(
            "src/main/resources/db/migration/V161__move_delivery_space_to_top_level_menu.sql");

    @Test
    @DisplayName("V161 迁移文件存在且包含顶级菜单、三个子菜单迁移与零越权父授权")
    void migrationSqlContainsExpectedClauses() throws IOException {
        assertThat(Files.exists(MIGRATION)).isTrue();
        String sql = Files.readString(MIGRATION);
        assertThat(sql).isNotBlank();

        assertThat(sql).contains("INSERT INTO sys_menu (parent_id, name, icon, path, component, sort_order, visible, status)");
        assertThat(sql).contains("'AI 交付'");
        assertThat(sql).contains("'BranchesOutlined'");
        assertThat(sql).contains("'/sec-delivery'");
        assertThat(sql).contains("SET @sec_delivery_id =");

        assertThat(sql).contains("WHERE path = '/project-space'");
        assertThat(sql).contains("WHERE path = '/delivery'");
        assertThat(sql).contains("WHERE path = '/ai-runs'");
        assertThat(sql).contains("sort_order = 1");
        assertThat(sql).contains("sort_order = 2");
        assertThat(sql).contains("sort_order = 3");

        assertThat(sql).contains("INSERT IGNORE INTO sys_role_menu (role_id, menu_id)");
        assertThat(sql).contains("m.path IN ('/project-space', '/delivery', '/ai-runs')");
        assertThat(sql.toUpperCase()).doesNotContain("DELETE FROM SYS_ROLE_MENU");
        assertThat(sql.toUpperCase()).doesNotContain("DELETE FROM SYS_MENU");
    }

    @Test
    @DisplayName("V161 在 H2(MySQL 模式) 连续执行两次完全幂等，且严格满足零越权与不改老菜单")
    void migrationExecutesIdempotentlyOnH2WithoutPrivilegeEscalation() throws Exception {
        String migrationSql = Files.readString(MIGRATION);

        try (Connection conn = DriverManager.getConnection(
                "jdbc:h2:mem:v161_menu_migration;MODE=MySQL;DATABASE_TO_LOWER=TRUE",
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

                // 模拟迁移前状态：顶级工作台(21)及其子菜单（含老菜单 /requirements 与 3 个待迁移菜单）
                st.execute("INSERT INTO sys_menu (id, parent_id, name, icon, path, component, sort_order, visible, status) VALUES "
                        + "(21, 0, '工作台', 'HomeFilled', '/sec-work', NULL, 1, 1, 1),"
                        + "(22, 21, '需求管理', 'Document', '/requirements', 'RequirementsView', 3, 1, 1),"
                        + "(101, 21, '项目空间', 'Folder', '/project-space', 'ProjectSpaceView', 1, 1, 1),"
                        + "(102, 21, '需求交付', 'BranchesOutlined', '/delivery', 'DeliveryWorkbenchView', 2, 1, 1),"
                        + "(103, 21, 'AI 运行记录', 'BranchesOutlined', '/ai-runs', 'AiRunsView', 9, 1, 1),"
                        + "(30, 0, '销售管理', 'TrendCharts', '/sec-sales', NULL, 4, 1, 1)");

                // 角色 1：拥有工作台 + 全部 3 个 AI 交付菜单
                // 角色 2：仅拥有 /ai-runs（验证只补授父目录 /sec-delivery，不越权新增 /project-space 或 /delivery）
                // 角色 3：仅拥有 /sec-work + /requirements（无任一 AI 交付子菜单，绝不能获得 /sec-delivery）
                // 角色 4：仅拥有 /sec-sales（绝不能获得 /sec-delivery）
                st.execute("INSERT INTO sys_role_menu (role_id, menu_id) VALUES "
                        + "(1, 21), (1, 22), (1, 101), (1, 102), (1, 103),"
                        + "(2, 21), (2, 103),"
                        + "(3, 21), (3, 22),"
                        + "(4, 30)");
            }

            // 连续执行两次验证幂等性
            executeScript(conn, migrationSql);
            executeScript(conn, migrationSql);

            // 1. 顶级菜单「AI 交付」唯一且属性完整
            List<Long> secDeliveryIds = queryLongs(conn, "SELECT id FROM sys_menu WHERE path = '/sec-delivery'");
            assertThat(secDeliveryIds).hasSize(1);
            long secDeliveryId = secDeliveryIds.get(0);

            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT parent_id, name, icon, path, component, sort_order, visible, status FROM sys_menu WHERE id = ?")) {
                ps.setLong(1, secDeliveryId);
                try (ResultSet rs = ps.executeQuery()) {
                    assertThat(rs.next()).isTrue();
                    assertThat(rs.getLong("parent_id")).isEqualTo(0L);
                    assertThat(rs.getString("name")).isEqualTo("AI 交付");
                    assertThat(rs.getString("icon")).isEqualTo("BranchesOutlined");
                    assertThat(rs.getString("path")).isEqualTo("/sec-delivery");
                    assertThat(rs.getString("component")).isNull();
                    assertThat(rs.getInt("sort_order")).isEqualTo(3);
                    assertThat(rs.getInt("visible")).isEqualTo(1);
                    assertThat(rs.getInt("status")).isEqualTo(1);
                }
            }

            // 2. 三个子菜单保留原 id/name/icon/component，仅变更 parent_id 与 sort_order
            assertChildMenu(conn, 101L, secDeliveryId, "项目空间", "Folder", "/project-space", "ProjectSpaceView", 1);
            assertChildMenu(conn, 102L, secDeliveryId, "需求交付", "BranchesOutlined", "/delivery", "DeliveryWorkbenchView", 2);
            assertChildMenu(conn, 103L, secDeliveryId, "AI 运行记录", "BranchesOutlined", "/ai-runs", "AiRunsView", 3);

            // 3. 老菜单 /requirements 未被触碰
            assertChildMenu(conn, 22L, 21L, "需求管理", "Document", "/requirements", "RequirementsView", 3);

            // 4. 零越权父授权 + 保留既有 /sec-work 授权
            assertThat(queryLongs(conn, "SELECT menu_id FROM sys_role_menu WHERE role_id = 1 ORDER BY menu_id"))
                    .containsExactlyInAnyOrder(21L, 22L, 101L, 102L, 103L, secDeliveryId);
            assertThat(queryLongs(conn, "SELECT menu_id FROM sys_role_menu WHERE role_id = 2 ORDER BY menu_id"))
                    .containsExactlyInAnyOrder(21L, 103L, secDeliveryId);
            assertThat(queryLongs(conn, "SELECT menu_id FROM sys_role_menu WHERE role_id = 3 ORDER BY menu_id"))
                    .containsExactlyInAnyOrder(21L, 22L);
            assertThat(queryLongs(conn, "SELECT menu_id FROM sys_role_menu WHERE role_id = 4 ORDER BY menu_id"))
                    .containsExactlyInAnyOrder(30L);
        }
    }

    private static void assertChildMenu(
            Connection conn,
            long expectedId,
            long expectedParentId,
            String expectedName,
            String expectedIcon,
            String expectedPath,
            String expectedComponent,
            int expectedSortOrder) throws Exception {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT id, parent_id, name, icon, path, component, sort_order FROM sys_menu WHERE path = ?")) {
            ps.setString(1, expectedPath);
            try (ResultSet rs = ps.executeQuery()) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getLong("id")).isEqualTo(expectedId);
                assertThat(rs.getLong("parent_id")).isEqualTo(expectedParentId);
                assertThat(rs.getString("name")).isEqualTo(expectedName);
                assertThat(rs.getString("icon")).isEqualTo(expectedIcon);
                assertThat(rs.getString("component")).isEqualTo(expectedComponent);
                assertThat(rs.getInt("sort_order")).isEqualTo(expectedSortOrder);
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

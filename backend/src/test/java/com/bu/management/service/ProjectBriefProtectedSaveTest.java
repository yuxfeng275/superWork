package com.bu.management.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import com.bu.management.mapper.AiBriefMapper;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.LocalDateTime;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/**
 * 夜间晨报写入的真实数据库保护：节点预检之后、模型写入之前恰好完成分发时，
 * 条件更新必须拒绝，正文/时间/送达信息保持不变；未送达仍允许修改。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:brief_night_protect;MODE=MySQL;DB_CLOSE_DELAY=-1;"
                + "DATABASE_TO_LOWER=TRUE;LOCK_TIMEOUT=30000;NON_KEYWORDS=USER"
})
@ActiveProfiles("test")
class ProjectBriefProtectedSaveTest {

    private static final long USER = 7L;
    private static final long PROJECT = 11L;
    private static final LocalDate DATE = LocalDate.of(2026, 12, 7);

    @Autowired
    private ProjectBriefService briefService;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @SpyBean
    private AiBriefMapper briefMapper;

    @BeforeEach
    void setUp() {
        jdbcTemplate.execute("DROP TABLE IF EXISTS ai_brief");
        jdbcTemplate.execute("""
                CREATE TABLE ai_brief (
                    id BIGINT AUTO_INCREMENT PRIMARY KEY,
                    user_id BIGINT NOT NULL,
                    project_id BIGINT NOT NULL DEFAULT 0,
                    brief_date DATE NOT NULL,
                    content TEXT,
                    source_task VARCHAR(255),
                    delivered_at TIMESTAMP,
                    delivery_channel VARCHAR(16),
                    created_at TIMESTAMP NOT NULL,
                    updated_at TIMESTAMP NOT NULL,
                    CONSTRAINT uk_brief_user_day UNIQUE (user_id, brief_date, project_id)
                )
                """);
    }

    @Test
    @DisplayName("节点检查后分发先提交：受保护更新 0 次，原正文/时间/送达信息不动")
    void deliveredAfterPrecheckIsNotOverwritten() {
        Long id = briefService.saveForNight(USER, PROJECT, DATE, "分发前正文", "night-1");
        briefService.markDelivered(id, "WECOM");

        String contentBefore = value("SELECT content FROM ai_brief WHERE id = ?", id);
        String taskBefore = value("SELECT source_task FROM ai_brief WHERE id = ?", id);
        Timestamp deliveredBefore = jdbcTemplate.queryForObject(
                "SELECT delivered_at FROM ai_brief WHERE id = ?", Timestamp.class, id);
        Timestamp updatedBefore = jdbcTemplate.queryForObject(
                "SELECT updated_at FROM ai_brief WHERE id = ?", Timestamp.class, id);

        assertThatThrownBy(() -> briefService.saveForNight(USER, PROJECT, DATE, "模型新正文", "night-2"))
                .isInstanceOf(ProjectBriefService.BriefDeliveredException.class)
                .hasMessageContaining("已分发");

        assertThat(value("SELECT content FROM ai_brief WHERE id = ?", id)).isEqualTo(contentBefore);
        assertThat(value("SELECT source_task FROM ai_brief WHERE id = ?", id)).isEqualTo(taskBefore);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT delivered_at FROM ai_brief WHERE id = ?", Timestamp.class, id))
                .isEqualTo(deliveredBefore);
        assertThat(value("SELECT delivery_channel FROM ai_brief WHERE id = ?", id)).isEqualTo("WECOM");
        assertThat(jdbcTemplate.queryForObject(
                "SELECT updated_at FROM ai_brief WHERE id = ?", Timestamp.class, id))
                .isEqualTo(updatedBefore);
        verify(briefMapper, never()).update(any(), any());
    }

    @Test
    @DisplayName("夜间保存显式使用 READ_COMMITTED，避免 MySQL 旧快照读不到唯一冲突赢家")
    void nightSaveDeclaresReadCommittedIsolation() throws Exception {
        Transactional tx = ProjectBriefService.class.getMethod("saveForNight",
                        Long.class, Long.class, LocalDate.class, String.class, String.class)
                .getAnnotation(Transactional.class);

        assertThat(tx).isNotNull();
        assertThat(tx.isolation()).isEqualTo(Isolation.READ_COMMITTED);
    }

    @Test
    @DisplayName("夜间保存缺核准日期：明确拒绝，不回退今天，零写入")
    void missingApprovedDateIsRejected() {
        assertThatThrownBy(() -> briefService.saveForNight(USER, PROJECT, null, "无日期正文", "night-1"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("核准日期");

        assertThat(jdbcTemplate.queryForObject("SELECT COUNT(*) FROM ai_brief", Long.class)).isZero();
    }

    @Test
    @DisplayName("未送达仍允许修改；普通白天写入保持原覆盖语义")
    void undeliveredCanBeModifiedAndDaytimeSaveKeepsOldBehavior() {
        Long id = briefService.saveForNight(USER, PROJECT, DATE, "初稿", "night-1");

        assertThat(briefService.saveForNight(USER, PROJECT, DATE, "修改稿", "night-2")).isEqualTo(id);
        assertThat(value("SELECT content FROM ai_brief WHERE id = ?", id)).isEqualTo("修改稿");
        assertThat(jdbcTemplate.queryForObject(
                "SELECT delivered_at FROM ai_brief WHERE id = ?", Timestamp.class, id)).isNull();

        briefService.markDelivered(id, "WECOM");
        assertThat(briefService.save(USER, PROJECT, DATE, "白天补写", "day-1")).isEqualTo(id);
        assertThat(value("SELECT content FROM ai_brief WHERE id = ?", id)).isEqualTo("白天补写");
        assertThat(value("SELECT delivery_channel FROM ai_brief WHERE id = ?", id)).isEqualTo("WECOM");
    }

    @Test
    @DisplayName("插入撞唯一键：回读已送达行后拒绝，原内容不动")
    void insertRaceReadsBackDeliveredRowAndRejects() {
        jdbcTemplate.update("""
                INSERT INTO ai_brief
                    (user_id, project_id, brief_date, content, source_task, delivered_at,
                     delivery_channel, created_at, updated_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                """, USER, PROJECT, DATE, "已送达旧正文", "night-0",
                Timestamp.valueOf(LocalDateTime.of(2026, 12, 7, 7, 30)),
                "WECOM", Timestamp.valueOf(LocalDateTime.now()),
                Timestamp.valueOf(LocalDateTime.of(2026, 12, 7, 7, 30)));

        // 模拟 selectOne 先看到空，插入时才发现另一事务已提交同键行。
        doReturn(null).doCallRealMethod().when(briefMapper).selectOne(any());

        assertThatThrownBy(() -> briefService.saveForNight(USER, PROJECT, DATE, "并发新正文", "night-1"))
                .isInstanceOf(ProjectBriefService.BriefDeliveredException.class);

        assertThat(jdbcTemplate.queryForObject(
                "SELECT content FROM ai_brief WHERE user_id = ? AND project_id = ? AND brief_date = ?",
                String.class, USER, PROJECT, DATE)).isEqualTo("已送达旧正文");
        verify(briefMapper, never()).update(any(), any());
    }

    private String value(String sql, Object... args) {
        return jdbcTemplate.queryForObject(sql, String.class, args);
    }
}

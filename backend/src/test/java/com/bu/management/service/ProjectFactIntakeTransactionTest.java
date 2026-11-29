package com.bu.management.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.doReturn;

import com.bu.management.entity.ProjectFact;
import com.bu.management.mapper.ProjectFactMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

/**
 * 旧投递箱说明入口的真实 Spring 事务代理回归：事实写入后回读为空必须回滚，重试只留一条。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:project_fact_intake_tx;MODE=MySQL;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE;LOCK_TIMEOUT=30000;NON_KEYWORDS=USER"
})
@ActiveProfiles("test")
class ProjectFactIntakeTransactionTest {

    private static final Long PROJECT = 11L;
    private static final Long USER = 7L;

    @Autowired
    private ProjectFactIntakeService intakeService;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @SpyBean
    private ProjectFactMapper factMapper;

    @BeforeEach
    void setUp() {
        jdbcTemplate.execute("""
                CREATE TABLE IF NOT EXISTS project_fact (
                    id BIGINT AUTO_INCREMENT PRIMARY KEY,
                    project_id BIGINT NOT NULL,
                    source_type VARCHAR(32) NOT NULL,
                    source_ref VARCHAR(255) NOT NULL,
                    actor_id BIGINT,
                    happened_at TIMESTAMP NOT NULL,
                    title VARCHAR(300),
                    body TEXT,
                    digest VARCHAR(1000),
                    visibility VARCHAR(16) NOT NULL,
                    dedupe_hash CHAR(64) NOT NULL UNIQUE,
                    created_at TIMESTAMP NOT NULL,
                    updated_at TIMESTAMP NOT NULL
                )
                """);
        doCallRealMethod().when(factMapper).selectOne(any());
    }

    @AfterEach
    void tearDown() {
        jdbcTemplate.execute("DROP TABLE IF EXISTS project_fact");
    }

    @Test
    @DisplayName("说明写入后回读为空：Spring 事务回滚，重试只保留一条事实")
    void noteReadbackFailureRollsBackAndRetryLeavesOneRow() {
        // append 的首次 find 与入口回读都返回空：insert 已执行，但入口必须抛错并回滚。
        doReturn(null).when(factMapper).selectOne(any());

        assertThatThrownBy(() -> intakeService.intakeNote(PROJECT, USER, "交接说明", "正文", "PROJECT"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("事实未落库");
        assertThat(countRows()).isZero();

        doCallRealMethod().when(factMapper).selectOne(any());
        ProjectFact retry = intakeService.intakeNote(PROJECT, USER, "交接说明", "正文", "PROJECT");
        assertThat(retry.getId()).isNotNull();
        assertThat(retry.getSourceType()).isEqualTo(ProjectFactService.SOURCE_NOTE);
        assertThat(countRows()).isEqualTo(1L);
    }

    private long countRows() {
        Long count = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM project_fact", Long.class);
        return count == null ? 0L : count;
    }
}

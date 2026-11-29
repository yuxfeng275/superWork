package com.bu.management.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.MybatisSqlSessionFactoryBuilder;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.bu.management.config.ProjectContextProperties;
import com.bu.management.entity.ProjectFact;
import com.bu.management.mapper.BuKeyMatterMapper;
import com.bu.management.mapper.EmailMessageMapper;
import com.bu.management.mapper.MeetingMapper;
import com.bu.management.mapper.ProjectFactMapper;
import com.bu.management.mapper.ProjectMapper;
import com.bu.management.mapper.YunxiaoWorkitemCacheMapper;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.LocalDateTime;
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
 * 文件事实真实落库：首次插入用投递选择，已有 FILE_UPLOAD 重传不把窄可见性改宽。
 */
class ProjectFactVisibilityPersistenceTest {

    private static final Long PROJECT = 11L;
    private static final Long USER = 5L;
    private static final String REF = "file:11:" + "a".repeat(64);

    private JdbcDataSource dataSource;
    private Connection keeper;
    private SqlSession sqlSession;
    private ProjectFactMapper factMapper;
    private JdbcTemplate jdbcTemplate;
    private ProjectFactService service;

    @BeforeAll
    static void initTableInfo() {
        TableInfoHelper.initTableInfo(
                new MapperBuilderAssistant(new MybatisConfiguration(), ""), ProjectFact.class);
    }

    @BeforeEach
    void setUp() throws SQLException {
        String database = "project_fact_visibility_" + UUID.randomUUID().toString().replace("-", "");
        dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:" + database
                + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;LOCK_TIMEOUT=30000;NON_KEYWORDS=USER");
        dataSource.setUser("sa");
        dataSource.setPassword("");
        keeper = dataSource.getConnection();
        jdbcTemplate = new JdbcTemplate(dataSource);
        jdbcTemplate.execute("""
                CREATE TABLE project_fact (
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

        MybatisConfiguration configuration = new MybatisConfiguration();
        configuration.setMapUnderscoreToCamelCase(true);
        configuration.setEnvironment(new Environment(
                "project-fact-visibility-test", new JdbcTransactionFactory(), dataSource));
        configuration.addMapper(ProjectFactMapper.class);
        SqlSessionFactory factory = new MybatisSqlSessionFactoryBuilder().build(configuration);
        sqlSession = factory.openSession(true);
        factMapper = sqlSession.getMapper(ProjectFactMapper.class);

        ProjectContextProperties properties = new ProjectContextProperties();
        properties.setMaxSourceRows(50);
        service = new ProjectFactService(factMapper,
                mock(ProjectMapper.class), mock(MeetingMapper.class), mock(EmailMessageMapper.class),
                mock(YunxiaoWorkitemCacheMapper.class), mock(BuKeyMatterMapper.class), properties,
                mock(ProjectFactPolicy.class), new FactRedactionService(),
                mock(MeetingProjectAttributionService.class));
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
    @DisplayName("真实落库：首次 FILE_UPLOAD 用投递可见性，重传保持 OWNER 不改宽")
    void existingFileFactKeepsNarrowVisibilityOnReupload() {
        int first = service.appendManual(PROJECT, ProjectFactService.SOURCE_FILE_UPLOAD, REF,
                USER, LocalDateTime.now(), "纪要.md", "首版正文",
                ProjectFactService.VISIBILITY_OWNER);
        assertThat(first).isEqualTo(1);
        ProjectFact inserted = service.find(ProjectFactService.SOURCE_FILE_UPLOAD, REF);
        assertThat(inserted.getVisibility()).isEqualTo(ProjectFactService.VISIBILITY_OWNER);

        int second = service.appendManual(PROJECT, ProjectFactService.SOURCE_FILE_UPLOAD, REF,
                USER, LocalDateTime.now().plusMinutes(1), "纪要.md", "重传正文",
                ProjectFactService.VISIBILITY_PROJECT);
        assertThat(second).isEqualTo(1);

        ProjectFact updated = factMapper.selectById(inserted.getId());
        assertThat(updated.getVisibility()).isEqualTo(ProjectFactService.VISIBILITY_OWNER);
        assertThat(updated.getBody()).isEqualTo("重传正文");
        assertThat(updated.getTitle()).isEqualTo("纪要.md");
    }

    @Test
    @DisplayName("真实落库：原投递人显式收窄时从 PROJECT 收窄到 OWNER")
    void ownerCanNarrowFileFactVisibility() {
        String ref = "file:11:" + "d".repeat(64);
        LocalDateTime now = LocalDateTime.now();
        service.appendManual(PROJECT, ProjectFactService.SOURCE_FILE_UPLOAD, ref, USER, now,
                "公开标题", "公开正文", ProjectFactService.VISIBILITY_PROJECT);
        ProjectFact before = service.find(ProjectFactService.SOURCE_FILE_UPLOAD, ref);

        int updated = service.appendManual(PROJECT, ProjectFactService.SOURCE_FILE_UPLOAD, ref, USER,
                now.plusMinutes(1), "收窄标题", "收窄正文",
                ProjectFactService.VISIBILITY_OWNER);
        assertThat(updated).isEqualTo(1);
        ProjectFact after = factMapper.selectById(before.getId());
        assertThat(after.getVisibility()).isEqualTo(ProjectFactService.VISIBILITY_OWNER);
        assertThat(after.getBody()).isEqualTo("收窄正文");
    }

    @Test
    @DisplayName("真实落库：未知可见性拒绝更新且不落新说明")
    void unknownVisibilityRejectsUpdate() {
        String ref = "file:11:" + "e".repeat(64);
        LocalDateTime now = LocalDateTime.now();
        service.appendManual(PROJECT, ProjectFactService.SOURCE_FILE_UPLOAD, ref, USER, now,
                "旧标题", "旧正文", ProjectFactService.VISIBILITY_PROJECT);
        ProjectFact before = service.find(ProjectFactService.SOURCE_FILE_UPLOAD, ref);

        assertThatThrownBy(() -> service.appendManual(PROJECT, ProjectFactService.SOURCE_FILE_UPLOAD,
                ref, USER, now.plusMinutes(1), "未知标题", "未知正文", "UNKNOWN"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("无法确认文件可见性");
        ProjectFact after = factMapper.selectById(before.getId());
        assertThat(after.getVisibility()).isEqualTo(ProjectFactService.VISIBILITY_PROJECT);
        assertThat(after.getTitle()).isEqualTo("旧标题");
        assertThat(after.getBody()).isEqualTo("旧正文");
    }

    @Test
    @DisplayName("真实落库：非原投递人明确收窄被拒且旧内容不变，同范围重传可更新")
    void foreignActorCannotNarrowButCanReuploadSameRange() {
        String ref = "file:11:" + "b".repeat(64);
        LocalDateTime now = LocalDateTime.now();
        service.appendManual(PROJECT, ProjectFactService.SOURCE_FILE_UPLOAD, ref, USER, now,
                "旧标题", "旧正文", ProjectFactService.VISIBILITY_PROJECT);
        ProjectFact before = service.find(ProjectFactService.SOURCE_FILE_UPLOAD, ref);

        assertThatThrownBy(() -> service.appendManual(PROJECT, ProjectFactService.SOURCE_FILE_UPLOAD,
                ref, 6L, now.plusMinutes(1), "新标题", "新正文",
                ProjectFactService.VISIBILITY_OWNER))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("不能把更窄");
        ProjectFact rejected = factMapper.selectById(before.getId());
        assertThat(rejected.getVisibility()).isEqualTo(ProjectFactService.VISIBILITY_PROJECT);
        assertThat(rejected.getTitle()).isEqualTo("旧标题");
        assertThat(rejected.getBody()).isEqualTo("旧正文");

        int updated = service.appendManual(PROJECT, ProjectFactService.SOURCE_FILE_UPLOAD, ref, 6L,
                now.plusMinutes(2), "同范围标题", "同范围正文",
                ProjectFactService.VISIBILITY_PROJECT);
        assertThat(updated).isEqualTo(1);
        ProjectFact sameRange = factMapper.selectById(before.getId());
        assertThat(sameRange.getVisibility()).isEqualTo(ProjectFactService.VISIBILITY_PROJECT);
        assertThat(sameRange.getBody()).isEqualTo("同范围正文");
    }

    @Test
    @DisplayName("真实落库：非原投递人请求更宽时维持原更窄范围，新内容仍按窄范围保存")
    void foreignActorWiderRequestKeepsNarrowVisibility() {
        String ref = "file:11:" + "c".repeat(64);
        LocalDateTime now = LocalDateTime.now();
        service.appendManual(PROJECT, ProjectFactService.SOURCE_FILE_UPLOAD, ref, USER, now,
                "内部标题", "内部正文", ProjectFactService.VISIBILITY_COMPANY);
        ProjectFact before = service.find(ProjectFactService.SOURCE_FILE_UPLOAD, ref);

        int updated = service.appendManual(PROJECT, ProjectFactService.SOURCE_FILE_UPLOAD, ref, 6L,
                now.plusMinutes(1), "更新标题", "更新正文", ProjectFactService.VISIBILITY_PROJECT);
        assertThat(updated).isEqualTo(1);
        ProjectFact after = factMapper.selectById(before.getId());
        assertThat(after.getVisibility()).isEqualTo(ProjectFactService.VISIBILITY_COMPANY);
        assertThat(after.getBody()).isEqualTo("更新正文");
    }
}

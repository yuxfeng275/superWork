package com.bu.management.service;

import static org.assertj.core.api.Assertions.assertThat;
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
}

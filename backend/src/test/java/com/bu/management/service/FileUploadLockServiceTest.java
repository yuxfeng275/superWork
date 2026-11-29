package com.bu.management.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.MybatisSqlSessionFactoryBuilder;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.bu.management.entity.Project;
import com.bu.management.mapper.ProjectMapper;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.session.SqlSessionFactory;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mybatis.spring.SqlSessionTemplate;
import org.mybatis.spring.transaction.SpringManagedTransactionFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;

/**
 * 真实 H2 + Spring 事务：两个线程共享项目行锁；后一个必须等前一个 commit 后才进入，
 * 并确实看到前一个事务已提交的字段。
 */
class FileUploadLockServiceTest {

    private static final Long PROJECT_ID = 11L;

    private JdbcDataSource dataSource;
    private Connection keeper;
    private SqlSessionTemplate sqlSessionTemplate;
    private FileUploadLockService lockService;
    private ProjectMapper projectMapper;

    @BeforeAll
    static void initTableInfo() {
        TableInfoHelper.initTableInfo(
                new MapperBuilderAssistant(new MybatisConfiguration(), ""), Project.class);
    }

    @BeforeEach
    void setUp() throws SQLException {
        String database = "file_upload_lock_" + UUID.randomUUID().toString().replace("-", "");
        dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:" + database
                + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;LOCK_TIMEOUT=30000;NON_KEYWORDS=USER");
        dataSource.setUser("sa");
        dataSource.setPassword("");
        keeper = dataSource.getConnection();
        JdbcTemplate jdbcTemplate = new JdbcTemplate(dataSource);
        jdbcTemplate.execute("""
                CREATE TABLE project (
                    id BIGINT AUTO_INCREMENT PRIMARY KEY,
                    business_line_id BIGINT,
                    parent_id BIGINT,
                    level INT,
                    name VARCHAR(100),
                    full_path VARCHAR(500),
                    code VARCHAR(50),
                    manager_id BIGINT,
                    status INT,
                    created_at TIMESTAMP,
                    updated_at TIMESTAMP
                )
                """);
        jdbcTemplate.update("INSERT INTO project (id, name) VALUES (?, ?)", PROJECT_ID, "original");

        MybatisConfiguration configuration = new MybatisConfiguration();
        configuration.setMapUnderscoreToCamelCase(true);
        configuration.setEnvironment(new Environment(
                "file-upload-lock-test", new SpringManagedTransactionFactory(), dataSource));
        configuration.addMapper(ProjectMapper.class);
        SqlSessionFactory factory = new MybatisSqlSessionFactoryBuilder().build(configuration);
        sqlSessionTemplate = new SqlSessionTemplate(factory);
        projectMapper = sqlSessionTemplate.getMapper(ProjectMapper.class);
        lockService = new FileUploadLockService(projectMapper,
                new DataSourceTransactionManager(dataSource));
    }

    @AfterEach
    void tearDown() throws SQLException {
        if (keeper != null) {
            keeper.close();
        }
    }

    @Test
    @DisplayName("项目行锁：第二个上传事务在前一个 commit 前不能进入临界区")
    void secondUploadWaitsForFirstCommit() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch firstEntered = new CountDownLatch(1);
        CountDownLatch releaseFirst = new CountDownLatch(1);
        AtomicInteger active = new AtomicInteger();
        AtomicInteger maxActive = new AtomicInteger();
        try {
            Future<?> first = pool.submit(() -> lockService.runLocked(PROJECT_ID, () -> {
                int now = active.incrementAndGet();
                maxActive.accumulateAndGet(now, Math::max);
                Project patch = new Project();
                patch.setId(PROJECT_ID);
                patch.setName("first-committed");
                projectMapper.updateById(patch);
                firstEntered.countDown();
                await(releaseFirst);
                active.decrementAndGet();
                return null;
            }));
            assertThat(firstEntered.await(5, TimeUnit.SECONDS)).isTrue();

            Future<?> second = pool.submit(() -> lockService.runLocked(PROJECT_ID, () -> {
                int now = active.incrementAndGet();
                maxActive.accumulateAndGet(now, Math::max);
                Project seen = projectMapper.selectById(PROJECT_ID);
                assertThat(seen.getName()).isEqualTo("first-committed");
                active.decrementAndGet();
                return null;
            }));
            Thread.sleep(200);
            assertThat(active.get()).isEqualTo(1);
            assertThat(second.isDone()).isFalse();

            releaseFirst.countDown();
            first.get(5, TimeUnit.SECONDS);
            second.get(5, TimeUnit.SECONDS);
            assertThat(maxActive.get()).isEqualTo(1);
        } finally {
            releaseFirst.countDown();
            pool.shutdownNow();
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(5, TimeUnit.SECONDS)) {
                throw new IllegalStateException("等待释放超时");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }
}

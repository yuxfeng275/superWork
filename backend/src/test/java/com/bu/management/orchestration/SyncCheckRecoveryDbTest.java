package com.bu.management.orchestration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.bu.management.entity.AiRun;
import com.bu.management.entity.ProjectFact;
import com.bu.management.service.ProjectFactAccessGuard;
import com.bu.management.service.ProjectFactService;
import com.bu.management.service.WorklogComplianceService;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

/** 真实 ai_run 状态：同步瞬时失败回 PENDING，同键下一次实查复用同一 run。 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:sync_check_recovery;MODE=MySQL;DB_CLOSE_DELAY=-1;"
                + "DATABASE_TO_LOWER=TRUE;LOCK_TIMEOUT=30000;NON_KEYWORDS=USER"
})
@ActiveProfiles("test")
class SyncCheckRecoveryDbTest {

    private static final Long USER = 7L;
    private static final Long PROJECT = 11L;
    private static final LocalDate BIZ_DATE = LocalDate.of(2026, 12, 4);

    @Autowired private AiRunService runService;
    @Autowired private JdbcTemplate jdbcTemplate;

    private ProjectFactService factService;
    private ProjectFactAccessGuard accessGuard;
    private WorklogComplianceService worklog;
    private SyncCheckService service;

    @BeforeEach
    void setUp() {
        jdbcTemplate.execute("DROP TABLE IF EXISTS ai_run");
        jdbcTemplate.execute("""
                CREATE TABLE ai_run (
                    id BIGINT AUTO_INCREMENT PRIMARY KEY,
                    run_no VARCHAR(32) NOT NULL,
                    kind VARCHAR(24) NOT NULL,
                    sop_code VARCHAR(64) NOT NULL,
                    sop_version INT NOT NULL,
                    project_id BIGINT NULL,
                    owner_user_id BIGINT NOT NULL,
                    biz_date DATE NOT NULL,
                    trigger_source VARCHAR(24) NOT NULL,
                    status VARCHAR(16) NOT NULL,
                    epoch INT NOT NULL DEFAULT 0,
                    lease_owner VARCHAR(64) NULL,
                    lease_expires_at TIMESTAMP NULL,
                    attempt INT NOT NULL DEFAULT 0,
                    summary VARCHAR(1000) NULL,
                    started_at TIMESTAMP NULL,
                    finished_at TIMESTAMP NULL,
                    created_at TIMESTAMP NOT NULL,
                    updated_at TIMESTAMP NOT NULL,
                    CONSTRAINT uk_run_biz UNIQUE (kind, sop_code, project_id, owner_user_id, biz_date)
                )
                """);
        factService = mock(ProjectFactService.class);
        accessGuard = mock(ProjectFactAccessGuard.class);
        worklog = mock(WorklogComplianceService.class);
        Clock clock = Clock.fixed(Instant.parse("2026-12-04T10:30:00Z"),
                ZoneId.of("Asia/Shanghai"));
        service = new SyncCheckService(runService, factService, accessGuard,
                worklog, clock, new ObjectMapper());
        when(worklog.isWorkday(BIZ_DATE)).thenReturn(true);
        when(accessGuard.canRead(USER, PROJECT)).thenReturn(true);
        when(factService.ingestProjectWindow(eq(PROJECT), any(), any())).thenReturn(1);
        when(factService.queryForNightUsable(any(), any(), any(), any(), anyInt()))
                .thenReturn(List.of(fact()));
    }

    @AfterEach
    void tearDown() {
        jdbcTemplate.execute("DROP TABLE IF EXISTS ai_run");
    }

    @Test
    @DisplayName("瞬时失败回 PENDING；同键下一次真实 claim 同一个 run 并成功")
    void transientFailureCanBeRetriedOnSameRun() {
        when(factService.ingestProjectWindow(eq(PROJECT), any(), any()))
                .thenThrow(new IllegalStateException("synthetic ingest down"))
                .thenReturn(1);

        assertThatThrownBy(() -> service.run(USER, PROJECT, BIZ_DATE))
                .isInstanceOf(SyncCheckService.RetryableException.class)
                .hasMessageContaining("可稍后重试");

        Long runId = jdbcTemplate.queryForObject("SELECT id FROM ai_run", Long.class);
        assertThat(jdbcTemplate.queryForObject("SELECT status FROM ai_run WHERE id=?",
                String.class, runId)).isEqualTo("PENDING");
        assertThat(jdbcTemplate.queryForObject("SELECT epoch FROM ai_run WHERE id=?",
                Integer.class, runId)).isEqualTo(1);
        assertThat(jdbcTemplate.queryForObject("SELECT lease_owner FROM ai_run WHERE id=?",
                String.class, runId)).isNull();

        AiRun retried = service.run(USER, PROJECT, BIZ_DATE);

        assertThat(retried.getId()).isEqualTo(runId);
        assertThat(retried.getStatus()).isEqualTo(RunStatus.SUCCEEDED.name());
        assertThat(jdbcTemplate.queryForObject("SELECT COUNT(*) FROM ai_run", Long.class)).isEqualTo(1);
        assertThat(jdbcTemplate.queryForObject("SELECT epoch FROM ai_run WHERE id=?",
                Integer.class, runId)).isEqualTo(2);
        assertThat(jdbcTemplate.queryForObject("SELECT summary FROM ai_run WHERE id=?",
                String.class, runId)).contains("\"state\":\"READY\"");
        verify(factService, times(2)).ingestProjectWindow(eq(PROJECT), any(), any());
    }

    @Test
    @DisplayName("领取后权限查询抛异常：真实行回 PENDING；恢复后同键复用原 run 成功")
    void postClaimPermissionFailureCanRetrySameRun() {
        when(accessGuard.canRead(USER, PROJECT))
                .thenReturn(true)
                .thenThrow(new IllegalStateException("synthetic permission db down"))
                .thenReturn(true);

        assertThatThrownBy(() -> service.run(USER, PROJECT, BIZ_DATE))
                .isInstanceOf(SyncCheckService.RetryableException.class)
                .hasMessageContaining("可稍后重试");

        Long runId = jdbcTemplate.queryForObject("SELECT id FROM ai_run", Long.class);
        assertThat(jdbcTemplate.queryForObject("SELECT status FROM ai_run WHERE id=?",
                String.class, runId)).isEqualTo("PENDING");
        assertThat(jdbcTemplate.queryForObject("SELECT lease_owner FROM ai_run WHERE id=?",
                String.class, runId)).isNull();
        verify(factService, org.mockito.Mockito.never())
                .ingestProjectWindow(any(), any(), any());

        AiRun retried = service.run(USER, PROJECT, BIZ_DATE);

        assertThat(retried.getId()).isEqualTo(runId);
        assertThat(retried.getStatus()).isEqualTo(RunStatus.SUCCEEDED.name());
        assertThat(jdbcTemplate.queryForObject("SELECT COUNT(*) FROM ai_run", Long.class)).isEqualTo(1);
    }

    @Test
    @DisplayName("晚来的同键在首个已完成后收到既有成功结果，不重复汇入")
    void lateSameKeyReturnsCompletedResult() {
        AiRun first = service.run(USER, PROJECT, BIZ_DATE);
        assertThat(first.getStatus()).isEqualTo(RunStatus.SUCCEEDED.name());

        AiRun late = service.run(USER, PROJECT, BIZ_DATE);

        assertThat(late.getId()).isEqualTo(first.getId());
        assertThat(late.getStatus()).isEqualTo(RunStatus.SUCCEEDED.name());
        assertThat(jdbcTemplate.queryForObject("SELECT COUNT(*) FROM ai_run", Long.class)).isEqualTo(1);
        verify(factService, times(1)).ingestProjectWindow(eq(PROJECT), any(), any());
    }

    @Test
    @DisplayName("同键两线程同时命中：一条 run、获准汇入恰一次，另一个复用 RUNNING")
    void concurrentSameKeyIngestsOnlyOnce() throws Exception {
        AtomicInteger ingests = new AtomicInteger();
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        when(factService.ingestProjectWindow(eq(PROJECT), any(), any())).thenAnswer(invocation -> {
            ingests.incrementAndGet();
            entered.countDown();
            release.await(5, TimeUnit.SECONDS);
            return 1;
        });

        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch start = new CountDownLatch(1);
        try {
            Future<AiRun> first = pool.submit(() -> {
                start.await();
                return service.run(USER, PROJECT, BIZ_DATE);
            });
            Future<AiRun> second = pool.submit(() -> {
                start.await();
                return service.run(USER, PROJECT, BIZ_DATE);
            });
            start.countDown();
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            Thread.sleep(100);
            release.countDown();

            AiRun a = first.get(10, TimeUnit.SECONDS);
            AiRun b = second.get(10, TimeUnit.SECONDS);
            assertThat(ingests).hasValue(1);
            assertThat(jdbcTemplate.queryForObject("SELECT COUNT(*) FROM ai_run", Long.class))
                    .isEqualTo(1);
            assertThat(List.of(a.getStatus(), b.getStatus()))
                    .contains("SUCCEEDED", "RUNNING");
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
    }

    private ProjectFact fact() {
        ProjectFact fact = new ProjectFact();
        fact.setId(5L);
        fact.setProjectId(PROJECT);
        fact.setVisibility(ProjectFactService.VISIBILITY_PROJECT);
        return fact;
    }
}

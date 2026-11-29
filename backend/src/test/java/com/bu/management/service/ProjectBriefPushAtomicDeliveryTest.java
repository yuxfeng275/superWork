package com.bu.management.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.bu.management.entity.AiBrief;
import com.bu.management.integration.BarkClient;
import com.bu.management.integration.WeComClient;
import com.bu.management.mapper.AiBriefMapper;
import com.bu.management.mapper.EmailWeComMappingMapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.LocalDate;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.PlatformTransactionManager;

/** 真实 H2 行锁：按日推送与顺延重叠时同一行只送一次；通道失败不标送达可重试。 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:brief_push_atomic;MODE=MySQL;DB_CLOSE_DELAY=-1;"
                + "DATABASE_TO_LOWER=TRUE;LOCK_TIMEOUT=30000;NON_KEYWORDS=USER"
})
@ActiveProfiles("test")
class ProjectBriefPushAtomicDeliveryTest {

    private static final long USER = 7L;
    private static final long PROJECT = 11L;
    private static final LocalDate DATE = LocalDate.of(2026, 12, 7);
    private static final String CONTENT = "{\"items\":[{\"title\":\"周一夜报\"}]}";

    @Autowired private AiBriefMapper briefMapper;
    @Autowired private ProjectBriefService briefService;
    @Autowired private PlatformTransactionManager transactionManager;
    @Autowired private JdbcTemplate jdbcTemplate;

    private ProjectBriefPushService pushService;
    private BarkClient barkClient;
    private AtomicInteger sends;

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
        EmailWeComMappingMapper mappingMapper = mock(EmailWeComMappingMapper.class);
        WeComClient weComClient = mock(WeComClient.class);
        EmailIntegrationConfigService emailConfig = mock(EmailIntegrationConfigService.class);
        barkClient = mock(BarkClient.class);
        when(mappingMapper.selectOne(any())).thenReturn(null);
        when(barkClient.isConfigured()).thenReturn(true);
        sends = new AtomicInteger();
        pushService = new ProjectBriefPushService(briefMapper, mappingMapper, briefService,
                weComClient, barkClient, emailConfig, new ObjectMapper(), transactionManager);
    }

    @AfterEach
    void tearDown() {
        jdbcTemplate.execute("DROP TABLE IF EXISTS ai_brief");
    }

    @Test
    @DisplayName("按日推送与顺延重叠：真实行锁下外部通道只收到一次")
    void overlappingPushAndCarryoverSendOnlyOnce() throws Exception {
        AiBrief brief = createBrief(DATE, CONTENT);
        String hash = ProjectBriefService.contentSha256(CONTENT);
        when(barkClient.push(anyString(), anyString(), any())).thenAnswer(invocation -> {
            sends.incrementAndGet();
            Thread.sleep(150);
            return true;
        });

        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch start = new CountDownLatch(1);
        try {
            Future<Integer> daily = pool.submit(() -> {
                start.await();
                return pushService.pushDate(DATE);
            });
            Future<Boolean> carry = pool.submit(() -> {
                start.await();
                return pushService.pushOne(brief, hash);
            });
            start.countDown();
            int dailySent = daily.get(10, TimeUnit.SECONDS);
            boolean carrySent = carry.get(10, TimeUnit.SECONDS);
            assertThat(dailySent + (carrySent ? 1 : 0)).isEqualTo(1);
        } finally {
            pool.shutdownNow();
        }

        assertThat(sends).hasValue(1);
        assertThat(deliveredAt(brief.getId())).isNotNull();
    }

    @Test
    @DisplayName("最终发送前同一 ID 正文指纹不符：不调用通道；改回后才发送")
    void contentFingerprintMismatchAtFinalLockIsRejected() throws Exception {
        AiBrief brief = createBrief(DATE, CONTENT);
        String hash = ProjectBriefService.contentSha256(CONTENT);
        when(barkClient.push(anyString(), anyString(), any())).thenAnswer(invocation -> {
            sends.incrementAndGet();
            return true;
        });
        briefService.save(USER, PROJECT, DATE, "{\"items\":[{\"title\":\"手写替换\"}]}", "day-1");

        assertThat(pushService.pushOne(brief, hash)).isFalse();
        assertThat(sends).hasValue(0);
        assertThat(deliveredAt(brief.getId())).isNull();

        briefService.save(USER, PROJECT, DATE, CONTENT, "night-1");
        assertThat(jdbcTemplate.queryForObject(
                "SELECT content FROM ai_brief WHERE id = ?", String.class, brief.getId()))
                .isEqualTo(CONTENT);
        assertThat(pushService.pushOne(brief, hash)).isTrue();
        assertThat(sends).hasValue(1);
        assertThat(deliveredAt(brief.getId())).isNotNull();
    }

    @Test
    @DisplayName("通道失败不标送达，下一次可重试成功")
    void failedChannelDoesNotMarkDelivered() throws Exception {
        AiBrief brief = createBrief(DATE, CONTENT);
        String hash = ProjectBriefService.contentSha256(CONTENT);
        AtomicBoolean first = new AtomicBoolean(true);
        when(barkClient.push(anyString(), anyString(), any())).thenAnswer(invocation -> {
            sends.incrementAndGet();
            return !first.getAndSet(false);
        });

        assertThat(pushService.pushOne(brief, hash)).isFalse();
        assertThat(deliveredAt(brief.getId())).isNull();

        assertThat(pushService.pushOne(brief, hash)).isTrue();
        assertThat(deliveredAt(brief.getId())).isNotNull();
        assertThat(sends).hasValue(2);
    }

    private AiBrief createBrief(LocalDate date, String content) {
        Long id = briefService.saveForNight(USER, PROJECT, date, content, "night-1");
        AiBrief brief = new AiBrief();
        brief.setId(id);
        brief.setUserId(USER);
        brief.setProjectId(PROJECT);
        brief.setBriefDate(date);
        brief.setContent(content);
        return brief;
    }

    private Object deliveredAt(Long id) {
        return jdbcTemplate.queryForObject("SELECT delivered_at FROM ai_brief WHERE id = ?",
                Object.class, id);
    }
}

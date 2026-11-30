package com.bu.management.orchestration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.bu.management.config.ProjectContextProperties;
import com.bu.management.entity.AiRun;
import com.bu.management.mapper.AiRunMapper;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

/** 恢复调度：tick 非阻塞派发、单进程不重入、连续异常时轮转候选。 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class NightRunRecoveryServiceTest {

    private static final Long OWNER = 7L;
    private static final Long PROJECT = 11L;

    @Mock private AiRunMapper runMapper;
    @Mock private AiRunService runService;
    @Mock private NightBatchService nightBatchService;
    @Mock private NightRunTargetValidator targetValidator;

    private NightRunRecoveryService service;

    @BeforeEach
    void setUp() {
        ProjectContextProperties properties = new ProjectContextProperties();
        properties.setNightRunTargets(PROJECT + ":" + OWNER);
        Clock clock = Clock.fixed(Instant.parse("2026-12-04T14:00:00Z"),
                ZoneId.of("Asia/Shanghai"));
        service = new NightRunRecoveryService(runMapper, runService, nightBatchService,
                targetValidator, new NightRunTargetPolicy(properties), clock);
        when(targetValidator.validate(any(), any(), any()))
                .thenReturn(new NightRunTargetValidator.TargetCheck(true, 200, "success"));
    }

    @Test
    @DisplayName("tick 只派发：恢复阻塞时 triggerAsync 仍立即返回，单进程不重入")
    void triggerAsyncDoesNotBlockScheduler() throws Exception {
        AiRun run = run(1L);
        when(runMapper.selectList(any())).thenReturn(List.of(run));
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        when(nightBatchService.recoverExpired(1L)).thenAnswer(invocation -> {
            entered.countDown();
            release.await(5, TimeUnit.SECONDS);
            return run;
        });

        long start = System.nanoTime();
        service.triggerAsync();
        service.triggerAsync();
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);

        assertThat(elapsedMs).isLessThan(500L);
        assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
        release.countDown();
        verify(nightBatchService, org.mockito.Mockito.timeout(2000)).recoverExpired(1L);
    }

    @Test
    @DisplayName("连续整窗异常后游标前进：后续合规 run 不会被前 20 条永久饿死")
    void continuousFailuresAdvanceCandidateWindow() {
        List<AiRun> firstWindow = new ArrayList<>();
        for (long i = 1; i <= 20; i++) {
            firstWindow.add(run(i));
        }
        AiRun later = run(99L);
        when(runMapper.selectList(any())).thenReturn(firstWindow, List.of(later));
        AtomicInteger calls = new AtomicInteger();
        doAnswer(invocation -> {
            if (calls.incrementAndGet() <= 20) {
                throw new IllegalStateException("synthetic recovery failure");
            }
            return later;
        }).when(nightBatchService).recoverExpired(anyLong());

        service.recoverExpired();
        service.recoverExpired();

        verify(nightBatchService).recoverExpired(99L);
    }

    private AiRun run(Long id) {
        AiRun run = new AiRun();
        run.setId(id);
        run.setKind("NIGHT_BATCH");
        run.setStatus(RunStatus.RUNNING.name());
        run.setProjectId(PROJECT);
        run.setOwnerUserId(OWNER);
        run.setBizDate(LocalDate.of(2026, 12, 4));
        run.setTriggerSource("AUTOLOOP");
        run.setEpoch(1);
        return run;
    }
}

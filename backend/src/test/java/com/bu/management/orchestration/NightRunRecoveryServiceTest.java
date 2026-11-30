package com.bu.management.orchestration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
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
        properties.setToken("synthetic-token");
        properties.setNightRunTargets(PROJECT + ":" + OWNER);
        Clock clock = Clock.fixed(Instant.parse("2026-12-04T14:00:00Z"),
                ZoneId.of("Asia/Shanghai"));
        service = recoveryWith(properties);
        when(targetValidator.validate(any(), any(), any()))
                .thenReturn(new NightRunTargetValidator.TargetCheck(true, 200, "success"));
        when(runMapper.selectApprovedWaitingRuns(anyInt(), anyInt())).thenReturn(List.of());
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
    @DisplayName("WAITING_HUMAN 仅有 APPROVED gate 时走审批续跑，不新建 run/不重放")
    void approvedWaitingUsesApprovalContinuation() {
        AiRun waiting = run(8L);
        waiting.setStatus(RunStatus.WAITING_HUMAN.name());
        when(runMapper.selectList(any())).thenReturn(List.of());
        when(runMapper.selectApprovedWaitingRuns(anyInt(), anyInt())).thenReturn(List.of(waiting));
        when(nightBatchService.resumeApprovedGate(8L)).thenReturn(run(RunStatus.PARTIAL, 8L));

        service.recoverExpired();

        verify(nightBatchService).resumeApprovedGate(8L);
        verify(nightBatchService, org.mockito.Mockito.never()).recoverExpired(8L);
    }

    @Test
    @DisplayName("已批准等待窗口坏数据/拒绝占满 20：游标前进，后续合法 run 不被饿死")
    void badApprovedWindowAdvancesCursor() {
        List<AiRun> firstWindow = new ArrayList<>();
        for (long i = 1; i <= 20; i++) {
            AiRun bad = run(i);
            bad.setStatus(RunStatus.WAITING_HUMAN.name());
            firstWindow.add(bad);
        }
        AiRun later = run(99L);
        later.setStatus(RunStatus.WAITING_HUMAN.name());
        when(runMapper.selectList(any())).thenReturn(List.of());
        when(runMapper.selectApprovedWaitingRuns(20, 0)).thenReturn(firstWindow);
        when(runMapper.selectApprovedWaitingRuns(20, 20)).thenReturn(List.of(later));
        when(nightBatchService.resumeApprovedGate(anyLong())).thenAnswer(invocation -> {
            long id = invocation.getArgument(0);
            return id == 99L ? run(RunStatus.PARTIAL, id) : run(RunStatus.WAITING_HUMAN, id);
        });

        service.recoverExpired();
        service.recoverExpired();

        verify(nightBatchService).resumeApprovedGate(99L);
    }

    @Test
    @DisplayName("定时令牌未配置/空白：恢复 fail closed，不读事实不派模型")
    void blankScheduledTokenFailsClosed() {
        ProjectContextProperties blank = new ProjectContextProperties();
        blank.setNightRunTargets(PROJECT + ":" + OWNER);
        NightRunRecoveryService strict = recoveryWith(blank);
        when(runMapper.selectList(any())).thenReturn(List.of(run(1L)));
        when(runService.failExpiredRecovery(1L, "恢复拒绝：定时入口令牌未配置"))
                .thenReturn(true);

        strict.recoverExpired();

        verify(runService).failExpiredRecovery(1L, "恢复拒绝：定时入口令牌未配置");
        verifyNoInteractions(nightBatchService);
    }

    @Test
    @DisplayName("AUTOLOOP 大小写/空白变体仍走定时授权，不降级成手工 API")
    void sourceVariantCannotBypassScheduledAuthorization() {
        ProjectContextProperties blank = new ProjectContextProperties();
        blank.setNightRunTargets(PROJECT + ":" + OWNER);
        NightRunRecoveryService strict = recoveryWith(blank);
        AiRun variant = run(2L);
        variant.setTriggerSource("  autoloop  ");
        when(runMapper.selectList(any())).thenReturn(List.of(variant));
        when(runService.failExpiredRecovery(2L, "恢复拒绝：定时入口令牌未配置"))
                .thenReturn(true);

        strict.recoverExpired();

        verify(runService).failExpiredRecovery(2L, "恢复拒绝：定时入口令牌未配置");
        verifyNoInteractions(nightBatchService);
    }

    @Test
    @DisplayName("定时授权组合格式非法：恢复 fail closed，不进入模型")
    void malformedTargetConfigurationFailsClosed() {
        ProjectContextProperties malformed = new ProjectContextProperties();
        malformed.setToken("synthetic-token");
        malformed.setNightRunTargets("project:not-a-user");
        NightRunRecoveryService strict = recoveryWith(malformed);
        when(runMapper.selectList(any())).thenReturn(List.of(run(5L)));
        when(runService.failExpiredRecovery(5L, "恢复拒绝：定时授权组合配置非法"))
                .thenReturn(true);

        strict.recoverExpired();

        verify(runService).failExpiredRecovery(5L, "恢复拒绝：定时授权组合配置非法");
        verifyNoInteractions(nightBatchService);
    }

    @Test
    @DisplayName("未知触发来源 fail closed；手工 API 才按成员授权走原路")
    void unknownSourceFailsClosedButManualApiUsesMemberPolicy() {
        ProjectContextProperties blank = new ProjectContextProperties();
        blank.setNightRunTargets(PROJECT + ":" + OWNER);
        NightRunRecoveryService strict = recoveryWith(blank);
        AiRun unknown = run(3L);
        unknown.setTriggerSource("AUTOLOOP-V2");
        when(runMapper.selectList(any())).thenReturn(List.of(unknown));
        when(runService.failExpiredRecovery(3L, "恢复拒绝：未知触发来源，无法证明授权"))
                .thenReturn(true);

        strict.recoverExpired();
        verify(runService).failExpiredRecovery(3L, "恢复拒绝：未知触发来源，无法证明授权");

        AiRun manual = run(4L);
        manual.setTriggerSource("API");
        when(runMapper.selectList(any())).thenReturn(List.of(manual));
        strict.recoverExpired();
        verify(nightBatchService).recoverExpired(4L);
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

    private NightRunRecoveryService recoveryWith(ProjectContextProperties properties) {
        return new NightRunRecoveryService(runMapper, runService, nightBatchService,
                new NightRunAuthorizationService(targetValidator,
                        new NightRunTargetPolicy(properties)), clock());
    }

    private Clock clock() {
        return Clock.fixed(Instant.parse("2026-12-04T14:00:00Z"), ZoneId.of("Asia/Shanghai"));
    }

    private AiRun run(RunStatus status, Long id) {
        AiRun run = run(id);
        run.setStatus(status.name());
        return run;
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

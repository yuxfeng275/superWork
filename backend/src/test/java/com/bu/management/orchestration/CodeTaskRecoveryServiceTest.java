package com.bu.management.orchestration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.AbstractWrapper;
import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.bu.management.entity.AiInvocation;
import com.bu.management.entity.AiRun;
import com.bu.management.entity.AiRunNode;
import com.bu.management.mapper.AiInvocationMapper;
import com.bu.management.mapper.AiRunMapper;
import com.bu.management.mapper.AiRunNodeMapper;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

/**
 * CODE_TASK 崩溃恢复单测：
 * 1) 存在 STARTED/UNKNOWN 的 pi_runner_dispatch / 历史 loopforge_dispatch 调用 -> code_exec=UNKNOWN, ai_run=PARTIAL；
 * 2) 无未决远端调用 -> RUNNING 节点标 FAILED(CRASH_RECOVERED), ai_run=FAILED 并释放租约；
 * 3) triggerAsync 非阻塞且单进程防重入；
 * 4) 连续整窗异常后游标前进，不饿死后续候选。
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class CodeTaskRecoveryServiceTest {

    @Mock private AiRunMapper runMapper;
    @Mock private AiRunNodeMapper nodeMapper;
    @Mock private AiInvocationMapper invocationMapper;

    private CodeTaskRecoveryService service;
    private Clock clock;

    @BeforeAll
    static void initTableInfo() {
        MapperBuilderAssistant assistant = new MapperBuilderAssistant(new MybatisConfiguration(), "");
        TableInfoHelper.initTableInfo(assistant, AiRun.class);
        TableInfoHelper.initTableInfo(assistant, AiRunNode.class);
        TableInfoHelper.initTableInfo(assistant, AiInvocation.class);
    }

    @BeforeEach
    void setUp() {
        clock = Clock.fixed(Instant.parse("2026-12-30T12:00:00Z"), ZoneId.of("Asia/Shanghai"));
        service = new CodeTaskRecoveryService(runMapper, nodeMapper, invocationMapper, clock);
        when(runMapper.update(any(), any())).thenReturn(1);
        when(nodeMapper.update(any(), any())).thenReturn(1);
    }

    @AfterEach
    void tearDown() {
        service.shutdown();
    }

    @Test
    @DisplayName("存在 STARTED/UNKNOWN 远端调用时收敛 code_exec=UNKNOWN 且 ai_run=PARTIAL，绝不重派")
    void expiredRunWithUnresolvedRemoteInvocationConvergesToPartialUnknown() {
        AiRun run = expiredRun(101L);
        when(runMapper.selectList(any())).thenReturn(List.of(run));
        when(invocationMapper.selectCount(any())).thenReturn(1L);

        service.recoverExpired();

        ArgumentCaptor<Wrapper<AiInvocation>> invWrapperCaptor = ArgumentCaptor.forClass(Wrapper.class);
        verify(invocationMapper).selectCount(invWrapperCaptor.capture());
        AbstractWrapper<?, ?, ?> invWrapper = (AbstractWrapper<?, ?, ?>) invWrapperCaptor.getValue();
        invWrapper.getSqlSegment();
        assertThat(invWrapper.getParamNameValuePairs().values())
                .contains(CodeTaskRunService.TOOL_PI_RUNNER_DISPATCH, CodeTaskRunService.TOOL_LOOPFORGE_DISPATCH);

        ArgumentCaptor<AiRunNode> nodeCaptor = ArgumentCaptor.forClass(AiRunNode.class);
        verify(nodeMapper).update(nodeCaptor.capture(), any(Wrapper.class));
        assertThat(nodeCaptor.getValue().getStatus()).isEqualTo(NodeStatus.UNKNOWN.name());
        assertThat(nodeCaptor.getValue().getErrorMessage())
                .contains("检测到租约过期且存在未决远端调用，请先核对远端状态");

        ArgumentCaptor<Wrapper<AiRun>> runWrapperCaptor = ArgumentCaptor.forClass(Wrapper.class);
        verify(runMapper).update(isNull(), runWrapperCaptor.capture());
        String sqlSet = runWrapperCaptor.getValue().getSqlSet();
        assertThat(sqlSet).contains("status").contains("lease_owner").contains("lease_expires_at");
    }

    @Test
    @DisplayName("无未决远端调用时将 RUNNING 节点标 FAILED(CRASH_RECOVERED)，run 标 FAILED 并释放租约")
    void expiredRunWithoutUnresolvedInvocationMarksCrashRecoveredFailed() {
        AiRun run = expiredRun(102L);
        when(runMapper.selectList(any())).thenReturn(List.of(run));
        when(invocationMapper.selectCount(any())).thenReturn(0L);

        service.recoverExpired();

        ArgumentCaptor<AiRunNode> nodeCaptor = ArgumentCaptor.forClass(AiRunNode.class);
        verify(nodeMapper).update(nodeCaptor.capture(), any(Wrapper.class));
        assertThat(nodeCaptor.getValue().getStatus()).isEqualTo(NodeStatus.FAILED.name());
        assertThat(nodeCaptor.getValue().getErrorCode()).isEqualTo("CRASH_RECOVERED");

        verify(runMapper).update(isNull(), any(Wrapper.class));
    }

    @Test
    @DisplayName("无过期候选时不执行任何更新")
    void emptyCandidatesDoesNothing() {
        when(runMapper.selectList(any())).thenReturn(List.of());

        service.recoverExpired();

        verify(nodeMapper, never()).update(any(), any());
        verify(runMapper, never()).update(any(), any());
    }

    @Test
    @DisplayName("triggerAsync 非阻塞且单进程防重入")
    void triggerAsyncNonBlockingAndPreventsReentry() throws Exception {
        AiRun run = expiredRun(201L);
        when(runMapper.selectList(any())).thenReturn(List.of(run));
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        doAnswer(inv -> {
            entered.countDown();
            release.await(5, TimeUnit.SECONDS);
            return 0L;
        }).when(invocationMapper).selectCount(any());

        long start = System.nanoTime();
        service.triggerAsync();
        service.triggerAsync();
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);

        assertThat(elapsedMs).isLessThan(500L);
        assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
        release.countDown();
        verify(invocationMapper, timeout(2000)).selectCount(any());
    }

    @Test
    @DisplayName("整窗 20 条连续异常时游标前进，下一轮不会饿死后续候选")
    void allFailuresAdvanceCursor() {
        List<AiRun> firstWindow = new ArrayList<>();
        for (long i = 1; i <= CodeTaskRecoveryService.BATCH_LIMIT; i++) {
            firstWindow.add(expiredRun(i));
        }
        AiRun later = expiredRun(999L);
        when(runMapper.selectList(any())).thenReturn(firstWindow, List.of(later));
        doAnswer(inv -> {
            throw new IllegalStateException("db blip");
        }).when(invocationMapper).selectCount(any());

        service.recoverExpired();
        doAnswer(inv -> 0L).when(invocationMapper).selectCount(any());
        service.recoverExpired();

        ArgumentCaptor<AiRunNode> nodeCaptor = ArgumentCaptor.forClass(AiRunNode.class);
        verify(nodeMapper).update(nodeCaptor.capture(), any(Wrapper.class));
        assertThat(nodeCaptor.getValue().getErrorCode()).isEqualTo("CRASH_RECOVERED");
    }

    private AiRun expiredRun(Long id) {
        AiRun run = new AiRun();
        run.setId(id);
        run.setKind(CodeTaskRunService.KIND_CODE_TASK);
        run.setStatus(RunStatus.RUNNING.name());
        run.setEpoch(1);
        run.setLeaseOwner("code-task");
        run.setLeaseExpiresAt(LocalDateTime.now(clock).minusMinutes(5));
        return run;
    }
}

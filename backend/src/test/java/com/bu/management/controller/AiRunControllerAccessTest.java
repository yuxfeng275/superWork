package com.bu.management.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.bu.management.config.ProjectContextProperties;
import com.bu.management.entity.AiRun;
import com.bu.management.entity.AiRunNode;
import com.bu.management.entity.User;
import com.bu.management.mapper.AiInvocationMapper;
import com.bu.management.mapper.UserMapper;
import com.bu.management.orchestration.NightBatchService;
import com.bu.management.orchestration.NightRunTargetPolicy;
import com.bu.management.orchestration.NightRunTargetValidator;
import com.bu.management.orchestration.SyncCheckService;
import com.bu.management.service.AiRunAccessService;
import com.bu.management.service.ProjectFactAccessGuard;
import com.bu.management.vo.Result;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

/** 详情必须先判定范围：无权时不取节点、不数调用，且与不存在返回同一结果。 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class AiRunControllerAccessTest {

    private static final long USER_ID = 5L;
    private static final long RUN_ID = 7L;

    @Mock private NightBatchService nightBatchService;
    @Mock private SyncCheckService syncCheckService;
    @Mock private AiRunAccessService runAccessService;
    @Mock private AiInvocationMapper invocationMapper;
    @Mock private ProjectContextProperties properties;
    @Mock private ProjectFactAccessGuard projectAccessGuard;
    @Mock private UserMapper userMapper;
    @Mock private NightRunTargetValidator targetValidator;
    @Mock private NightRunTargetPolicy targetPolicy;

    private AiRunController controller;

    @BeforeEach
    void setUp() {
        controller = new AiRunController(nightBatchService, syncCheckService, runAccessService,
                invocationMapper, properties, projectAccessGuard, userMapper, targetValidator,
                targetPolicy);
        User active = new User();
        active.setId(USER_ID);
        active.setStatus(1);
        when(userMapper.selectById(USER_ID)).thenReturn(active);
    }

    @Test
    @DisplayName("列表委托给统一范围查询，projectId/status 原样收窄")
    void listUsesScopedService() {
        AiRun run = new AiRun();
        when(runAccessService.listVisible(USER_ID, 11L, "FAILED", null, null)).thenReturn(List.of(run));

        Result<List<AiRun>> result = controller.list(USER_ID, 11L, "FAILED", null, null);

        assertThat(result.getCode()).isEqualTo(200);
        assertThat(result.getData()).containsExactly(run);
    }

    @Test
    @DisplayName("无权访问的详情与不存在同一 404，且不查询节点/调用数")
    void detailOutsideScopeDoesNotQueryChildren() {
        when(runAccessService.findVisible(USER_ID, RUN_ID)).thenReturn(null);

        Result<AiRunController.RunDetail> result = controller.detail(USER_ID, RUN_ID);

        assertThat(result.getCode()).isEqualTo(404);
        assertThat(result.getMessage()).isEqualTo("run 不存在");
        assertThat(result.getData()).isNull();
        verifyNoInteractions(nightBatchService, invocationMapper);
    }

    @Test
    @DisplayName("范围内的详情仍返回 run + 节点 + 未知调用数")
    void detailInsideScopeKeepsResponseShape() {
        AiRun run = new AiRun();
        run.setId(RUN_ID);
        AiRunNode node = new AiRunNode();
        node.setRunId(RUN_ID);
        when(runAccessService.findVisible(USER_ID, RUN_ID)).thenReturn(run);
        when(nightBatchService.nodes(RUN_ID)).thenReturn(List.of(node));
        when(invocationMapper.selectCount(any())).thenReturn(2L);

        Result<AiRunController.RunDetail> result = controller.detail(USER_ID, RUN_ID);

        assertThat(result.getCode()).isEqualTo(200);
        assertThat(result.getData().run()).isSameAs(run);
        assertThat(result.getData().nodes()).containsExactly(node);
        assertThat(result.getData().unknownInvocations()).isEqualTo(2L);
        verify(runAccessService).findVisible(USER_ID, RUN_ID);
        verify(invocationMapper).selectCount(any());
    }
}

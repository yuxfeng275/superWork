package com.bu.management.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.bu.management.config.AiAgentProperties;
import com.bu.management.config.JwtProperties;
import com.bu.management.config.ProjectContextProperties;
import com.bu.management.controller.AiAgentInternalController;
import com.bu.management.controller.OpportunityCoachController;
import com.bu.management.controller.OpportunityFollowUpController;
import com.bu.management.controller.OpportunityReplyInternalController;
import com.bu.management.controller.ProjectContextInternalController;
import com.bu.management.controller.QuotationController;
import com.bu.management.controller.WeComAibotInternalController;
import com.bu.management.controller.WeComChatController;
import com.bu.management.controller.WeComInboundController;
import com.bu.management.dto.QuotationDiscountDecisionRequest;
import com.bu.management.dto.QuotationStatusRequest;
import com.bu.management.entity.OpportunityCoach;
import com.bu.management.entity.OpportunityFollowupPrompt;
import com.bu.management.entity.QuotationDiscountRequest;
import com.bu.management.entity.User;
import com.bu.management.exception.ForbiddenOperationException;
import com.bu.management.mapper.OpportunityCoachMapper;
import com.bu.management.mapper.OpportunityFollowupPromptMapper;
import com.bu.management.mapper.OpportunityOwnerWecomMapper;
import com.bu.management.mapper.UserMapper;
import com.bu.management.service.AiAgentToolService;
import com.bu.management.service.AiFileService;
import com.bu.management.service.AutomationRunService;
import com.bu.management.service.ConnectorRegistryService;
import com.bu.management.service.OpportunityCoachService;
import com.bu.management.service.OpportunityFollowUpService;
import com.bu.management.service.ProjectBriefPushService;
import com.bu.management.service.ProjectBriefService;
import com.bu.management.service.ProjectFactIntakeService;
import com.bu.management.service.ProjectFactService;
import com.bu.management.service.QuotationDiscountService;
import com.bu.management.service.QuotationRepriceService;
import com.bu.management.service.QuotationService;
import com.bu.management.service.QuotationWorkflowService;
import com.bu.management.service.SysRoleService;
import com.bu.management.service.WeComChatService;
import com.bu.management.util.JwtUtil;
import com.bu.management.util.QuotationExportHandler;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.context.SecurityContextHolder;

/**
 * P0 安全底座守卫测试：
 * 1) refreshToken 禁止当作 accessToken 使用；
 * 2) 6 个 /internal/** 接口空令牌一律 fail-closed 返回 401；
 * 3) 报价状态流转/折扣审批忽略客户端伪造身份，商机确认校验 prompt 归属。
 */
class SecurityHardeningTest {

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    @Test
    @DisplayName("refreshToken 不能通过 JwtAuthenticationFilter 作为 API 访问令牌")
    void refreshTokenRejectedAsAccessToken() throws Exception {
        JwtProperties props = new JwtProperties();
        props.setSecret("0123456789abcdef0123456789abcdef0123456789abcdef");
        props.setExpiration(3600_000L);
        props.setRefreshExpiration(86400_000L);
        JwtUtil jwtUtil = new JwtUtil(props);

        String refreshToken = jwtUtil.generateRefreshToken(10L, "alice");
        String accessToken = jwtUtil.generateToken(10L, "alice", "DIRECTOR");

        assertThat(jwtUtil.validateToken(refreshToken)).isTrue();
        assertThat(jwtUtil.validateAccessToken(refreshToken)).isFalse();
        assertThat(jwtUtil.validateAccessToken(accessToken)).isTrue();

        JwtAuthenticationFilter filter = new JwtAuthenticationFilter(jwtUtil);

        MockHttpServletRequest refreshReq = new MockHttpServletRequest("GET", "/api/projects");
        refreshReq.addHeader("Authorization", "Bearer " + refreshToken);
        filter.doFilter(refreshReq, new MockHttpServletResponse(), new MockFilterChain());
        assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();
        assertThat(refreshReq.getAttribute("userId")).isNull();

        MockHttpServletRequest accessReq = new MockHttpServletRequest("GET", "/api/projects");
        accessReq.addHeader("Authorization", "Bearer " + accessToken);
        filter.doFilter(accessReq, new MockHttpServletResponse(), new MockFilterChain());
        assertThat(SecurityContextHolder.getContext().getAuthentication()).isNotNull();
        assertThat(accessReq.getAttribute("userId")).isEqualTo(10L);
    }

    @Test
    @DisplayName("6 个内部接口在服务端令牌未配置时全部 fail-closed 返回 401")
    void allInternalControllersFailClosedWhenTokenEmpty() {
        ProjectContextProperties emptyCtx = new ProjectContextProperties();
        emptyCtx.setToken("");
        AiAgentProperties emptyAi = new AiAgentProperties();
        emptyAi.setToken("");
        MockHttpServletRequest req = new MockHttpServletRequest();

        assertThat(SidecarTokenGuard.verify(req, "")).isFalse();
        assertThat(SidecarTokenGuard.verify(req, null)).isFalse();

        WeComAibotInternalController aibot = new WeComAibotInternalController(
                mock(ConnectorRegistryService.class), emptyCtx);
        assertThat(aibot.credentials(req).getStatusCode().value()).isEqualTo(401);

        ProjectContextInternalController projCtx = new ProjectContextInternalController(
                mock(ProjectFactService.class), mock(ProjectFactIntakeService.class),
                mock(ProjectBriefService.class), mock(ProjectBriefPushService.class),
                mock(AutomationRunService.class), emptyCtx, mock(AiFileService.class));
        assertThat(projCtx.facts(1L, null, null, 10, req).getStatusCode().value()).isEqualTo(401);

        AiAgentInternalController aiAgent = new AiAgentInternalController(
                mock(AiAgentToolService.class), emptyAi, new ObjectMapper());
        assertThat(aiAgent.execute(new ObjectMapper().createObjectNode(), req).getStatusCode().value())
                .isEqualTo(401);

        WeComChatController weComChat = new WeComChatController(mock(WeComChatService.class), emptyCtx);
        assertThat(weComChat.chat(new WeComChatController.ChatRequest("u1", "hi"), req)
                .getStatusCode().value()).isEqualTo(401);

        OpportunityReplyInternalController oppReply = new OpportunityReplyInternalController(
                mock(OpportunityFollowUpService.class), emptyCtx);
        assertThat(oppReply.reply(new OpportunityReplyInternalController.OpportunityReplyRequest(
                "u1", 1L, "跟进", "m1", "c1", "WECOM", false, null), req)
                .getStatusCode().value()).isEqualTo(401);

        WeComInboundController weComInbound = new WeComInboundController(
                mock(ProjectFactService.class), mock(UserMapper.class), emptyCtx);
        assertThat(weComInbound.hook(1L, new WeComInboundController.WeComHookRequest(
                "张三", "zhangsan", "群", "2026-11-06 10:00", "内容", "PROJECT", false), req)
                .getStatusCode().value()).isEqualTo(401);
    }

    @Test
    @DisplayName("报价状态流转与折扣审批忽略客户端伪造身份，使用服务端查库真实姓名")
    void quotationStatusAndDiscountIgnoreClientSpoofedActor() {
        QuotationWorkflowService workflowService = mock(QuotationWorkflowService.class);
        QuotationDiscountService discountService = mock(QuotationDiscountService.class);
        UserMapper userMapper = mock(UserMapper.class);
        SysRoleService sysRoleService = mock(SysRoleService.class);

        User currentUser = new User();
        currentUser.setId(88L);
        currentUser.setUsername("zhangsan");
        currentUser.setRealName("张三");
        when(userMapper.selectById(88L)).thenReturn(currentUser);
        when(discountService.decide(eq(9L), any(), eq("张三"))).thenReturn(new QuotationDiscountRequest());

        QuotationController controller = new QuotationController(
                mock(QuotationService.class), workflowService, discountService,
                mock(QuotationRepriceService.class), mock(QuotationExportHandler.class),
                userMapper, sysRoleService);

        QuotationStatusRequest statusReq = new QuotationStatusRequest();
        statusReq.setStatus("INTERNAL_REVIEW");
        statusReq.setOperator("伪造管理员");
        statusReq.setComment("提审");
        controller.updateStatus(1L, statusReq, 88L);
        verify(workflowService).transition(1L, "INTERNAL_REVIEW", "张三", "提审");

        // 仅持有 quotation:edit 的用户不能直接将报价单状态改为 APPROVED
        when(sysRoleService.getPermissionCodesByUserId(88L)).thenReturn(List.of("quotation:edit"));
        QuotationStatusRequest approveReq = new QuotationStatusRequest();
        approveReq.setStatus("APPROVED");
        assertThatThrownBy(() -> controller.updateStatus(1L, approveReq, 88L))
                .isInstanceOf(ForbiddenOperationException.class)
                .hasMessageContaining("quotation:approve");

        // 持有 quotation:approve 权限时允许审批通过
        when(sysRoleService.getPermissionCodesByUserId(88L)).thenReturn(List.of("quotation:approve"));
        controller.updateStatus(1L, approveReq, 88L);
        verify(workflowService).transition(1L, "APPROVED", "张三", null);

        QuotationDiscountDecisionRequest discountReq = new QuotationDiscountDecisionRequest();
        discountReq.setStatus("APPROVED");
        discountReq.setApprover("伪造老板");
        discountReq.setComment("同意");
        controller.decideDiscount(9L, discountReq, 88L);
        verify(discountService).decide(9L, discountReq, "张三");
    }

    @Test
    @DisplayName("商机教练采纳校验 coach 归属当前商机")
    void opportunityCoachAdoptValidatesOwnership() {
        OpportunityCoachMapper coachMapper = mock(OpportunityCoachMapper.class);
        OpportunityCoach coach = new OpportunityCoach();
        coach.setId(30L);
        coach.setOpportunityId(999L);
        when(coachMapper.selectById(30L)).thenReturn(coach);

        OpportunityCoachService coachService = new OpportunityCoachService(
                coachMapper, null, null, null, null, null, null,
                null, null, null, null, null, null, null);

        assertThatThrownBy(() -> coachService.adopt(123L, 30L, 0, 7L))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("不属于当前商机");

        OpportunityCoachService mockCoachService = mock(OpportunityCoachService.class);
        OpportunityFollowUpService mockFollowUpService = mock(OpportunityFollowUpService.class);
        OpportunityCoachController controller = new OpportunityCoachController(
                mockCoachService, mockFollowUpService, null);
        controller.adopt(123L, 30L, new OpportunityCoachController.AdoptRequest(0), 7L);
        verify(mockFollowUpService).get(123L);
        verify(mockCoachService).adopt(123L, 30L, 0, 7L);
    }

    @Test
    @DisplayName("商机问句确认使用服务端 userId 且校验 prompt 归属当前商机")
    void opportunityConfirmValidatesPromptOwnership() {
        OpportunityFollowupPromptMapper promptMapper = mock(OpportunityFollowupPromptMapper.class);
        OpportunityFollowupPrompt prompt = new OpportunityFollowupPrompt();
        prompt.setId(50L);
        prompt.setOpportunityId(999L);
        when(promptMapper.selectById(50L)).thenReturn(prompt);

        OpportunityFollowUpService service = new OpportunityFollowUpService(
                null, null, promptMapper, null, null, null, null, null, null, null);

        assertThatThrownBy(() -> service.confirmDraft(123L, 50L, 7L))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("不属于当前商机");

        OpportunityFollowUpService mockService = mock(OpportunityFollowUpService.class);
        OpportunityFollowUpController controller = new OpportunityFollowUpController(
                mockService, mock(SysRoleService.class), mock(OpportunityOwnerWecomMapper.class));
        controller.confirm(123L, 50L, 7L);
        verify(mockService).get(123L);
        verify(mockService).confirmDraft(123L, 50L, 7L);
    }
}

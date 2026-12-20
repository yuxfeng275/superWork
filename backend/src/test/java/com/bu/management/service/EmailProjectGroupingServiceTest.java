package com.bu.management.service;

import com.bu.management.entity.EmailMessage;
import com.bu.management.entity.Project;
import com.bu.management.integration.DeepSeekDigestClient;
import com.bu.management.mapper.EmailMessageMapper;
import com.bu.management.mapper.EmailSenderProjectRuleMapper;
import com.bu.management.mapper.ProjectMapper;
import com.bu.management.entity.EmailSenderProjectRule;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.Executor;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class EmailProjectGroupingServiceTest {
    @Test
    void acceptsOnlyRealProjectAboveConfidenceThreshold() {
        EmailMessageMapper messageMapper = mock(EmailMessageMapper.class);
        ProjectMapper projectMapper = mock(ProjectMapper.class);
        DeepSeekDigestClient client = mock(DeepSeekDigestClient.class);
        Project project = project(11L, "CRM项目");
        EmailMessage grouped = message(1L, 7L);
        EmailMessage lowConfidence = message(2L, 7L);
        EmailMessage inventedProject = message(3L, 7L);
        when(messageMapper.selectCount(any())).thenReturn(3L);
        when(messageMapper.selectList(any())).thenReturn(List.of(grouped, lowConfidence, inventedProject));
        when(projectMapper.selectList(any())).thenReturn(List.of(project));
        when(client.groupByProjects(any(), any(), org.mockito.ArgumentMatchers.eq(7L))).thenReturn(List.of(
                new EmailProjectAssignment(1L, 11L, 0.92, "标题包含CRM"),
                new EmailProjectAssignment(2L, 11L, 0.40, "相关性不足"),
                new EmailProjectAssignment(3L, 999L, 0.99, "模型臆造项目")));
        when(client.configuredModel()).thenReturn("deepseek-v4-flash");
        Executor direct = Runnable::run;
        EmailSenderProjectRuleMapper ruleMapper = mock(EmailSenderProjectRuleMapper.class);
        when(ruleMapper.selectList(any())).thenReturn(List.of());
        EmailProjectGroupingService service = new EmailProjectGroupingService(
                messageMapper, projectMapper, ruleMapper, client, direct);

        var result = service.startAsync(7L, false);
        var completed = service.status(7L);

        assertThat(result.status()).isEqualTo("RUNNING");
        assertThat(completed.status()).isEqualTo("SUCCESS");
        assertThat(completed.grouped()).isEqualTo(1);
        assertThat(completed.ungrouped()).isEqualTo(2);
        assertThat(grouped.getProjectId()).isEqualTo(11L);
        assertThat(lowConfidence.getProjectId()).isNull();
        assertThat(inventedProject.getProjectId()).isNull();
    }

    @Test
    void senderRuleWinsOverAi() {
        EmailMessageMapper messageMapper = mock(EmailMessageMapper.class);
        ProjectMapper projectMapper = mock(ProjectMapper.class);
        EmailSenderProjectRuleMapper ruleMapper = mock(EmailSenderProjectRuleMapper.class);
        DeepSeekDigestClient client = mock(DeepSeekDigestClient.class);
        Project project = project(11L, "CRM项目");
        EmailMessage message = message(1L, 7L);
        message.setSenderAddress("pm@royal.com");
        when(messageMapper.selectCount(any())).thenReturn(1L);
        when(messageMapper.selectList(any())).thenReturn(List.of(message));
        when(projectMapper.selectList(any())).thenReturn(List.of(project));
        EmailSenderProjectRule rule = new EmailSenderProjectRule();
        rule.setSenderPattern("pm@royal.com");
        rule.setProjectId(11L);
        when(ruleMapper.selectList(any())).thenReturn(List.of(rule));
        when(client.configuredModel()).thenReturn("deepseek-v4-flash");
        when(client.groupByProjects(any(), any(), any())).thenReturn(List.of(
                new EmailProjectAssignment(1L, null, 0.0, "AI 无法判断")));
        Executor direct = Runnable::run;
        EmailProjectGroupingService service = new EmailProjectGroupingService(
                messageMapper, projectMapper, ruleMapper, client, direct);

        service.startAsync(7L, false);

        assertThat(message.getProjectId()).isEqualTo(11L);
        assertThat(message.getGroupingReason()).contains("路由规则");
    }

    @Test
    void manualAssignPersistsRule() {
        EmailMessageMapper messageMapper = mock(EmailMessageMapper.class);
        ProjectMapper projectMapper = mock(ProjectMapper.class);
        EmailSenderProjectRuleMapper ruleMapper = mock(EmailSenderProjectRuleMapper.class);
        DeepSeekDigestClient client = mock(DeepSeekDigestClient.class);
        EmailMessage message = message(1L, 7L);
        message.setSenderAddress("Vendor@Royal.com");
        when(messageMapper.selectOne(any())).thenReturn(message);
        when(projectMapper.selectById(11L)).thenReturn(project(11L, "CRM项目"));
        when(ruleMapper.selectOne(any())).thenReturn(null);
        EmailProjectGroupingService service = new EmailProjectGroupingService(
                messageMapper, projectMapper, ruleMapper, client, Runnable::run);

        EmailMessage updated = service.assignManually(7L, 1L, 11L);

        assertThat(updated.getProjectId()).isEqualTo(11L);
        assertThat(updated.getGroupingMethod()).isEqualTo("MANUAL");
        org.mockito.Mockito.verify(ruleMapper).insert(org.mockito.ArgumentMatchers.argThat(rule ->
                "vendor@royal.com".equals(rule.getSenderPattern()) && rule.getProjectId() == 11L));
    }

    @Test
    void learnsSenderRuleOnlyAfterThreeHits() {
        EmailMessageMapper messageMapper = mock(EmailMessageMapper.class);
        ProjectMapper projectMapper = mock(ProjectMapper.class);
        EmailSenderProjectRuleMapper ruleMapper = mock(EmailSenderProjectRuleMapper.class);
        DeepSeekDigestClient client = mock(DeepSeekDigestClient.class);
        EmailMessage seed = message(1L, 7L);
        seed.setSenderAddress("Seller@Royal.com");
        when(messageMapper.selectCount(any())).thenReturn(1L);
        when(messageMapper.selectList(any()))
                .thenReturn(List.of(seed))
                .thenReturn(List.of(
                        groupedMessage(11L, 7L, "Seller@Royal.com", 11L),
                        groupedMessage(12L, 7L, "seller@royal.com", 11L),
                        groupedMessage(13L, 7L, "seller@royal.com", 11L)));
        when(projectMapper.selectList(any())).thenReturn(List.of(project(11L, "CRM项目")));
        when(ruleMapper.selectList(any())).thenReturn(List.of());
        when(client.groupByProjects(any(), any(), any())).thenReturn(List.of());
        when(client.configuredModel()).thenReturn("deepseek-v4-flash");
        EmailProjectGroupingService service = new EmailProjectGroupingService(
                messageMapper, projectMapper, ruleMapper, client, Runnable::run);

        service.startAsync(7L, false);

        org.mockito.Mockito.verify(ruleMapper).insert(org.mockito.ArgumentMatchers.argThat(rule ->
                "seller@royal.com".equals(rule.getSenderPattern())
                        && rule.getProjectId() == 11L
                        && "AUTO".equals(rule.getSource())
                        && rule.getHitCount() == 3));
    }

    @Test
    void doesNotLearnSenderRuleBelowThreshold() {
        EmailMessageMapper messageMapper = mock(EmailMessageMapper.class);
        ProjectMapper projectMapper = mock(ProjectMapper.class);
        EmailSenderProjectRuleMapper ruleMapper = mock(EmailSenderProjectRuleMapper.class);
        DeepSeekDigestClient client = mock(DeepSeekDigestClient.class);
        EmailMessage seed = message(1L, 7L);
        seed.setSenderAddress("seller@royal.com");
        when(messageMapper.selectCount(any())).thenReturn(1L);
        when(messageMapper.selectList(any()))
                .thenReturn(List.of(seed))
                .thenReturn(List.of(
                        groupedMessage(11L, 7L, "seller@royal.com", 11L),
                        groupedMessage(12L, 7L, "seller@royal.com", 11L)));
        when(projectMapper.selectList(any())).thenReturn(List.of(project(11L, "CRM项目")));
        when(ruleMapper.selectList(any())).thenReturn(List.of());
        when(client.groupByProjects(any(), any(), any())).thenReturn(List.of());
        when(client.configuredModel()).thenReturn("deepseek-v4-flash");
        EmailProjectGroupingService service = new EmailProjectGroupingService(
                messageMapper, projectMapper, ruleMapper, client, Runnable::run);

        service.startAsync(7L, false);

        org.mockito.Mockito.verify(ruleMapper, org.mockito.Mockito.never()).insert(any(EmailSenderProjectRule.class));
    }

    @Test
    void skipsLearningWhenSenderHitMultipleProjects() {
        EmailMessageMapper messageMapper = mock(EmailMessageMapper.class);
        ProjectMapper projectMapper = mock(ProjectMapper.class);
        EmailSenderProjectRuleMapper ruleMapper = mock(EmailSenderProjectRuleMapper.class);
        DeepSeekDigestClient client = mock(DeepSeekDigestClient.class);
        EmailMessage seed = message(1L, 7L);
        seed.setSenderAddress("seller@royal.com");
        when(messageMapper.selectCount(any())).thenReturn(1L);
        when(messageMapper.selectList(any()))
                .thenReturn(List.of(seed))
                .thenReturn(List.of(
                        groupedMessage(11L, 7L, "seller@royal.com", 11L),
                        groupedMessage(12L, 7L, "seller@royal.com", 11L),
                        groupedMessage(13L, 7L, "seller@royal.com", 11L),
                        groupedMessage(14L, 7L, "seller@royal.com", 22L)));
        when(projectMapper.selectList(any())).thenReturn(List.of(project(11L, "CRM项目")));
        when(ruleMapper.selectList(any())).thenReturn(List.of());
        when(client.groupByProjects(any(), any(), any())).thenReturn(List.of());
        when(client.configuredModel()).thenReturn("deepseek-v4-flash");
        EmailProjectGroupingService service = new EmailProjectGroupingService(
                messageMapper, projectMapper, ruleMapper, client, Runnable::run);

        service.startAsync(7L, false);

        org.mockito.Mockito.verify(ruleMapper, org.mockito.Mockito.never()).insert(any(EmailSenderProjectRule.class));
    }

    @Test
    void keepsAliasGroupingWhenAiUnavailable() {
        EmailMessageMapper messageMapper = mock(EmailMessageMapper.class);
        ProjectMapper projectMapper = mock(ProjectMapper.class);
        EmailSenderProjectRuleMapper ruleMapper = mock(EmailSenderProjectRuleMapper.class);
        DeepSeekDigestClient client = mock(DeepSeekDigestClient.class);
        Project project = project(11L, "CRM项目");
        project.setCode("crm");
        EmailMessage aliased = message(1L, 7L);
        aliased.setToAddressesJson("[\"inbox+crm@royal.com\"]");
        EmailMessage plain = message(2L, 7L);
        when(messageMapper.selectCount(any())).thenReturn(2L);
        when(messageMapper.selectList(any()))
                .thenReturn(List.of(aliased, plain))
                .thenReturn(List.of());
        when(projectMapper.selectList(any())).thenReturn(List.of(project));
        when(ruleMapper.selectList(any())).thenReturn(List.of());
        when(client.groupByProjects(any(), any(), any()))
                .thenThrow(new RuntimeException("deepseek 超时"));
        when(client.configuredModel()).thenReturn("deepseek-v4-flash");
        EmailProjectGroupingService service = new EmailProjectGroupingService(
                messageMapper, projectMapper, ruleMapper, client, Runnable::run);

        service.startAsync(7L, false);

        assertThat(aliased.getGroupingStatus()).isEqualTo("GROUPED");
        assertThat(aliased.getProjectId()).isEqualTo(11L);
        assertThat(aliased.getGroupingAlias()).isEqualTo("+CRM");
        assertThat(plain.getGroupingStatus()).isEqualTo("UNGROUPED");
        assertThat(plain.getProjectId()).isNull();
        assertThat(plain.getGroupingReason()).startsWith("智能分组失败：");
    }

    @Test
    void skipsDeepSeekCallWhenAllEmailsMatchedByLocalRules() {
        EmailMessageMapper messageMapper = mock(EmailMessageMapper.class);
        ProjectMapper projectMapper = mock(ProjectMapper.class);
        EmailSenderProjectRuleMapper ruleMapper = mock(EmailSenderProjectRuleMapper.class);
        DeepSeekDigestClient client = mock(DeepSeekDigestClient.class);
        Project project = project(11L, "皇家CRM项目");
        EmailMessage byRule = message(1L, 7L);
        byRule.setSenderAddress("pm@royal.com");
        EmailMessage byKeyword = message(2L, 7L);
        byKeyword.setSubject("关于皇家CRM项目进度");
        when(messageMapper.selectCount(any())).thenReturn(2L);
        when(messageMapper.selectList(any()))
                .thenReturn(List.of(byRule, byKeyword))
                .thenReturn(List.of());
        when(projectMapper.selectList(any())).thenReturn(List.of(project));
        EmailSenderProjectRule rule = new EmailSenderProjectRule();
        rule.setSenderPattern("pm@royal.com");
        rule.setProjectId(11L);
        when(ruleMapper.selectList(any())).thenReturn(List.of(rule));
        EmailProjectGroupingService service = new EmailProjectGroupingService(
                messageMapper, projectMapper, ruleMapper, client, Runnable::run);

        service.startAsync(7L, false);

        assertThat(byRule.getProjectId()).isEqualTo(11L);
        assertThat(byRule.getGroupingMethod()).isEqualTo("RULE");
        assertThat(byKeyword.getProjectId()).isEqualTo(11L);
        assertThat(byKeyword.getGroupingMethod()).isEqualTo("RULE");
        org.mockito.Mockito.verify(client, org.mockito.Mockito.never()).groupByProjects(any(), any(), any());
    }

    @Test
    void sendsOnlyUnresolvedEmailsToDeepSeek() {
        EmailMessageMapper messageMapper = mock(EmailMessageMapper.class);
        ProjectMapper projectMapper = mock(ProjectMapper.class);
        EmailSenderProjectRuleMapper ruleMapper = mock(EmailSenderProjectRuleMapper.class);
        DeepSeekDigestClient client = mock(DeepSeekDigestClient.class);
        Project project = project(11L, "CRM项目");
        EmailMessage matched = message(1L, 7L);
        matched.setSenderAddress("pm@royal.com");
        EmailMessage unknown = message(2L, 7L);
        unknown.setSenderAddress("other@example.com");
        unknown.setSubject("普通沟通");
        when(messageMapper.selectCount(any())).thenReturn(2L);
        when(messageMapper.selectList(any()))
                .thenReturn(List.of(matched, unknown))
                .thenReturn(List.of());
        when(projectMapper.selectList(any())).thenReturn(List.of(project));
        EmailSenderProjectRule rule = new EmailSenderProjectRule();
        rule.setSenderPattern("pm@royal.com");
        rule.setProjectId(11L);
        when(ruleMapper.selectList(any())).thenReturn(List.of(rule));
        when(client.configuredModel()).thenReturn("deepseek-flash");
        when(client.groupByProjects(any(), any(), org.mockito.ArgumentMatchers.eq(7L)))
                .thenReturn(List.of(new EmailProjectAssignment(2L, 11L, 0.9, "模型判断")));
        EmailProjectGroupingService service = new EmailProjectGroupingService(
                messageMapper, projectMapper, ruleMapper, client, Runnable::run);

        service.startAsync(7L, false);

        org.mockito.Mockito.verify(client).groupByProjects(
                org.mockito.ArgumentMatchers.argThat(list -> list.size() == 1 && list.get(0).getId().equals(2L)),
                any(),
                org.mockito.ArgumentMatchers.eq(7L));
        assertThat(matched.getGroupingMethod()).isEqualTo("RULE");
        assertThat(unknown.getGroupingMethod()).isEqualTo("AI");
    }

    @Test
    void nightlyRegroupRunsIncrementalInsteadOfFullHistory() {
        EmailMessageMapper messageMapper = mock(EmailMessageMapper.class);
        ProjectMapper projectMapper = mock(ProjectMapper.class);
        EmailSenderProjectRuleMapper ruleMapper = mock(EmailSenderProjectRuleMapper.class);
        com.bu.management.mapper.EmailAccountMapper accountMapper =
                mock(com.bu.management.mapper.EmailAccountMapper.class);
        DeepSeekDigestClient client = mock(DeepSeekDigestClient.class);
        com.bu.management.entity.EmailAccount account = new com.bu.management.entity.EmailAccount();
        account.setOwnerUserId(10L);
        when(accountMapper.selectEnabledAccounts()).thenReturn(List.of(account));
        when(messageMapper.selectCount(any())).thenReturn(0L);
        when(messageMapper.selectList(any())).thenReturn(List.of());
        when(projectMapper.selectList(any())).thenReturn(List.of(project(11L, "CRM项目")));
        when(ruleMapper.selectList(any())).thenReturn(List.of());
        EmailProjectGroupingService service = org.mockito.Mockito.spy(new EmailProjectGroupingService(
                messageMapper, projectMapper, ruleMapper, client, Runnable::run, accountMapper));

        service.nightlyRegroup();

        org.mockito.Mockito.verify(service).startAsync(10L, false);
        org.mockito.Mockito.verify(service, org.mockito.Mockito.never()).startAsync(10L, true);
    }

    private EmailMessage groupedMessage(Long id, Long ownerId, String sender, Long projectId) {
        EmailMessage message = message(id, ownerId);
        message.setSenderAddress(sender);
        message.setProjectId(projectId);
        message.setGroupingStatus("GROUPED");
        message.setGroupingMethod("AI");
        return message;
    }

    private Project project(Long id, String name) {
        Project project = new Project();
        project.setId(id); project.setName(name); project.setFullPath(name); project.setStatus(1);
        return project;
    }

    private EmailMessage message(Long id, Long ownerId) {
        EmailMessage message = new EmailMessage();
        message.setId(id); message.setOwnerUserId(ownerId); message.setSubject("CRM沟通");
        message.setGroupingStatus("NOT_GROUPED");
        return message;
    }
}

package com.bu.management.service;

import com.bu.management.entity.BuKeyMatter;
import com.bu.management.entity.BuKeyMatterReminderLog;
import com.bu.management.entity.EmailWeComMapping;
import com.bu.management.entity.User;
import com.bu.management.integration.WeComClient;
import com.bu.management.mapper.BuKeyMatterMapper;
import com.bu.management.mapper.BuKeyMatterParticipantMapper;
import com.bu.management.mapper.BuKeyMatterReminderLogMapper;
import com.bu.management.mapper.EmailWeComMappingMapper;
import com.bu.management.mapper.OpportunityOwnerWecomMapper;
import com.bu.management.mapper.UserMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.LocalDate;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class BuKeyMatterReminderServiceTest {

    @Mock private BuKeyMatterMapper matterMapper;
    @Mock private BuKeyMatterParticipantMapper participantMapper;
    @Mock private BuKeyMatterReminderLogMapper reminderLogMapper;
    @Mock private UserMapper userMapper;
    @Mock private EmailWeComMappingMapper weComMappingMapper;
    @Mock private OpportunityOwnerWecomMapper ownerWecomMapper;
    @Mock private SystemConfigService systemConfigService;
    @Mock private WeComClient weComClient;

    private BuKeyMatterReminderService service;

    @BeforeEach
    void setUp() {
        service = new BuKeyMatterReminderService(
                matterMapper,
                participantMapper,
                reminderLogMapper,
                userMapper,
                weComMappingMapper,
                ownerWecomMapper,
                systemConfigService,
                weComClient);
        service.publicBaseUrl = "https://hepai.example.com";
    }

    @Test
    void scanAndSendRemindsOneDayBeforeAndDueTodayWithWeComAndMobileFallback() {
        LocalDate today = LocalDate.of(2026, 12, 14);
        String webhook = "https://qyapi.weixin.qq.com/cgi-bin/webhook/send?key=test-key";

        when(systemConfigService.getBoolean(BuKeyMatterReminderService.CONFIG_GROUP, BuKeyMatterReminderService.KEY_ENABLED, false))
                .thenReturn(true);
        when(systemConfigService.getValue(BuKeyMatterReminderService.CONFIG_GROUP, BuKeyMatterReminderService.KEY_WEBHOOK_URL, ""))
                .thenReturn(webhook);
        when(systemConfigService.getBoolean(BuKeyMatterReminderService.CONFIG_GROUP, BuKeyMatterReminderService.KEY_MENTION_PARTICIPANTS, false))
                .thenReturn(false);

        BuKeyMatter dueToday = matter(1L, "完成年度合同签章", 10L, "推进中", 80, today);
        BuKeyMatter dueTomorrow = matter(2L, "上线客户门户二期", 20L, "有风险", 60, today.plusDays(1));
        when(matterMapper.selectList(any())).thenReturn(List.of(dueToday, dueTomorrow));

        User alice = user(10L, "alice", "张敏", "13800138000");
        User bob = user(20L, "bob", "李伟", "139-0013-9000");
        when(userMapper.selectBatchIds(anyCollection())).thenReturn(List.of(alice, bob));

        EmailWeComMapping aliceMapping = new EmailWeComMapping();
        aliceMapping.setOwnerUserId(10L);
        aliceMapping.setWecomUserId("zhangmin_wc");
        aliceMapping.setEnabled(1);
        when(weComMappingMapper.selectOne(any())).thenReturn(aliceMapping, (EmailWeComMapping) null);
        when(ownerWecomMapper.selectOne(any())).thenReturn(null);
        when(reminderLogMapper.selectOne(any())).thenReturn(null);

        BuKeyMatterReminderService.ReminderRunResult result = service.scanAndSend(today, false);

        assertThat(result.matched()).isEqualTo(2);
        assertThat(result.sent()).isEqualTo(2);
        assertThat(result.skipped()).isZero();
        assertThat(result.failed()).isZero();

        ArgumentCaptor<String> contentCaptor = ArgumentCaptor.forClass(String.class);
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<String>> userIdCaptor = ArgumentCaptor.forClass(List.class);
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<String>> mobileCaptor = ArgumentCaptor.forClass(List.class);

        verify(weComClient, times(2)).pushGroupWebhookText(
                eq(webhook),
                contentCaptor.capture(),
                userIdCaptor.capture(),
                mobileCaptor.capture());

        assertThat(contentCaptor.getAllValues().get(0))
                .contains("今天到期")
                .contains("完成年度合同签章")
                .contains("https://hepai.example.com/key-matters?matterId=1");
        assertThat(userIdCaptor.getAllValues().get(0)).containsExactly("zhangmin_wc");
        assertThat(mobileCaptor.getAllValues().get(0)).isEmpty();

        assertThat(contentCaptor.getAllValues().get(1))
                .contains("明天到期")
                .contains("上线客户门户二期");
        assertThat(userIdCaptor.getAllValues().get(1)).isEmpty();
        assertThat(mobileCaptor.getAllValues().get(1)).containsExactly("13900139000");

        verify(reminderLogMapper, times(2)).insert(any(BuKeyMatterReminderLog.class));
    }

    @Test
    void scanAndSendSkipsAlreadySentMatterForSameStageAndDate() {
        LocalDate today = LocalDate.of(2026, 12, 14);
        when(systemConfigService.getBoolean(BuKeyMatterReminderService.CONFIG_GROUP, BuKeyMatterReminderService.KEY_ENABLED, false))
                .thenReturn(true);
        when(systemConfigService.getValue(BuKeyMatterReminderService.CONFIG_GROUP, BuKeyMatterReminderService.KEY_WEBHOOK_URL, ""))
                .thenReturn("https://qyapi.weixin.qq.com/cgi-bin/webhook/send?key=test-key");
        when(systemConfigService.getBoolean(BuKeyMatterReminderService.CONFIG_GROUP, BuKeyMatterReminderService.KEY_MENTION_PARTICIPANTS, false))
                .thenReturn(false);

        BuKeyMatter dueToday = matter(1L, "完成年度合同签章", 10L, "推进中", 80, today);
        when(matterMapper.selectList(any())).thenReturn(List.of(dueToday));
        when(userMapper.selectBatchIds(anyCollection())).thenReturn(List.of(user(10L, "alice", "张敏", "13800138000")));

        BuKeyMatterReminderLog sentLog = new BuKeyMatterReminderLog();
        sentLog.setId(99L);
        sentLog.setStatus(BuKeyMatterReminderService.STATUS_SENT);
        when(reminderLogMapper.selectOne(any())).thenReturn(sentLog);

        BuKeyMatterReminderService.ReminderRunResult result = service.scanAndSend(today, false);

        assertThat(result.matched()).isEqualTo(1);
        assertThat(result.sent()).isZero();
        assertThat(result.skipped()).isEqualTo(1);
        verify(weComClient, never()).pushGroupWebhookText(any(), any(), any(), any());
    }

    @Test
    void scanAndSendRecordsFailureWithoutThrowing() {
        LocalDate today = LocalDate.of(2026, 12, 14);
        when(systemConfigService.getBoolean(BuKeyMatterReminderService.CONFIG_GROUP, BuKeyMatterReminderService.KEY_ENABLED, false))
                .thenReturn(true);
        when(systemConfigService.getValue(BuKeyMatterReminderService.CONFIG_GROUP, BuKeyMatterReminderService.KEY_WEBHOOK_URL, ""))
                .thenReturn("https://qyapi.weixin.qq.com/cgi-bin/webhook/send?key=bad");
        when(systemConfigService.getBoolean(BuKeyMatterReminderService.CONFIG_GROUP, BuKeyMatterReminderService.KEY_MENTION_PARTICIPANTS, false))
                .thenReturn(false);

        BuKeyMatter dueToday = matter(1L, "完成年度合同签章", 10L, "推进中", 80, today);
        when(matterMapper.selectList(any())).thenReturn(List.of(dueToday));
        when(userMapper.selectBatchIds(anyCollection())).thenReturn(List.of(user(10L, "alice", "张敏", "13800138000")));
        when(reminderLogMapper.selectOne(any())).thenReturn(null);
        doThrow(new IllegalStateException("企微群机器人推送失败(93000)"))
                .when(weComClient).pushGroupWebhookText(any(), any(), any(), any());

        BuKeyMatterReminderService.ReminderRunResult result = service.scanAndSend(today, false);

        assertThat(result.matched()).isEqualTo(1);
        assertThat(result.sent()).isZero();
        assertThat(result.failed()).isEqualTo(1);

        ArgumentCaptor<BuKeyMatterReminderLog> logCaptor = ArgumentCaptor.forClass(BuKeyMatterReminderLog.class);
        verify(reminderLogMapper).insert(logCaptor.capture());
        assertThat(logCaptor.getValue().getStatus()).isEqualTo(BuKeyMatterReminderService.STATUS_FAILED);
        assertThat(logCaptor.getValue().getErrorMessage()).contains("93000");
    }

    private static BuKeyMatter matter(Long id, String title, Long ownerId, String status, int progress, LocalDate planned) {
        BuKeyMatter m = new BuKeyMatter();
        m.setId(id);
        m.setTitle(title);
        m.setOwnerId(ownerId);
        m.setStatus(status);
        m.setProgress(progress);
        m.setPlannedCompletionDate(planned);
        return m;
    }

    private static User user(Long id, String username, String realName, String phone) {
        User u = new User();
        u.setId(id);
        u.setUsername(username);
        u.setRealName(realName);
        u.setPhone(phone);
        return u;
    }
}

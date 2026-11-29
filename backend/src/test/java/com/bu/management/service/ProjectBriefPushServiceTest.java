package com.bu.management.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.bu.management.config.EmailIntegrationRuntimeConfig;
import com.bu.management.entity.AiBrief;
import com.bu.management.entity.EmailWeComMapping;
import com.bu.management.integration.BarkClient;
import com.bu.management.integration.WeComClient;
import com.bu.management.mapper.AiBriefMapper;
import com.bu.management.mapper.EmailWeComMappingMapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.LocalDate;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.mockito.quality.Strictness;

/**
 * 晨报推送正文：JSON 结构要排成人能读的清单（不能把原始 JSON 推到手机上），
 * 解析不了则退回纯文本；总长 900 字以内，Bark 标题带晨报日期。
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class ProjectBriefPushServiceTest {

    private static final String JSON_CONTENT = "{\"items\":["
            + "{\"title\":\"确认会员中心改版范围\",\"why\":\"需求 128 的方案待拍板，晚一天影响迭代排期\","
            + "\"links\":[\"https://example.com/requirements/128\",\"https://example.com/other\"]},"
            + "{\"title\":\"补对账空值的回归用例\",\"why\":\"昨晚缺陷 D-77 修复后缺用例\",\"links\":[]},"
            + "{\"title\":\"和财务对齐回款口径\",\"why\":\"季度结账前必须确认\",\"links\":[\"https://example.com/finance/9\"]},"
            + "{\"title\":\"第四条不该出现\",\"why\":\"超出三条上限\",\"links\":[]}"
            + "]}";

    @Mock private AiBriefMapper briefMapper;
    @Mock private EmailWeComMappingMapper mappingMapper;
    @Mock private ProjectBriefService briefService;
    @Mock private WeComClient weComClient;
    @Mock private BarkClient barkClient;
    @Mock private EmailIntegrationConfigService emailIntegrationConfigService;
    @Mock private PlatformTransactionManager transactionManager;

    private ProjectBriefPushService service;
    private AiBrief currentBrief;

    @BeforeEach
    void setUp() {
        when(transactionManager.getTransaction(any()))
                .thenReturn(new SimpleTransactionStatus());
        when(briefMapper.selectByIdForUpdate(anyLong()))
                .thenAnswer(invocation -> currentBrief);
        when(briefService.markDeliveredIfUndelivered(anyLong(), anyString())).thenReturn(true);
        service = new ProjectBriefPushService(briefMapper, mappingMapper, briefService, weComClient,
                barkClient, emailIntegrationConfigService, new ObjectMapper(), transactionManager);
    }

    @Test
    @DisplayName("render：JSON content 排成清单，不再出现原始 JSON 片段")
    void renderTurnsJsonIntoReadableList() {
        String text = service.render(brief(JSON_CONTENT));

        assertThat(text).doesNotContain("{\"items\"");
        assertThat(text).doesNotContain("\"why\"");
        // 第一条的标题与 why 片段都在
        assertThat(text).contains("确认会员中心改版范围");
        assertThat(text).contains("需求 128 的方案待拍板");
        // 首条第一个 http 链接整行输出，非 http 链接丢弃
        assertThat(text).contains("\n   https://example.com/requirements/128");
        assertThat(text).doesNotContain("https://example.com/other");
        // 标题带日期，正文行首不留额外空白
        assertThat(text).startsWith("【今日安排】 · 2026-03-02");
        assertThat(text.lines().anyMatch(line -> line.matches("\\d\\. .*"))).isTrue();
        assertThat(text.lines().anyMatch(line -> line.startsWith(" 1."))).isFalse();
        // 最多 3 条
        assertThat(text).contains("3. 和财务对齐回款口径");
        assertThat(text).doesNotContain("第四条不该出现");
        assertThat(text.length()).isLessThanOrEqualTo(900);
    }

    @Test
    @DisplayName("render：why 超过 120 字截断，总长不超过 900 字")
    void renderClipsWhyAndBody() {
        String longWhy = "很长的原因".repeat(100);
        String content = "{\"items\":[{\"title\":\"标题\",\"why\":\"" + longWhy + "\",\"links\":[]}]}";

        String text = service.render(brief(content));

        assertThat(text).contains("标题");
        assertThat(text).contains("…");
        assertThat(text.length()).isLessThanOrEqualTo(900);
        assertThat(text).doesNotContain(longWhy);
    }

    @Test
    @DisplayName("render：不是 {\"items\":[...]} 结构时退回纯文本前 800 字")
    void renderFallsBackToPlainText() {
        String plain = "x".repeat(1000);
        String text = service.render(brief(plain));

        assertThat(text).startsWith("【今日安排】");
        assertThat(text).contains(plain.substring(0, 800));
        assertThat(text.length()).isLessThan(1000);

        // 合法 JSON 但没有 items 数组，同样退回纯文本
        String noItems = "{\"note\":\"今天没排事\"}";
        assertThat(service.render(brief(noItems))).contains(noItems);
    }

    @Test
    @DisplayName("pushOne：Bark 标题带晨报日期，正文用同一份清单")
    void barkTitleCarriesBriefDate() {
        AiBrief brief = brief(JSON_CONTENT);
        when(briefMapper.selectList(any())).thenReturn(List.of(brief));
        when(mappingMapper.selectOne(any())).thenReturn((EmailWeComMapping) null);
        when(barkClient.isConfigured()).thenReturn(true);
        when(barkClient.push(any(), any(), any())).thenReturn(true);

        assertThat(service.pushDate(LocalDate.of(2026, 3, 2))).isEqualTo(1);

        ArgumentCaptor<String> title = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> body = ArgumentCaptor.forClass(String.class);
        verify(barkClient).push(title.capture(), body.capture(), isNull());
        assertThat(title.getValue()).isEqualTo("【今日安排】 · 2026-03-02");
        assertThat(body.getValue()).doesNotContain("{\"items\"");
        verify(briefService).markDeliveredIfUndelivered(eq(7L), eq("BARK"));
    }

    @Test
    @DisplayName("pushOne：企微未配置时不抛异常、不走企微，直落 Bark")
    void wecomUnconfiguredFallsBackToBark() {
        AiBrief brief = brief(JSON_CONTENT);
        when(briefMapper.selectList(any())).thenReturn(List.of(brief));
        EmailWeComMapping mapping = new EmailWeComMapping();
        mapping.setOwnerUserId(9L);
        mapping.setWecomUserId("zhangsan");
        when(mappingMapper.selectOne(any())).thenReturn(mapping);
        when(emailIntegrationConfigService.getRuntimeConfig()).thenReturn(
                new EmailIntegrationRuntimeConfig(false, null, null, null,
                        false, null, null, null, null, null));
        when(barkClient.isConfigured()).thenReturn(true);
        when(barkClient.push(any(), any(), any())).thenReturn(true);

        // 企微未配置：pushDate 不能因为 pushText 抛 IllegalStateException 而少发一条
        assertThatCode(() -> assertThat(service.pushDate(LocalDate.of(2026, 3, 2))).isEqualTo(1))
                .doesNotThrowAnyException();

        verify(weComClient, never()).pushText(any(), any());
        verify(barkClient).push(eq("【今日安排】 · 2026-03-02"), any(), isNull());
        verify(briefService).markDeliveredIfUndelivered(eq(7L), eq("BARK"));
    }

    @Test
    @DisplayName("pushOne：绑定了企微但 enabled=0 → 不走企微，直落 Bark")
    void wecomMappingDisabledFallsBackToBark() {
        AiBrief brief = brief(JSON_CONTENT);
        when(briefMapper.selectList(any())).thenReturn(List.of(brief));
        EmailWeComMapping mapping = new EmailWeComMapping();
        mapping.setOwnerUserId(9L);
        mapping.setWecomUserId("zhangsan");
        mapping.setEnabled(0);
        when(mappingMapper.selectOne(any())).thenReturn(mapping);
        // 企微本身是配置好的：唯一拦住推送的就是绑定上的 enabled 开关
        when(emailIntegrationConfigService.getRuntimeConfig()).thenReturn(
                new EmailIntegrationRuntimeConfig(false, null, null, null,
                        true, "https://qyapi.example.com", "corp", "agent", "secret", null));
        when(barkClient.isConfigured()).thenReturn(true);
        when(barkClient.push(any(), any(), any())).thenReturn(true);

        assertThat(service.pushDate(LocalDate.of(2026, 3, 2))).isEqualTo(1);

        verify(weComClient, never()).pushText(any(), any());
        verify(barkClient).push(eq("【今日安排】 · 2026-03-02"), any(), isNull());
        verify(briefService).markDeliveredIfUndelivered(eq(7L), eq("BARK"));
    }

    @Test
    @DisplayName("pushOne：两个外部通道都不可用 → 记站内送达（IN_APP）")
    void noExternalChannelMarksInAppDelivered() {
        AiBrief brief = brief(JSON_CONTENT);
        when(briefMapper.selectList(any())).thenReturn(List.of(brief));
        when(mappingMapper.selectOne(any())).thenReturn((EmailWeComMapping) null);
        when(barkClient.isConfigured()).thenReturn(false);

        assertThat(service.pushDate(LocalDate.of(2026, 3, 2))).isEqualTo(1);

        verify(weComClient, never()).pushText(any(), any());
        verify(barkClient, never()).push(any(), any(), any());
        verify(briefService).markDeliveredIfUndelivered(eq(7L), eq("IN_APP"));
    }

    private AiBrief brief(String content) {
        AiBrief brief = new AiBrief();
        brief.setId(7L);
        brief.setUserId(9L);
        brief.setProjectId(0L);
        brief.setBriefDate(LocalDate.of(2026, 3, 2));
        brief.setContent(content);
        currentBrief = brief;
        return brief;
    }
}

package com.bu.management.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.bu.management.config.ScheduledTaskLock;
import com.bu.management.dto.SystemConfigGroupRequest;
import com.bu.management.entity.BuKeyMatter;
import com.bu.management.entity.BuKeyMatterParticipant;
import com.bu.management.entity.BuKeyMatterReminderLog;
import com.bu.management.entity.EmailWeComMapping;
import com.bu.management.entity.OpportunityOwnerWecom;
import com.bu.management.entity.User;
import com.bu.management.integration.WeComClient;
import com.bu.management.mapper.BuKeyMatterMapper;
import com.bu.management.mapper.BuKeyMatterParticipantMapper;
import com.bu.management.mapper.BuKeyMatterReminderLogMapper;
import com.bu.management.mapper.EmailWeComMappingMapper;
import com.bu.management.mapper.OpportunityOwnerWecomMapper;
import com.bu.management.mapper.UserMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 大事儿到期企微群聊艾特提醒服务。
 *
 * <p>每天按配置时间检查所有未完成、未暂停的大事儿，在计划完成前 1 天（T-1）和完成当天（T0）
 * 通过企业微信群机器人 Webhook 发送群消息并艾特负责人（可选同时艾特参与人）。
 */
@Slf4j
@Service
public class BuKeyMatterReminderService {

    public static final String CONFIG_GROUP = "key-matter-reminder";
    public static final String KEY_ENABLED = "enabled";
    public static final String KEY_WEBHOOK_URL = "webhook-url";
    public static final String KEY_REMIND_HOUR = "remind-hour";
    public static final String KEY_MENTION_PARTICIPANTS = "mention-participants";

    public static final String TYPE_ONE_DAY_BEFORE = "ONE_DAY_BEFORE";
    public static final String TYPE_DUE_TODAY = "DUE_TODAY";

    public static final String STATUS_SENT = "SENT";
    public static final String STATUS_FAILED = "FAILED";

    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    private static final Set<String> EXCLUDED_STATUSES = Set.of("已完成", "已暂停");

    private final BuKeyMatterMapper matterMapper;
    private final BuKeyMatterParticipantMapper participantMapper;
    private final BuKeyMatterReminderLogMapper reminderLogMapper;
    private final UserMapper userMapper;
    private final EmailWeComMappingMapper weComMappingMapper;
    private final OpportunityOwnerWecomMapper ownerWecomMapper;
    private final SystemConfigService systemConfigService;
    private final WeComClient weComClient;
    private final ScheduledTaskLock scheduledTaskLock;

    @Value("${app.public-base-url:}")
    String publicBaseUrl;

    public BuKeyMatterReminderService(
            BuKeyMatterMapper matterMapper,
            BuKeyMatterParticipantMapper participantMapper,
            BuKeyMatterReminderLogMapper reminderLogMapper,
            UserMapper userMapper,
            EmailWeComMappingMapper weComMappingMapper,
            OpportunityOwnerWecomMapper ownerWecomMapper,
            SystemConfigService systemConfigService,
            WeComClient weComClient) {
        this(matterMapper, participantMapper, reminderLogMapper, userMapper, weComMappingMapper,
                ownerWecomMapper, systemConfigService, weComClient, ScheduledTaskLock.noop());
    }

    @Autowired
    public BuKeyMatterReminderService(
            BuKeyMatterMapper matterMapper,
            BuKeyMatterParticipantMapper participantMapper,
            BuKeyMatterReminderLogMapper reminderLogMapper,
            UserMapper userMapper,
            EmailWeComMappingMapper weComMappingMapper,
            OpportunityOwnerWecomMapper ownerWecomMapper,
            SystemConfigService systemConfigService,
            WeComClient weComClient,
            ScheduledTaskLock scheduledTaskLock) {
        this.matterMapper = matterMapper;
        this.participantMapper = participantMapper;
        this.reminderLogMapper = reminderLogMapper;
        this.userMapper = userMapper;
        this.weComMappingMapper = weComMappingMapper;
        this.ownerWecomMapper = ownerWecomMapper;
        this.systemConfigService = systemConfigService;
        this.weComClient = weComClient;
        this.scheduledTaskLock = scheduledTaskLock;
    }

    public record ReminderConfigRequest(
            Boolean enabled,
            String webhookUrl,
            Integer remindHour,
            Boolean mentionParticipants) {
    }

    public record ReminderLogView(
            Long id,
            Long keyMatterId,
            String matterTitle,
            String reminderType,
            LocalDate targetDate,
            String status,
            String mentionedTargets,
            String errorMessage,
            LocalDateTime sentAt) {
    }

    public record ReminderConfigView(
            boolean enabled,
            boolean webhookConfigured,
            int remindHour,
            boolean mentionParticipants,
            List<ReminderLogView> recentLogs) {
    }

    public record ReminderRunResult(
            int matched,
            int sent,
            int skipped,
            int failed) {
    }

    /** 每小时整点巡检一次，到达配置小时（默认北京时间 9 点）时执行到期扫描。 */
    @Scheduled(cron = "${key-matter.reminder-cron:0 0 * * * *}", zone = "Asia/Shanghai")
    public void scheduledTick() {
        if (!isEnabled()) {
            return;
        }
        int targetHour = getRemindHour();
        int currentHour = LocalTime.now(SHANGHAI).getHour();
        if (currentHour != targetHour) {
            return;
        }
        ScheduledTaskLock.run(scheduledTaskLock, "key-matter.reminder.tick", Duration.ofMinutes(10), () -> {
            try {
                ReminderRunResult result = scanAndSend(LocalDate.now(SHANGHAI), false);
                if (result.matched() > 0) {
                    log.info("大事儿到期企微群提醒完成: matched={} sent={} skipped={} failed={}",
                            result.matched(), result.sent(), result.skipped(), result.failed());
                }
            } catch (Exception e) {
                log.warn("大事儿到期企微群提醒执行异常: {}", e.getMessage());
            }
        });
    }

    public ReminderConfigView getConfig() {
        boolean enabled = isEnabled();
        boolean webhookConfigured = StringUtils.hasText(getWebhookUrl());
        int remindHour = getRemindHour();
        boolean mentionParticipants = isMentionParticipants();
        List<BuKeyMatterReminderLog> logs = reminderLogMapper.selectList(
                new LambdaQueryWrapper<BuKeyMatterReminderLog>()
                        .orderByDesc(BuKeyMatterReminderLog::getSentAt)
                        .orderByDesc(BuKeyMatterReminderLog::getId)
                        .last("LIMIT 20"));
        Map<Long, String> titleById = Map.of();
        if (!logs.isEmpty()) {
            Set<Long> matterIds = logs.stream()
                    .map(BuKeyMatterReminderLog::getKeyMatterId)
                    .filter(Objects::nonNull)
                    .collect(Collectors.toSet());
            if (!matterIds.isEmpty()) {
                titleById = matterMapper.selectBatchIds(matterIds).stream()
                        .collect(Collectors.toMap(BuKeyMatter::getId, BuKeyMatter::getTitle, (a, b) -> a));
            }
        }
        Map<Long, String> finalTitles = titleById;
        List<ReminderLogView> logViews = logs.stream()
                .map(item -> new ReminderLogView(
                        item.getId(),
                        item.getKeyMatterId(),
                        finalTitles.getOrDefault(item.getKeyMatterId(), "已删除事项"),
                        item.getReminderType(),
                        item.getTargetDate(),
                        item.getStatus(),
                        item.getMentionedTargets(),
                        item.getErrorMessage(),
                        item.getSentAt()))
                .toList();
        return new ReminderConfigView(enabled, webhookConfigured, remindHour, mentionParticipants, logViews);
    }

    public ReminderConfigView saveConfig(ReminderConfigRequest request, Long userId) {
        if (request == null) {
            throw new IllegalArgumentException("配置内容不能为空");
        }
        Map<String, String> values = new LinkedHashMap<>();
        if (request.enabled() != null) {
            values.put(KEY_ENABLED, String.valueOf(request.enabled()));
        }
        if (StringUtils.hasText(request.webhookUrl())) {
            String trimmedUrl = request.webhookUrl().trim();
            if (!trimmedUrl.startsWith("https://") && !trimmedUrl.startsWith("http://")) {
                throw new IllegalArgumentException("企微群机器人 Webhook 地址必须以 https:// 或 http:// 开头");
            }
            values.put(KEY_WEBHOOK_URL, trimmedUrl);
        }
        if (request.remindHour() != null) {
            if (request.remindHour() < 0 || request.remindHour() > 23) {
                throw new IllegalArgumentException("提醒时间必须在 0 到 23 点之间");
            }
            values.put(KEY_REMIND_HOUR, String.valueOf(request.remindHour()));
        }
        if (request.mentionParticipants() != null) {
            values.put(KEY_MENTION_PARTICIPANTS, String.valueOf(request.mentionParticipants()));
        }
        if (!values.isEmpty()) {
            SystemConfigGroupRequest groupRequest = new SystemConfigGroupRequest();
            groupRequest.setValues(values);
            systemConfigService.saveGroup(CONFIG_GROUP, groupRequest, userId);
        }
        return getConfig();
    }

    public void sendTestMessage(String overrideWebhookUrl) {
        String webhookUrl = StringUtils.hasText(overrideWebhookUrl)
                ? overrideWebhookUrl.trim()
                : getWebhookUrl();
        if (!StringUtils.hasText(webhookUrl)) {
            throw new IllegalStateException("请先填写企微群机器人 Webhook 地址");
        }
        String content = "【合拍 · 大事儿到期提醒测试】\n"
                + "连接测试成功！后续将在大事儿计划完成前 1 天及完成当天，在群里艾特对应负责人提醒推进。";
        weComClient.pushGroupWebhookText(webhookUrl, content, List.of(), List.of());
    }

    public ReminderRunResult triggerNow() {
        return scanAndSend(LocalDate.now(SHANGHAI), true);
    }

    /**
     * 扫描并发送指定日期（通常为今天）命中的大事儿提醒。
     *
     * @param today  基准日期
     * @param manual 是否为管理员手动触发（手动触发不检查 enabled 开关，但仍要求配置了 Webhook 且遵守防重）
     */
    public ReminderRunResult scanAndSend(LocalDate today, boolean manual) {
        if (!manual && !isEnabled()) {
            return new ReminderRunResult(0, 0, 0, 0);
        }
        String webhookUrl = getWebhookUrl();
        if (!StringUtils.hasText(webhookUrl)) {
            if (manual) {
                throw new IllegalStateException("请先配置企微群机器人 Webhook 地址");
            }
            return new ReminderRunResult(0, 0, 0, 0);
        }

        LocalDate tomorrow = today.plusDays(1);
        List<BuKeyMatter> candidates = matterMapper.selectList(
                new LambdaQueryWrapper<BuKeyMatter>()
                        .isNull(BuKeyMatter::getDeletedAt)
                        .in(BuKeyMatter::getPlannedCompletionDate, List.of(today, tomorrow))
                        .notIn(BuKeyMatter::getStatus, EXCLUDED_STATUSES));

        if (candidates.isEmpty()) {
            return new ReminderRunResult(0, 0, 0, 0);
        }

        boolean mentionParticipants = isMentionParticipants();
        Map<Long, List<Long>> participantsByMatter = mentionParticipants
                ? loadParticipantUserIds(candidates)
                : Map.of();

        Set<Long> userIds = new LinkedHashSet<>();
        for (BuKeyMatter matter : candidates) {
            if (matter.getOwnerId() != null) {
                userIds.add(matter.getOwnerId());
            }
            if (mentionParticipants) {
                userIds.addAll(participantsByMatter.getOrDefault(matter.getId(), List.of()));
            }
        }
        Map<Long, User> userById = userIds.isEmpty()
                ? Map.of()
                : userMapper.selectBatchIds(userIds).stream()
                .collect(Collectors.toMap(User::getId, u -> u, (a, b) -> a));

        int sent = 0;
        int skipped = 0;
        int failed = 0;

        for (BuKeyMatter matter : candidates) {
            LocalDate targetDate = matter.getPlannedCompletionDate();
            if (targetDate == null) {
                continue;
            }
            String reminderType = targetDate.equals(today) ? TYPE_DUE_TODAY : TYPE_ONE_DAY_BEFORE;

            BuKeyMatterReminderLog existing = reminderLogMapper.selectOne(
                    new LambdaQueryWrapper<BuKeyMatterReminderLog>()
                            .eq(BuKeyMatterReminderLog::getKeyMatterId, matter.getId())
                            .eq(BuKeyMatterReminderLog::getReminderType, reminderType)
                            .eq(BuKeyMatterReminderLog::getTargetDate, targetDate));
            if (existing != null && STATUS_SENT.equals(existing.getStatus())) {
                skipped++;
                continue;
            }

            List<Long> targetUserIds = new ArrayList<>();
            if (matter.getOwnerId() != null) {
                targetUserIds.add(matter.getOwnerId());
            }
            if (mentionParticipants) {
                for (Long pid : participantsByMatter.getOrDefault(matter.getId(), List.of())) {
                    if (!targetUserIds.contains(pid)) {
                        targetUserIds.add(pid);
                    }
                }
            }

            MentionTargets mentions = resolveMentionTargets(targetUserIds, userById);
            User owner = matter.getOwnerId() == null ? null : userById.get(matter.getOwnerId());
            String ownerName = owner != null && StringUtils.hasText(owner.getRealName())
                    ? owner.getRealName()
                    : (owner != null ? owner.getUsername() : "未指定负责人");
            String content = buildMessageContent(matter, reminderType, ownerName);

            BuKeyMatterReminderLog record = existing != null ? existing : new BuKeyMatterReminderLog();
            record.setKeyMatterId(matter.getId());
            record.setReminderType(reminderType);
            record.setTargetDate(targetDate);
            record.setMentionedTargets(mentions.summary());
            record.setSentAt(LocalDateTime.now(SHANGHAI));

            try {
                weComClient.pushGroupWebhookText(
                        webhookUrl,
                        content,
                        mentions.wecomUserIds(),
                        mentions.mobiles());
                record.setStatus(STATUS_SENT);
                record.setErrorMessage(null);
                sent++;
            } catch (Exception e) {
                record.setStatus(STATUS_FAILED);
                record.setErrorMessage(truncate(e.getMessage(), 480));
                failed++;
                log.warn("大事儿到期企微群提醒发送失败: matterId={} type={} err={}",
                        matter.getId(), reminderType, e.getMessage());
            }

            if (existing == null) {
                reminderLogMapper.insert(record);
            } else {
                reminderLogMapper.updateById(record);
            }
        }

        return new ReminderRunResult(candidates.size(), sent, skipped, failed);
    }

    String buildMessageContent(BuKeyMatter matter, String reminderType, String ownerName) {
        boolean isToday = TYPE_DUE_TODAY.equals(reminderType);
        String header = isToday
                ? "【大事儿到期提醒 · 今天到期】"
                : "【大事儿到期提醒 · 明天到期】";
        String remainText = isToday ? "今天" : "还剩 1 天";
        String closing = isToday
                ? "请确认今天是否按期完成，或及时更新进展与计划。"
                : "请提前确认推进进度，按时收口。";
        int progress = matter.getProgress() == null ? 0 : matter.getProgress();
        String status = StringUtils.hasText(matter.getStatus()) ? matter.getStatus() : "推进中";

        StringBuilder sb = new StringBuilder();
        sb.append(header).append('\n');
        sb.append("事项：").append(matter.getTitle()).append('\n');
        sb.append("负责人：").append(ownerName).append('\n');
        sb.append("计划完成：").append(matter.getPlannedCompletionDate()).append("（").append(remainText).append("）\n");
        sb.append("当前状态：").append(status).append(" · 进度 ").append(progress).append("%\n");
        sb.append(closing);

        if (StringUtils.hasText(publicBaseUrl)) {
            String base = publicBaseUrl.trim();
            if (base.endsWith("/")) {
                base = base.substring(0, base.length() - 1);
            }
            sb.append("\n详情：").append(base).append("/key-matters?matterId=").append(matter.getId());
        }
        return sb.toString();
    }

    record MentionTargets(List<String> wecomUserIds, List<String> mobiles, String summary) {
    }

    MentionTargets resolveMentionTargets(List<Long> userIds, Map<Long, User> userById) {
        if (userIds == null || userIds.isEmpty()) {
            return new MentionTargets(List.of(), List.of(), "");
        }
        LinkedHashSet<String> wecomIds = new LinkedHashSet<>();
        LinkedHashSet<String> mobiles = new LinkedHashSet<>();
        LinkedHashSet<String> summaryParts = new LinkedHashSet<>();

        for (Long uid : userIds) {
            if (uid == null) {
                continue;
            }
            User user = userById.get(uid);
            String wecomId = findWecomUserId(uid, user);
            if (StringUtils.hasText(wecomId)) {
                wecomIds.add(wecomId);
                summaryParts.add(user != null && StringUtils.hasText(user.getRealName())
                        ? user.getRealName() + "(" + wecomId + ")"
                        : wecomId);
                continue;
            }
            String mobile = normalizeMobile(user == null ? null : user.getPhone());
            if (StringUtils.hasText(mobile)) {
                mobiles.add(mobile);
                summaryParts.add(user != null && StringUtils.hasText(user.getRealName())
                        ? user.getRealName() + "(手机)"
                        : maskMobile(mobile));
            }
        }

        return new MentionTargets(
                new ArrayList<>(wecomIds),
                new ArrayList<>(mobiles),
                truncate(String.join("、", summaryParts), 240));
    }

    private String findWecomUserId(Long userId, User user) {
        EmailWeComMapping mapping = weComMappingMapper.selectOne(
                new LambdaQueryWrapper<EmailWeComMapping>()
                        .eq(EmailWeComMapping::getOwnerUserId, userId)
                        .eq(EmailWeComMapping::getEnabled, 1)
                        .last("LIMIT 1"));
        if (mapping != null && StringUtils.hasText(mapping.getWecomUserId())) {
            return mapping.getWecomUserId().trim();
        }
        if (user != null && StringUtils.hasText(user.getRealName())) {
            OpportunityOwnerWecom ownerWecom = ownerWecomMapper.selectOne(
                    new LambdaQueryWrapper<OpportunityOwnerWecom>()
                            .eq(OpportunityOwnerWecom::getOwnerName, user.getRealName().trim())
                            .eq(OpportunityOwnerWecom::getEnabled, 1)
                            .last("LIMIT 1"));
            if (ownerWecom != null && StringUtils.hasText(ownerWecom.getWecomUserid())) {
                return ownerWecom.getWecomUserid().trim();
            }
        }
        return null;
    }

    private Map<Long, List<Long>> loadParticipantUserIds(List<BuKeyMatter> matters) {
        List<Long> ids = matters.stream().map(BuKeyMatter::getId).filter(Objects::nonNull).toList();
        if (ids.isEmpty()) {
            return Collections.emptyMap();
        }
        return participantMapper.selectList(
                        new LambdaQueryWrapper<BuKeyMatterParticipant>()
                                .in(BuKeyMatterParticipant::getKeyMatterId, ids))
                .stream()
                .collect(Collectors.groupingBy(
                        BuKeyMatterParticipant::getKeyMatterId,
                        Collectors.mapping(BuKeyMatterParticipant::getUserId, Collectors.toList())));
    }

    private boolean isEnabled() {
        try {
            return systemConfigService.getBoolean(CONFIG_GROUP, KEY_ENABLED, false);
        } catch (Exception e) {
            return false;
        }
    }

    private String getWebhookUrl() {
        try {
            return systemConfigService.getValue(CONFIG_GROUP, KEY_WEBHOOK_URL, "");
        } catch (Exception e) {
            return "";
        }
    }

    private int getRemindHour() {
        try {
            String raw = systemConfigService.getValue(CONFIG_GROUP, KEY_REMIND_HOUR, "9");
            int hour = Integer.parseInt(raw.trim());
            return (hour >= 0 && hour <= 23) ? hour : 9;
        } catch (Exception e) {
            return 9;
        }
    }

    private boolean isMentionParticipants() {
        try {
            return systemConfigService.getBoolean(CONFIG_GROUP, KEY_MENTION_PARTICIPANTS, false);
        } catch (Exception e) {
            return false;
        }
    }

    private static String normalizeMobile(String raw) {
        if (!StringUtils.hasText(raw)) {
            return null;
        }
        String digits = raw.replaceAll("[^0-9]", "");
        return digits.length() >= 11 ? digits : null;
    }

    private static String maskMobile(String mobile) {
        if (mobile == null || mobile.length() < 7) {
            return mobile;
        }
        return mobile.substring(0, 3) + "****" + mobile.substring(mobile.length() - 4);
    }

    private static String truncate(String text, int maxLen) {
        if (text == null || text.length() <= maxLen) {
            return text;
        }
        return text.substring(0, maxLen);
    }
}

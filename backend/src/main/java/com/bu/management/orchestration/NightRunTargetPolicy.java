package com.bu.management.orchestration;

import com.bu.management.config.ProjectContextProperties;
import java.util.HashSet;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

/** 定时夜间批授权组合的唯一解析口径：触发入口和恢复扫描共用，避免两套漂移。 */
@Component
@RequiredArgsConstructor
public class NightRunTargetPolicy {

    private final ProjectContextProperties properties;

    /** 定时内部入口是否配置了令牌；恢复与触发器共用同一关闭条件，只读存在性。 */
    public boolean tokenConfigured() {
        return StringUtils.hasText(properties.getToken());
    }

    /** 严格解析 projectId:userId；任一项非法整组失效。 */
    public Set<String> configuredTargets() {
        String raw = properties.getNightRunTargets();
        if (!StringUtils.hasText(raw)) {
            return Set.of();
        }
        Set<String> targets = new HashSet<>();
        for (String part : raw.split(",", -1)) {
            String entry = part.strip();
            if (!StringUtils.hasText(entry)) {
                throw new IllegalArgumentException("empty target");
            }
            String[] pair = entry.split(":", -1);
            if (pair.length != 2) {
                throw new IllegalArgumentException("target must be projectId:userId");
            }
            String projectText = pair[0].strip();
            String userText = pair[1].strip();
            if (!projectText.matches("\\d+") || !userText.matches("\\d+")) {
                throw new IllegalArgumentException("target must be numeric");
            }
            long projectId = Long.parseLong(projectText);
            long userId = Long.parseLong(userText);
            if (projectId <= 0 || userId <= 0) {
                throw new IllegalArgumentException("target must be positive");
            }
            targets.add(projectId + ":" + userId);
        }
        return targets;
    }
}

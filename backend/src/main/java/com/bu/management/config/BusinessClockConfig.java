package com.bu.management.config;

import java.time.Clock;
import java.time.ZoneId;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 业务时间口径：夜间批与晨报分发一律按上海时间判断，不跟随宿主 JVM 默认时区。
 *
 * <p>单独提供可替换的 {@link Clock}，测试可以用固定时刻复现 22:00、跨午夜、
 * 周六凌晨承接周五和周一凌晨遇到陈旧触发等场景。
 */
@Configuration
public class BusinessClockConfig {

    /** 合拍业务时区。 */
    public static final ZoneId BUSINESS_ZONE = ZoneId.of("Asia/Shanghai");

    @Bean
    public Clock businessClock() {
        return Clock.system(BUSINESS_ZONE);
    }
}

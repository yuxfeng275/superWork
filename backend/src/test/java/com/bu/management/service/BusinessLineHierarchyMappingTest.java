package com.bu.management.service;

import static org.assertj.core.api.Assertions.assertThat;
import org.junit.jupiter.api.Test;

/** 守卫测试：只允许精确映射本 BU 四条工时业务线，禁止把其他 BU 的定制/精准线错绑进来。 */
class BusinessLineHierarchyMappingTest {
    @Test
    void mapsOnlyExactBuLinesAndRejectsOtherBuLines() {
        assertThat(BusinessLineProfitService.hierarchyBusinessLineName("全域-全渠道-会员通"))
                .isEqualTo("会员通");
        assertThat(BusinessLineProfitService.hierarchyBusinessLineName("全域-全渠道-全域云鹿Saas"))
                .isEqualTo("全渠道云鹿SAAS");
        assertThat(BusinessLineProfitService.hierarchyBusinessLineName("全域-全渠道-全域云鹿定制"))
                .isEqualTo("全渠道云鹿定制");
        assertThat(BusinessLineProfitService.hierarchyBusinessLineName("全域-全渠道-全域私域精准"))
                .isEqualTo("全域精准");

        // 其他 BU 业务线必须返回 null，严禁污染本 BU 利润
        assertThat(BusinessLineProfitService.hierarchyBusinessLineName("定制-品类定制-品类定制"))
                .isNull();
        assertThat(BusinessLineProfitService.hierarchyBusinessLineName("定制-品牌定制-场景营销定制"))
                .isNull();
        assertThat(BusinessLineProfitService.hierarchyBusinessLineName("全域-数据-数据定制"))
                .isNull();
        assertThat(BusinessLineProfitService.hierarchyBusinessLineName("精准-私域精准-京东私域-文本"))
                .isNull();
        assertThat(BusinessLineProfitService.hierarchyBusinessLineName("全域-二象限-私域精准"))
                .isNull();
        assertThat(BusinessLineProfitService.hierarchyBusinessLineName("软件-工具-订阅"))
                .isNull();
    }
}

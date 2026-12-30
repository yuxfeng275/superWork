package com.bu.management.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.bu.management.entity.AiRun;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import lombok.Data;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

/** 编排内核：AiRun */
@Mapper
public interface AiRunMapper extends BaseMapper<AiRun> {

    /** 夜间写边界：与领取更新共用同一 run 行锁排序。 */
    @Select("SELECT * FROM ai_run WHERE id = #{id} FOR UPDATE")
    AiRun selectByIdForUpdate(@Param("id") Long id);

    /** 审批已落、但进程在续跑前崩溃的夜间 run：只返回有已批准闸门的等待记录。 */
    @Select("""
            SELECT DISTINCT r.* FROM ai_run r
            JOIN ai_gate g ON g.run_id = r.id
            WHERE r.kind = 'NIGHT_BATCH'
              AND r.status = 'WAITING_HUMAN'
              AND g.status = 'APPROVED'
            ORDER BY r.id
            LIMIT #{limit} OFFSET #{offset}
            """)
    List<AiRun> selectApprovedWaitingRuns(@Param("limit") int limit,
                                          @Param("offset") int offset);

    /** 运行面列表：准入条件先于 ORDER BY / LIMIT 生效。 */
    List<AiRun> selectVisibleRuns(@Param("userId") Long userId,
                                  @Param("projectId") Long projectId,
                                  @Param("status") String status,
                                  @Param("kind") String kind,
                                  @Param("bizDate") LocalDate bizDate,
                                  @Param("globalAdmin") boolean globalAdmin,
                                  @Param("projectManage") boolean projectManage);

    /** 运行指标聚合行（零新表）。 */
    @Data
    class RunMetricsSummaryRow {
        private Long totalRuns;
        private Long succeededRuns;
        private Long partialRuns;
        private Long failedRuns;
        private Long cancelledRuns;
        private Long runningRuns;
        private Long waitingHumanRuns;
        private Long unknownRuns;
    }

    /** 工具调用指标聚合行（零新表）。 */
    @Data
    class InvocationMetricsRow {
        private Long totalInvocations;
        private Long unknownInvocations;
    }

    /** 运行面详情：按同一准入范围取单条，查不到即不存在或无权访问。 */
    AiRun selectVisibleRunById(@Param("id") Long id,
                               @Param("userId") Long userId,
                               @Param("globalAdmin") boolean globalAdmin,
                               @Param("projectManage") boolean projectManage);

    /** 运行指标聚合：按同一准入范围与时间窗口统计（最多取最近 10000 条防扫全表）。 */
    RunMetricsSummaryRow selectVisibleRunMetrics(@Param("userId") Long userId,
                                                 @Param("projectId") Long projectId,
                                                 @Param("since") LocalDateTime since,
                                                 @Param("globalAdmin") boolean globalAdmin,
                                                 @Param("projectManage") boolean projectManage);

    /** 运行耗时样本：仅取同时有 started_at / finished_at 且 finished_at >= started_at 的可见运行。 */
    List<AiRun> selectVisibleRunDurations(@Param("userId") Long userId,
                                          @Param("projectId") Long projectId,
                                          @Param("since") LocalDateTime since,
                                          @Param("globalAdmin") boolean globalAdmin,
                                          @Param("projectManage") boolean projectManage);

    /** 调用指标聚合：按同一可见运行集合统计总调用与未决（STARTED/UNKNOWN）调用。 */
    InvocationMetricsRow selectVisibleInvocationMetrics(@Param("userId") Long userId,
                                                        @Param("projectId") Long projectId,
                                                        @Param("since") LocalDateTime since,
                                                        @Param("globalAdmin") boolean globalAdmin,
                                                        @Param("projectManage") boolean projectManage);
}

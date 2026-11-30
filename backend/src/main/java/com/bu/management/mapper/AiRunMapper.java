package com.bu.management.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.bu.management.entity.AiRun;
import java.time.LocalDate;
import java.util.List;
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

    /** 运行面详情：按同一准入范围取单条，查不到即不存在或无权访问。 */
    AiRun selectVisibleRunById(@Param("id") Long id,
                               @Param("userId") Long userId,
                               @Param("globalAdmin") boolean globalAdmin,
                               @Param("projectManage") boolean projectManage);
}

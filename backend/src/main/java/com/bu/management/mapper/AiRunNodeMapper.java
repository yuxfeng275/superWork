package com.bu.management.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.bu.management.entity.AiRunNode;
import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

/** 编排内核：AiRunNode */
@Mapper
public interface AiRunNodeMapper extends BaseMapper<AiRunNode> {

    /** 夜间闸门/审批与领取按同一 run 行锁排序。 */
    @Select("SELECT * FROM ai_run_node WHERE id = #{id} FOR UPDATE")
    AiRunNode selectByIdForUpdate(@Param("id") Long id);

    /**
     * 顺延补发用：在节点成功标记上按 JSON 路径取核准日期，做参数化半开区间。
     *
     * <p>不能对 JSON 列的字符串形式做 LIKE：MySQL 8 取 JSON 文本时会格式化空格。
     */
    @Select("""
            SELECT * FROM ai_run_node
            WHERE node_key = 'brief'
              AND status = 'SUCCEEDED'
              AND input_json IS NOT NULL
              AND JSON_UNQUOTE(JSON_EXTRACT(input_json, '$.briefDate')) >= #{start}
              AND JSON_UNQUOTE(JSON_EXTRACT(input_json, '$.briefDate')) < #{end}
            """)
    List<AiRunNode> selectNightBriefNodesBetween(@Param("start") String start,
                                                 @Param("end") String end);
}

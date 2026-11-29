package com.bu.management.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.bu.management.entity.AiBrief;
import java.time.LocalDate;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

/**
 * 每人每日晨报。
 *
 * <p>{@code FOR UPDATE} 当前读只给夜间受保护写入使用：MySQL REPEATABLE READ 下，
 * 唯一键冲突后同事务普通查询仍可能读到旧快照，必须用当前读确认赢家行。
 */
@Mapper
public interface AiBriefMapper extends BaseMapper<AiBrief> {

    @Select("SELECT * FROM ai_brief WHERE user_id = #{userId} "
            + "AND project_id = #{projectId} AND brief_date = #{briefDate} FOR UPDATE")
    AiBrief selectByUniqueForUpdate(@Param("userId") Long userId,
                                    @Param("projectId") Long projectId,
                                    @Param("briefDate") LocalDate briefDate);

    @Select("SELECT * FROM ai_brief WHERE id = #{id} FOR UPDATE")
    AiBrief selectByIdForUpdate(@Param("id") Long id);
}

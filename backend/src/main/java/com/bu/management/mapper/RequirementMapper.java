package com.bu.management.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.bu.management.entity.Requirement;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

/**
 * 需求 Mapper
 *
 * @author BU Team
 * @since 2026-04-02
 */
@Mapper
public interface RequirementMapper extends BaseMapper<Requirement> {

    @Select("SELECT * FROM requirement WHERE id = #{id} FOR UPDATE")
    Requirement selectByIdForUpdate(@Param("id") Long id);
}

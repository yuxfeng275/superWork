package com.bu.management.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.bu.management.entity.Project;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

/**
 * 项目 Mapper
 *
 * @author BU Team
 * @since 2026-04-02
 */
@Mapper
public interface ProjectMapper extends BaseMapper<Project> {

    /** 上传临界区：锁住项目行，串行化同一项目的文件写入与授权读取。 */
    @Select("SELECT * FROM project WHERE id = #{id} FOR UPDATE")
    Project selectByIdForUpdate(@Param("id") Long id);
}

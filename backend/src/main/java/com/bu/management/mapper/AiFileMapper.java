package com.bu.management.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.bu.management.entity.AiFile;
import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

/** 统一空间的文件元数据 */
@Mapper
public interface AiFileMapper extends BaseMapper<AiFile> {

    /**
     * 项目文件列表：项目 + 文件可见性 + 全部关联文件事实（canonical/合法 legacy）都在 SQL 内，
     * 先完成过滤再 LIMIT。任一关联事实更窄（OWNER/PRIVATE_COMPANY/未知）都会排除对应文件。
     *
     * <p>{@code includePrivateCompany} 只由 {@code ProjectFactPolicy#canSeePrivateCompanyFile}
     * 判定；普通成员即使同项目，也看不到别人的 PRIVATE_COMPANY 文件。
     */
    @Select("""
            <script>
            SELECT f.*
            FROM ai_file f
            WHERE f.project_id = #{projectId}
              AND f.deleted_at IS NULL
              AND (
                f.visibility IS NULL
                OR TRIM(f.visibility) = ''
                OR UPPER(TRIM(f.visibility)) = 'PROJECT'
                OR (UPPER(TRIM(f.visibility)) = 'OWNER' AND f.owner_user_id = #{userId})
                <choose>
                  <when test="includePrivateCompany">
                    OR UPPER(TRIM(f.visibility)) = 'PRIVATE_COMPANY'
                  </when>
                  <otherwise>
                    OR (UPPER(TRIM(f.visibility)) = 'PRIVATE_COMPANY'
                      AND f.owner_user_id = #{userId})
                  </otherwise>
                </choose>
              )
              AND NOT EXISTS (
                SELECT 1
                FROM project_fact pf
                WHERE pf.source_type = 'FILE_UPLOAD'
                  AND pf.project_id = f.project_id
                  AND (
                    pf.source_ref = CONCAT('file:', f.id)
                    OR pf.source_ref = CONCAT('file:', f.project_id, ':', f.sha256)
                  )
                  AND (
                    (UPPER(TRIM(pf.visibility)) = 'OWNER'
                      AND (pf.actor_id IS NULL OR pf.actor_id != #{userId}))
                    <if test="!includePrivateCompany">
                      OR (UPPER(TRIM(pf.visibility)) = 'PRIVATE_COMPANY'
                        AND (pf.actor_id IS NULL OR pf.actor_id != #{userId}))
                    </if>
                    OR (pf.visibility IS NOT NULL
                      AND TRIM(pf.visibility) != ''
                      AND UPPER(TRIM(pf.visibility))
                        NOT IN ('PROJECT', 'OWNER', 'PRIVATE_COMPANY'))
                  )
              )
            ORDER BY f.created_at DESC, f.id DESC
            LIMIT #{limit}
            </script>
            """)
    List<AiFile> selectVisibleByProject(@Param("projectId") Long projectId,
                                        @Param("userId") Long userId,
                                        @Param("includePrivateCompany") boolean includePrivateCompany,
                                        @Param("limit") int limit);
}

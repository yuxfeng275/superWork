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
                OR OCTET_LENGTH(TRIM(f.visibility)) = 0
                OR (OCTET_LENGTH(TRIM(f.visibility)) = 7
                  AND CAST(UPPER(TRIM(f.visibility)) AS BINARY(64))
                    = CAST('PROJECT' AS BINARY(64)))
                OR (OCTET_LENGTH(TRIM(f.visibility)) = 5
                  AND CAST(UPPER(TRIM(f.visibility)) AS BINARY(64))
                    = CAST('OWNER' AS BINARY(64))
                  AND f.owner_user_id = #{userId})
                <choose>
                  <when test="includePrivateCompany">
                    OR (OCTET_LENGTH(TRIM(f.visibility)) = 15
                      AND CAST(UPPER(TRIM(f.visibility)) AS BINARY(64))
                        = CAST('PRIVATE_COMPANY' AS BINARY(64)))
                  </when>
                  <otherwise>
                    OR (OCTET_LENGTH(TRIM(f.visibility)) = 15
                      AND CAST(UPPER(TRIM(f.visibility)) AS BINARY(64))
                        = CAST('PRIVATE_COMPANY' AS BINARY(64))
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
                    (OCTET_LENGTH(TRIM(pf.visibility)) = 5
                      AND CAST(UPPER(TRIM(pf.visibility)) AS BINARY(64))
                        = CAST('OWNER' AS BINARY(64))
                      AND (pf.actor_id IS NULL OR pf.actor_id != #{userId}))
                    <if test="!includePrivateCompany">
                      OR (OCTET_LENGTH(TRIM(pf.visibility)) = 15
                        AND CAST(UPPER(TRIM(pf.visibility)) AS BINARY(64))
                          = CAST('PRIVATE_COMPANY' AS BINARY(64))
                        AND (pf.actor_id IS NULL OR pf.actor_id != #{userId}))
                    </if>
                    OR (pf.visibility IS NOT NULL
                      AND OCTET_LENGTH(TRIM(pf.visibility)) != 0
                      AND NOT (
                        (OCTET_LENGTH(TRIM(pf.visibility)) = 7
                          AND CAST(UPPER(TRIM(pf.visibility)) AS BINARY(64))
                            = CAST('PROJECT' AS BINARY(64)))
                        OR (OCTET_LENGTH(TRIM(pf.visibility)) = 5
                          AND CAST(UPPER(TRIM(pf.visibility)) AS BINARY(64))
                            = CAST('OWNER' AS BINARY(64)))
                        OR (OCTET_LENGTH(TRIM(pf.visibility)) = 15
                          AND CAST(UPPER(TRIM(pf.visibility)) AS BINARY(64))
                            = CAST('PRIVATE_COMPANY' AS BINARY(64)))
                      ))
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

    /**
     * 仅返回项目可共享（PROJECT 级）文件：要求 ai_file.visibility 为空或 PROJECT，
     * 且关联的全部 FILE_UPLOAD 事实（canonical 与 legacy）的 visibility 也全部为空或 PROJECT。
     * 用于打包进共享方案与外部编码沙箱，严防投递箱私有文件（OWNER/PRIVATE_COMPANY）元数据泄漏。
     */
    @Select("""
            SELECT f.*
            FROM ai_file f
            WHERE f.project_id = #{projectId}
              AND f.deleted_at IS NULL
              AND (
                f.visibility IS NULL
                OR OCTET_LENGTH(TRIM(f.visibility)) = 0
                OR (OCTET_LENGTH(TRIM(f.visibility)) = 7
                  AND CAST(UPPER(TRIM(f.visibility)) AS BINARY(64))
                    = CAST('PROJECT' AS BINARY(64)))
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
                  AND pf.visibility IS NOT NULL
                  AND OCTET_LENGTH(TRIM(pf.visibility)) != 0
                  AND NOT (
                    OCTET_LENGTH(TRIM(pf.visibility)) = 7
                    AND CAST(UPPER(TRIM(pf.visibility)) AS BINARY(64))
                      = CAST('PROJECT' AS BINARY(64))
                  )
              )
            ORDER BY f.created_at DESC, f.id DESC
            LIMIT #{limit}
            """)
    List<AiFile> selectProjectShareableByProject(@Param("projectId") Long projectId,
                                                 @Param("limit") int limit);
}

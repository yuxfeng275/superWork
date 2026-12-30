package com.bu.management.mapper;

import java.time.LocalDateTime;
import java.util.List;
import lombok.Data;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

/**
 * 项目空间轻量聚合查询：一次按项目分组统计，避免列表页 N+1 查库，
 * 并严格对齐 {@link com.bu.management.service.ProjectFactPolicy} 与
 * {@link com.bu.management.orchestration.ProjectContextPackager} 的可见性与拦截口径。
 */
@Mapper
public interface ProjectSpaceMapper {

    /** 通用按项目聚合计数行。 */
    @Data
    class ProjectCountRow {
        private Long projectId;
        private Long cnt;
    }

    /**
     * 按项目统计当前用户可见事实数（对齐 ProjectFactPolicy 口径，含 FILE_UPLOAD 关联文件与兄弟事实交集）：
     * <ul>
     *   <li>非文件事实：PROJECT / 空值 / PRIVATE_COMPANY（调用方已通过项目准入）及本人 OWNER；</li>
     *   <li>FILE_UPLOAD 事实：额外排除关联 ai_file 已删或非 PROJECT（非本人）、以及同文件受限兄弟事实。</li>
     * </ul>
     */
    @Select("""
            <script>
            SELECT pf.project_id AS projectId, COUNT(*) AS cnt
            FROM project_fact pf
            WHERE
              <choose>
                <when test="projectIds == null or projectIds.isEmpty()">1 = 0</when>
                <otherwise>
                  pf.project_id IN
                  <foreach collection="projectIds" item="pid" open="(" separator="," close=")">
                    #{pid}
                  </foreach>
                </otherwise>
              </choose>
              AND (
                (
                  (pf.source_type IS NULL OR pf.source_type != 'FILE_UPLOAD')
                  AND (
                    pf.visibility IS NULL
                    OR TRIM(pf.visibility) = ''
                    OR UPPER(TRIM(pf.visibility)) IN ('PROJECT', 'PRIVATE_COMPANY')
                    OR (UPPER(TRIM(pf.visibility)) = 'OWNER' AND pf.actor_id = #{userId})
                  )
                )
                OR (
                  pf.source_type = 'FILE_UPLOAD'
                  AND (
                    pf.visibility IS NULL
                    OR TRIM(pf.visibility) = ''
                    OR UPPER(TRIM(pf.visibility)) = 'PROJECT'
                    OR (UPPER(TRIM(pf.visibility)) IN ('OWNER', 'PRIVATE_COMPANY') AND pf.actor_id = #{userId})
                  )
                  AND NOT EXISTS (
                    SELECT 1
                    FROM ai_file f
                    WHERE f.project_id = pf.project_id
                      AND (
                        pf.source_ref = CONCAT('file:', f.id)
                        OR pf.source_ref = CONCAT('file:', f.project_id, ':', f.sha256)
                      )
                      AND (
                        f.deleted_at IS NOT NULL
                        OR (
                          f.visibility IS NOT NULL
                          AND TRIM(f.visibility) != ''
                          AND UPPER(TRIM(f.visibility)) != 'PROJECT'
                          AND (f.owner_user_id IS NULL OR f.owner_user_id != #{userId})
                        )
                      )
                  )
                  AND NOT EXISTS (
                    SELECT 1
                    FROM project_fact sib
                    WHERE sib.project_id = pf.project_id
                      AND sib.source_type = 'FILE_UPLOAD'
                      AND (
                        sib.source_ref = pf.source_ref
                        OR EXISTS (
                          SELECT 1
                          FROM ai_file f2
                          WHERE f2.project_id = pf.project_id
                            AND f2.deleted_at IS NULL
                            AND (
                              pf.source_ref = CONCAT('file:', f2.id)
                              OR pf.source_ref = CONCAT('file:', f2.project_id, ':', f2.sha256)
                            )
                            AND (
                              sib.source_ref = CONCAT('file:', f2.id)
                              OR sib.source_ref = CONCAT('file:', f2.project_id, ':', f2.sha256)
                            )
                        )
                      )
                      AND sib.visibility IS NOT NULL
                      AND TRIM(sib.visibility) != ''
                      AND UPPER(TRIM(sib.visibility)) != 'PROJECT'
                      AND (sib.actor_id IS NULL OR sib.actor_id != #{userId})
                  )
                )
              )
              <if test="since != null">
                AND COALESCE(pf.created_at, pf.happened_at) &gt;= #{since}
              </if>
            GROUP BY pf.project_id
            </script>
            """)
    List<ProjectCountRow> countVisibleFactsByProject(@Param("projectIds") List<Long> projectIds,
                                                     @Param("userId") Long userId,
                                                     @Param("since") LocalDateTime since);

    /**
     * 按项目统计可共享（PROJECT 级）文件数，双重过滤文件本体与关联 FILE_UPLOAD 事实。
     */
    @Select("""
            <script>
            SELECT f.project_id AS projectId, COUNT(*) AS cnt
            FROM ai_file f
            WHERE
              <choose>
                <when test="projectIds == null or projectIds.isEmpty()">1 = 0</when>
                <otherwise>
                  f.project_id IN
                  <foreach collection="projectIds" item="pid" open="(" separator="," close=")">
                    #{pid}
                  </foreach>
                </otherwise>
              </choose>
              AND f.deleted_at IS NULL
              AND (
                f.visibility IS NULL
                OR TRIM(f.visibility) = ''
                OR UPPER(TRIM(f.visibility)) = 'PROJECT'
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
                  AND TRIM(pf.visibility) != ''
                  AND UPPER(TRIM(pf.visibility)) != 'PROJECT'
              )
            GROUP BY f.project_id
            </script>
            """)
    List<ProjectCountRow> countShareableFilesByProject(@Param("projectIds") List<Long> projectIds);

    /** 按项目统计启用中的代码仓数量。 */
    @Select("""
            <script>
            SELECT project_id AS projectId, COUNT(*) AS cnt
            FROM project_git_repo
            WHERE
              <choose>
                <when test="projectIds == null or projectIds.isEmpty()">1 = 0</when>
                <otherwise>
                  project_id IN
                  <foreach collection="projectIds" item="pid" open="(" separator="," close=")">
                    #{pid}
                  </foreach>
                </otherwise>
              </choose>
              AND enabled = 1
            GROUP BY project_id
            </script>
            """)
    List<ProjectCountRow> countEnabledReposByProject(@Param("projectIds") List<Long> projectIds);

    /** 按项目统计待评审（IN_REVIEW）制品数量。 */
    @Select("""
            <script>
            SELECT project_id AS projectId, COUNT(*) AS cnt
            FROM ai_artifact
            WHERE
              <choose>
                <when test="projectIds == null or projectIds.isEmpty()">1 = 0</when>
                <otherwise>
                  project_id IN
                  <foreach collection="projectIds" item="pid" open="(" separator="," close=")">
                    #{pid}
                  </foreach>
                </otherwise>
              </choose>
              AND status = 'IN_REVIEW'
            GROUP BY project_id
            </script>
            """)
    List<ProjectCountRow> countArtifactsInReviewByProject(@Param("projectIds") List<Long> projectIds);

    /** 按项目统计活跃中的 AI 运行数量。 */
    @Select("""
            <script>
            SELECT project_id AS projectId, COUNT(*) AS cnt
            FROM ai_run
            WHERE
              <choose>
                <when test="projectIds == null or projectIds.isEmpty()">1 = 0</when>
                <otherwise>
                  project_id IN
                  <foreach collection="projectIds" item="pid" open="(" separator="," close=")">
                    #{pid}
                  </foreach>
                </otherwise>
              </choose>
              AND status IN ('PENDING', 'QUEUED', 'RUNNING', 'WAITING_HUMAN')
            GROUP BY project_id
            </script>
            """)
    List<ProjectCountRow> countActiveRunsByProject(@Param("projectIds") List<Long> projectIds);

    /**
     * 统计单项目内因受限可见性而被上下文打包拦截的事实条数（脱敏计数），
     * 含本体非 PROJECT 以及 FILE_UPLOAD 关联未删受限 ai_file 或同文件受限兄弟事实。
     */
    @Select("""
            SELECT COUNT(*)
            FROM project_fact pf
            WHERE pf.project_id = #{projectId}
              AND (
                (
                  pf.visibility IS NOT NULL
                  AND TRIM(pf.visibility) != ''
                  AND UPPER(TRIM(pf.visibility)) != 'PROJECT'
                )
                OR (
                  pf.source_type = 'FILE_UPLOAD'
                  AND (
                    EXISTS (
                      SELECT 1
                      FROM ai_file f
                      WHERE f.project_id = pf.project_id
                        AND f.deleted_at IS NULL
                        AND (
                          pf.source_ref = CONCAT('file:', f.id)
                          OR pf.source_ref = CONCAT('file:', f.project_id, ':', f.sha256)
                        )
                        AND f.visibility IS NOT NULL
                        AND TRIM(f.visibility) != ''
                        AND UPPER(TRIM(f.visibility)) != 'PROJECT'
                    )
                    OR EXISTS (
                      SELECT 1
                      FROM ai_file f
                      JOIN project_fact sib
                        ON sib.project_id = f.project_id
                       AND sib.source_type = 'FILE_UPLOAD'
                       AND (
                         sib.source_ref = CONCAT('file:', f.id)
                         OR sib.source_ref = CONCAT('file:', f.project_id, ':', f.sha256)
                       )
                      WHERE f.project_id = pf.project_id
                        AND f.deleted_at IS NULL
                        AND (
                          pf.source_ref = CONCAT('file:', f.id)
                          OR pf.source_ref = CONCAT('file:', f.project_id, ':', f.sha256)
                        )
                        AND sib.visibility IS NOT NULL
                        AND TRIM(sib.visibility) != ''
                        AND UPPER(TRIM(sib.visibility)) != 'PROJECT'
                    )
                  )
                )
              )
            """)
    Long countBlockedFacts(@Param("projectId") Long projectId);

    /** 统计单项目内因受限可见性（本体或关联 FILE_UPLOAD 事实非 PROJECT）而被拦截的文件数（脱敏计数）。 */
    @Select("""
            SELECT COUNT(*)
            FROM ai_file f
            WHERE f.project_id = #{projectId}
              AND f.deleted_at IS NULL
              AND (
                (f.visibility IS NOT NULL
                  AND TRIM(f.visibility) != ''
                  AND UPPER(TRIM(f.visibility)) != 'PROJECT')
                OR EXISTS (
                  SELECT 1
                  FROM project_fact pf
                  WHERE pf.source_type = 'FILE_UPLOAD'
                    AND pf.project_id = f.project_id
                    AND (
                      pf.source_ref = CONCAT('file:', f.id)
                      OR pf.source_ref = CONCAT('file:', f.project_id, ':', f.sha256)
                    )
                    AND pf.visibility IS NOT NULL
                    AND TRIM(pf.visibility) != ''
                    AND UPPER(TRIM(pf.visibility)) != 'PROJECT'
                )
              )
            """)
    Long countBlockedFiles(@Param("projectId") Long projectId);
}

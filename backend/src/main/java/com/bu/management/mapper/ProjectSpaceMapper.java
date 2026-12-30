package com.bu.management.mapper;

import java.time.LocalDateTime;
import java.util.List;
import lombok.Data;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

/**
 * 项目空间轻量聚合查询：一次按项目分组统计，避免列表页 N+1 查库，
 * 并严格隔离他人私有/机密事实与文件计数。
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
     * 按项目统计当前用户可见或 PROJECT 级事实数（不计他人 OWNER / PRIVATE_COMPANY，防计数泄露）。
     */
    @Select("""
            <script>
            SELECT project_id AS projectId, COUNT(*) AS cnt
            FROM project_fact
            WHERE project_id IN
              <foreach collection="projectIds" item="pid" open="(" separator="," close=")">
                #{pid}
              </foreach>
              AND (
                visibility IS NULL
                OR TRIM(visibility) = ''
                OR UPPER(TRIM(visibility)) = 'PROJECT'
                OR actor_id = #{userId}
              )
              <if test="since != null">
                AND COALESCE(created_at, happened_at) &gt;= #{since}
              </if>
            GROUP BY project_id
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
            WHERE f.project_id IN
              <foreach collection="projectIds" item="pid" open="(" separator="," close=")">
                #{pid}
              </foreach>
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
            WHERE project_id IN
              <foreach collection="projectIds" item="pid" open="(" separator="," close=")">
                #{pid}
              </foreach>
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
            WHERE project_id IN
              <foreach collection="projectIds" item="pid" open="(" separator="," close=")">
                #{pid}
              </foreach>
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
            WHERE project_id IN
              <foreach collection="projectIds" item="pid" open="(" separator="," close=")">
                #{pid}
              </foreach>
              AND status IN ('PENDING', 'QUEUED', 'RUNNING', 'WAITING_HUMAN')
            GROUP BY project_id
            </script>
            """)
    List<ProjectCountRow> countActiveRunsByProject(@Param("projectIds") List<Long> projectIds);

    /** 统计单项目内因受限可见性（非 PROJECT）而被上下文打包拦截的事实条数（脱敏计数）。 */
    @Select("""
            SELECT COUNT(*)
            FROM project_fact
            WHERE project_id = #{projectId}
              AND visibility IS NOT NULL
              AND TRIM(visibility) != ''
              AND UPPER(TRIM(visibility)) != 'PROJECT'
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

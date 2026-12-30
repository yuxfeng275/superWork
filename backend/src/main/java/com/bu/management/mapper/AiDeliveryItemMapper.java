package com.bu.management.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.bu.management.entity.AiDeliveryItem;
import java.util.List;
import lombok.Data;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

/**
 * 需求交付工作台 Mapper：严禁 {@code ${}} 拼接，所有 IN 查询均含空集合保护，
 * LIKE 检索统一使用 {@code ESCAPE '!'} 兼容 H2 与 MySQL 8。
 */
@Mapper
public interface AiDeliveryItemMapper extends BaseMapper<AiDeliveryItem> {

    /** 阶段计数行。 */
    @Data
    class StageCountRow {
        private String stage;
        private Long cnt;
    }

    /** 按可访问项目范围分页检索交付事项。 */
    @Select("""
            <script>
            SELECT *
            FROM ai_delivery_item d
            WHERE
              <choose>
                <when test="projectIds == null or projectIds.isEmpty()">1 = 0</when>
                <otherwise>
                  d.project_id IN
                  <foreach collection="projectIds" item="pid" open="(" separator="," close=")">
                    #{pid}
                  </foreach>
                </otherwise>
              </choose>
              <if test="projectId != null">
                AND d.project_id = #{projectId}
              </if>
              <if test="stage != null and stage != ''">
                AND d.stage = #{stage}
              </if>
              <if test="templateCode != null and templateCode != ''">
                AND d.template_code = #{templateCode}
              </if>
              <if test="keywordPattern != null and keywordPattern != ''">
                AND (
                  LOWER(d.title) LIKE #{keywordPattern} ESCAPE '!'
                  OR LOWER(d.item_no) LIKE #{keywordPattern} ESCAPE '!'
                  OR (d.description IS NOT NULL AND LOWER(d.description) LIKE #{keywordPattern} ESCAPE '!')
                )
              </if>
            ORDER BY d.updated_at DESC, d.id DESC
            LIMIT #{limit} OFFSET #{offset}
            </script>
            """)
    List<AiDeliveryItem> searchAccessible(
            @Param("projectIds") List<Long> projectIds,
            @Param("projectId") Long projectId,
            @Param("stage") String stage,
            @Param("templateCode") String templateCode,
            @Param("keywordPattern") String keywordPattern,
            @Param("limit") int limit,
            @Param("offset") int offset);

    /** 统计符合条件的交付事项总数。 */
    @Select("""
            <script>
            SELECT COUNT(*)
            FROM ai_delivery_item d
            WHERE
              <choose>
                <when test="projectIds == null or projectIds.isEmpty()">1 = 0</when>
                <otherwise>
                  d.project_id IN
                  <foreach collection="projectIds" item="pid" open="(" separator="," close=")">
                    #{pid}
                  </foreach>
                </otherwise>
              </choose>
              <if test="projectId != null">
                AND d.project_id = #{projectId}
              </if>
              <if test="stage != null and stage != ''">
                AND d.stage = #{stage}
              </if>
              <if test="templateCode != null and templateCode != ''">
                AND d.template_code = #{templateCode}
              </if>
              <if test="keywordPattern != null and keywordPattern != ''">
                AND (
                  LOWER(d.title) LIKE #{keywordPattern} ESCAPE '!'
                  OR LOWER(d.item_no) LIKE #{keywordPattern} ESCAPE '!'
                  OR (d.description IS NOT NULL AND LOWER(d.description) LIKE #{keywordPattern} ESCAPE '!')
                )
              </if>
            </script>
            """)
    long countAccessible(
            @Param("projectIds") List<Long> projectIds,
            @Param("projectId") Long projectId,
            @Param("stage") String stage,
            @Param("templateCode") String templateCode,
            @Param("keywordPattern") String keywordPattern);

    /** 按阶段汇总可访问项目范围内的交付单数量（KPI 用）。 */
    @Select("""
            <script>
            SELECT d.stage AS stage, COUNT(*) AS cnt
            FROM ai_delivery_item d
            WHERE
              <choose>
                <when test="projectIds == null or projectIds.isEmpty()">1 = 0</when>
                <otherwise>
                  d.project_id IN
                  <foreach collection="projectIds" item="pid" open="(" separator="," close=")">
                    #{pid}
                  </foreach>
                </otherwise>
              </choose>
              <if test="projectId != null">
                AND d.project_id = #{projectId}
              </if>
            GROUP BY d.stage
            </script>
            """)
    List<StageCountRow> countByStage(
            @Param("projectIds") List<Long> projectIds,
            @Param("projectId") Long projectId);

    /** 查询当前执行中且关联运行/节点/调用存在 UNKNOWN 或未结束 STARTED 状态的交付单 ID 集合。 */
    @Select("""
            <script>
            SELECT DISTINCT d.id
            FROM ai_delivery_item d
            WHERE
              <choose>
                <when test="projectIds == null or projectIds.isEmpty()">1 = 0</when>
                <otherwise>
                  d.project_id IN
                  <foreach collection="projectIds" item="pid" open="(" separator="," close=")">
                    #{pid}
                  </foreach>
                </otherwise>
              </choose>
              <if test="projectId != null">
                AND d.project_id = #{projectId}
              </if>
              AND d.stage = 'EXECUTING'
              AND d.current_run_id IS NOT NULL
              AND (
                EXISTS (
                  SELECT 1 FROM ai_run r
                  WHERE r.id = d.current_run_id AND r.status = 'UNKNOWN'
                )
                OR EXISTS (
                  SELECT 1 FROM ai_run_node n
                  WHERE n.run_id = d.current_run_id AND n.status = 'UNKNOWN'
                )
                OR EXISTS (
                  SELECT 1 FROM ai_invocation inv
                  WHERE inv.run_id = d.current_run_id AND inv.status IN ('UNKNOWN', 'STARTED')
                )
              )
            </script>
            """)
    List<Long> findUnknownItemIds(
            @Param("projectIds") List<Long> projectIds,
            @Param("projectId") Long projectId);

    /** 查询当前最大主键 ID（用于生成人类可读的 DEL-0001 编号起点）。 */
    @Select("SELECT COALESCE(MAX(id), 0) FROM ai_delivery_item")
    long selectMaxId();
}

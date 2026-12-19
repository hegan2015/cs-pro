package com.qoder.cs.core.ticket;

import com.qoder.cs.facade.dto.RatingDTO;
import org.apache.ibatis.annotations.*;

@Mapper
public interface RatingMapper {

    @Insert("INSERT INTO cs_rating(target_type, target_id, score, comment, created_at) " +
            "VALUES(#{targetType}, #{targetId}, #{score}, #{comment}, #{createdAt})")
    int insert(RatingDTO rating);

    @Select("SELECT * FROM cs_rating WHERE target_type = #{targetType} AND target_id = #{targetId}")
    RatingDTO select(@Param("targetType") String targetType, @Param("targetId") String targetId);

    @Select("SELECT COUNT(*) FROM cs_rating WHERE target_type = #{targetType}")
    long countByType(@Param("targetType") String targetType);

    @Select("SELECT COALESCE(AVG(score), 0) FROM cs_rating WHERE target_type = #{targetType}")
    double avgByType(@Param("targetType") String targetType);

    @Select("SELECT COUNT(*) FROM cs_rating WHERE target_type = #{targetType} AND score <= 2")
    long lowCountByType(@Param("targetType") String targetType);

    @Select("SELECT COUNT(*) FROM cs_rating r JOIN cs_message m ON r.target_id = m.id " +
            "WHERE r.target_type = 'MESSAGE' AND m.session_id = #{sessionId} AND r.score <= 2")
    long lowMessageCountBySession(@Param("sessionId") String sessionId);

    // ---- 批量版（坏例队列一次取多会话，避免逐会话 N+1） ----

    @Select("<script>SELECT * FROM cs_rating WHERE target_type = #{targetType} AND target_id IN " +
            "<foreach item='id' collection='ids' open='(' separator=',' close=')'>#{id}</foreach></script>")
    java.util.List<RatingDTO> selectByTargets(@Param("targetType") String targetType,
                                              @Param("ids") java.util.List<String> ids);

    @Select("<script>SELECT m.session_id AS session_id, COUNT(*) AS cnt FROM cs_rating r " +
            "JOIN cs_message m ON r.target_id = m.id " +
            "WHERE r.target_type = 'MESSAGE' AND r.score &lt;= 2 AND m.session_id IN " +
            "<foreach item='id' collection='ids' open='(' separator=',' close=')'>#{id}</foreach> " +
            "GROUP BY m.session_id</script>")
    java.util.List<java.util.Map<String, Object>> lowMessageCountBySessions(@Param("ids") java.util.List<String> ids);
}
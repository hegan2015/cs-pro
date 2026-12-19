package com.qoder.cs.core.chat;

import com.qoder.cs.facade.dto.MessageDTO;
import org.apache.ibatis.annotations.*;

import java.util.List;

@Mapper
public interface MessageMapper {


    @Insert("INSERT INTO cs_message(id, session_id, role, content, tool_name, tool_result, kb_refs, ticket_draft, tool_trace, attachments, quality_flags, latency_ms, tokens, created_at) " +
            "VALUES(#{id}, #{sessionId}, #{role}, #{content}, #{toolName}, #{toolResult}, #{kbRefs}, #{ticketDraft}, #{toolTrace}, #{attachments}, #{qualityFlags}, #{latencyMs}, #{tokens}, #{createdAt})")
    int insert(MessageDTO message);

    @Select("SELECT * FROM cs_message WHERE id = #{id}")
    MessageDTO selectById(@Param("id") String id);

    @Select("SELECT * FROM cs_message WHERE session_id = #{sessionId} ORDER BY created_at, id")
    List<MessageDTO> selectBySession(@Param("sessionId") String sessionId);

    @Select("SELECT * FROM cs_message WHERE session_id = #{sessionId} AND role IN ('USER','BOT') ORDER BY created_at DESC, id DESC LIMIT #{limit}")
    List<MessageDTO> recentDialog(@Param("sessionId") String sessionId, @Param("limit") int limit);

    /** 批量版最近对话：每个会话各取最近 limit 条（新→旧），窗口函数一次取回，替代逐会话查询。 */
    @Select("<script>SELECT * FROM (SELECT m.*, " +
            "ROW_NUMBER() OVER (PARTITION BY m.session_id ORDER BY m.created_at DESC, m.id DESC) AS rn " +
            "FROM cs_message m WHERE m.session_id IN " +
            "<foreach item='id' collection='ids' open='(' separator=',' close=')'>#{id}</foreach> " +
            "AND m.role IN ('USER','BOT')) t WHERE t.rn &lt;= #{limit} ORDER BY t.session_id, t.rn</script>")
    List<MessageDTO> recentDialogBySessions(@Param("ids") List<String> ids, @Param("limit") int limit);

    @Select("SELECT COUNT(*) FROM cs_message WHERE session_id = #{sessionId} AND role = 'USER' AND created_at >= #{dayStart}")
    int countUserToday(@Param("sessionId") String sessionId, @Param("dayStart") long dayStart);

    @Select("SELECT COUNT(*) FROM cs_message")
    long countAll();

    @Select("SELECT COUNT(*) FROM cs_message WHERE created_at >= #{from} AND created_at < #{to}")
    long countBetween(@Param("from") long from, @Param("to") long to);

    @Select("SELECT COUNT(*) FROM cs_message WHERE role = 'BOT'")
    long countBot();

    @Select("SELECT COUNT(*) FROM cs_message WHERE role = 'BOT' AND quality_flags LIKE CONCAT('%', #{flag}, '%')")
    long countBotByQualityFlag(@Param("flag") String flag);

    @Select("SELECT * FROM cs_message WHERE session_id = #{sessionId} AND quality_flags IS NOT NULL ORDER BY created_at DESC, id DESC LIMIT #{limit}")
    List<MessageDTO> flaggedBots(@Param("sessionId") String sessionId, @Param("limit") int limit);
}
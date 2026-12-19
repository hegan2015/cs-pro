package com.qoder.cs.core.chat;

import com.qoder.cs.facade.dto.SessionMemoryDTO;
import org.apache.ibatis.annotations.*;

import java.util.List;

@Mapper
public interface SessionMemoryMapper {

    @Insert("INSERT INTO cs_session_memory(id, scope_key, user_id, tenant_code, kind, content, created_at, updated_at) " +
            "VALUES(#{id}, #{scopeKey}, #{userId}, #{tenantCode}, #{kind}, #{content}, #{createdAt}, #{updatedAt})")
    int insert(SessionMemoryDTO memory);

    @Select("SELECT * FROM cs_session_memory WHERE scope_key = #{scopeKey} AND kind = #{kind}")
    SessionMemoryDTO select(@Param("scopeKey") String scopeKey, @Param("kind") String kind);

    @Update("UPDATE cs_session_memory SET content = #{content}, updated_at = #{updatedAt} " +
            "WHERE scope_key = #{scopeKey} AND kind = #{kind}")
    int update(@Param("scopeKey") String scopeKey, @Param("kind") String kind,
               @Param("content") String content, @Param("updatedAt") long updatedAt);

    @Select("SELECT * FROM cs_session_memory WHERE scope_key = #{scopeKey} ORDER BY kind")
    List<SessionMemoryDTO> selectByScope(@Param("scopeKey") String scopeKey);
}

package com.qoder.cs.core.support;

import org.apache.ibatis.annotations.*;

@Mapper
public interface TaskLockMapper {

    @Insert("INSERT INTO cs_task_lock(name, owner, expire_at) VALUES(#{name}, #{owner}, #{expireAt})")
    int insert(@Param("name") String name, @Param("owner") String owner, @Param("expireAt") long expireAt);

    @Update("UPDATE cs_task_lock SET owner = #{owner}, expire_at = #{expireAt} WHERE name = #{name} AND expire_at < #{now}")
    int takeover(@Param("name") String name, @Param("owner") String owner,
                 @Param("expireAt") long expireAt, @Param("now") long now);

    @Delete("DELETE FROM cs_task_lock WHERE name = #{name} AND owner = #{owner}")
    int release(@Param("name") String name, @Param("owner") String owner);
}

package com.agentflow.workflow.execution;

import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface ProjectorCursorMapper {

    @Select("SELECT last_seq FROM projector_cursor WHERE projector = #{projector}")
    Long findLastSeq(@Param("projector") String projector);

    /** 首次初始化 + 更新；事务内调用。AF-07：projector key 含 space 维度，分片部署时各自独立。 */
    @Insert("INSERT INTO projector_cursor (projector, last_seq) VALUES (#{projector}, #{seq})"
            + " ON DUPLICATE KEY UPDATE last_seq = GREATEST(last_seq, VALUES(last_seq))")
    int upsert(@Param("projector") String projector, @Param("seq") long seq);
}

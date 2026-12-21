package com.agentflow.audit.repo;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

/** 账号状态与 token_epoch 查询（AF4-03）：audit-service 管理员鉴权使用。 */
@Mapper
public interface AccountStateMapper {

    @Select("SELECT status, token_epoch AS tokenEpoch FROM app_user"
            + " WHERE id = #{id} AND deleted_at IS NULL")
    AuthState find(@Param("id") String id);

    record AuthState(String status, int tokenEpoch) {
    }
}

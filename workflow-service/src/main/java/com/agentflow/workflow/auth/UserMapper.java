package com.agentflow.workflow.auth;

import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;
import java.util.List;

@Mapper
public interface UserMapper {

    @Select("SELECT id, email, password_hash AS passwordHash, display_name AS displayName,"
            + " platform_role AS platformRole, status, token_epoch AS tokenEpoch FROM app_user"
            + " WHERE email = #{email} AND deleted_at IS NULL")
    UserRow findByEmail(@Param("email") String email);

    @Select("SELECT id, email, password_hash AS passwordHash, display_name AS displayName,"
            + " platform_role AS platformRole, status, token_epoch AS tokenEpoch FROM app_user"
            + " WHERE id = #{id} AND deleted_at IS NULL")
    UserRow findById(@Param("id") String id);

    @Insert("INSERT INTO app_user (id, email, password_hash, display_name, platform_role)"
            + " VALUES (#{id}, #{email}, #{passwordHash}, #{displayName}, #{platformRole})")
    int insert(UserRow row);

    /** 认证过滤器的轻量查询：账号状态 + 当前令牌 epoch。 */
    @Select("SELECT status, token_epoch AS tokenEpoch FROM app_user"
            + " WHERE id = #{id} AND deleted_at IS NULL")
    AuthState findAuthState(@Param("id") String id);

    /** 令牌 epoch 自增：注销、封禁时调用，使该用户已签发的所有 access token 立即失效。 */
    @Update("UPDATE app_user SET token_epoch = token_epoch + 1 WHERE id = #{id}")
    int bumpTokenEpoch(@Param("id") String id);

    @Select("SELECT id, email, display_name AS displayName, platform_role AS platformRole,"
            + " status, token_epoch AS tokenEpoch, created_at AS createdAt FROM app_user"
            + " WHERE deleted_at IS NULL ORDER BY created_at, id")
    List<AdminUserRow> listUsers();

    @Update("UPDATE app_user SET status = #{status}"
            + " WHERE id = #{id} AND deleted_at IS NULL AND status = #{expectedFrom}")
    int transitionStatus(@Param("id") String id, @Param("status") String status,
                         @Param("expectedFrom") String expectedFrom);

    @Select("SELECT COUNT(*) FROM app_user WHERE platform_role = 'ADMIN'"
            + " AND status = 'ACTIVE' AND deleted_at IS NULL")
    int countActiveAdmins();

    record UserRow(String id, String email, String passwordHash, String displayName,
                   String platformRole, String status, int tokenEpoch) {
    }

    record AuthState(String status, int tokenEpoch) {
    }

    record AdminUserRow(String id, String email, String displayName, String platformRole,
                        String status, int tokenEpoch, java.sql.Timestamp createdAt) {
    }
}

package com.agentflow.connector.web;

import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/** 账号状态与 token_epoch 探测（AF4-03）：connector-service 侧 JWT 过滤器使用。 */
@Component
public class AccountStateProbe {

    private final JdbcTemplate jdbc;

    public AccountStateProbe(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public record State(String status, int tokenEpoch) {
    }

    /** 账号不存在/已软删时返回 null。 */
    public State find(String userId) {
        List<State> rows = jdbc.query(
                "SELECT status, token_epoch FROM app_user WHERE id = ? AND deleted_at IS NULL",
                (rs, i) -> new State(rs.getString(1), rs.getInt(2)), userId);
        return rows.isEmpty() ? null : rows.get(0);
    }
}

package com.agentflow.gateway.security;

import com.agentflow.common.error.ErrorCode;
import com.agentflow.common.web.FilterExceptionWriter;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.oauth2.core.OAuth2AuthenticationException;
import org.springframework.security.web.AuthenticationEntryPoint;

/** 401 错误体保持契约不变：缺 Bearer 为 AGT-AUTH-001，令牌无效/过期为 USR-TOKEN-001。 */
public class ProblemAuthenticationEntryPoint implements AuthenticationEntryPoint {

    @Override
    public void commence(HttpServletRequest request, HttpServletResponse response,
                         AuthenticationException authException) throws IOException {
        boolean invalidToken = authException instanceof OAuth2AuthenticationException;
        FilterExceptionWriter.write(response,
                invalidToken ? ErrorCode.USR_TOKEN_001 : ErrorCode.AGT_AUTH_001,
                invalidToken ? "token invalid or expired" : "missing bearer token");
    }
}

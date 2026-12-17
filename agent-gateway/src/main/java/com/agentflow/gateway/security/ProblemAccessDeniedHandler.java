package com.agentflow.gateway.security;

import com.agentflow.common.error.ErrorCode;
import com.agentflow.common.web.FilterExceptionWriter;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.web.access.AccessDeniedHandler;

/** 403 错误体保持契约不变：WF-FORBIDDEN-001。 */
public class ProblemAccessDeniedHandler implements AccessDeniedHandler {

    @Override
    public void handle(HttpServletRequest request, HttpServletResponse response,
                       AccessDeniedException accessDeniedException) throws IOException {
        FilterExceptionWriter.write(response, ErrorCode.WF_FORBIDDEN_001,
                "platform admin required");
    }
}

package com.agentflow.common.web;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/** 公开白名单只精确放行登录页/注册页所需入口，业务接口必须继续要求认证。 */
class PublicPathsTest {

    @Test
    void inviteRegistrationEntrypointsArePublic() {
        assertTrue(PublicPaths.isPublic("/api/v1/auth/config"));
        assertTrue(PublicPaths.isPublic("/api/v1/auth/register"));
        assertTrue(PublicPaths.isPublic("/api/v1/auth/bootstrap"));
    }

    @Test
    void authenticatedEndpointsStayProtected() {
        assertFalse(PublicPaths.isPublic("/api/v1/auth/me"));
        assertFalse(PublicPaths.isPublic("/api/v1/auth/register/extra"));
        assertFalse(PublicPaths.isPublic("/api/v1/admin/invites"));
        assertFalse(PublicPaths.isPublic("/api/v1/workflows"));
    }
}
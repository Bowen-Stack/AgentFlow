package com.agentflow.workflow.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.agentflow.common.error.BusinessException;
import com.agentflow.common.error.ErrorCode;
import com.agentflow.common.security.AuthenticatedUser;
import com.agentflow.workflow.security.JwtAuthFilter;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

/** 邀请码管理控制器：从 JWT 属性取操作者并委托服务层。 */
class InviteControllerTest {

    private final InviteService invites = mock(InviteService.class);
    private final InviteController controller = new InviteController(invites);

    private static MockHttpServletRequest requestWithUser() {
        var request = new MockHttpServletRequest("POST", "/api/v1/admin/invites");
        request.setAttribute(JwtAuthFilter.ATTR_USER,
                new AuthenticatedUser("actor-1", List.of("USER")));
        return request;
    }

    @Test
    void createPassesActorAndRequestToService() {
        var created = new InviteService.InviteCreateResult("inv-1", "AF-CODE", "AF-CODE-****-CODE",
                "s1", "EDITOR", 3, "2026-12-31T00:00:00Z", "2026-12-20T00:00:00Z");
        when(invites.create("actor-1", "s1", "EDITOR", 3, 7)).thenReturn(created);

        var response = controller.create(requestWithUser(),
                new InviteController.InviteCreateRequest("s1", "EDITOR", 3, 7));

        assertThat(response.data()).isEqualTo(created);
        verify(invites).create("actor-1", "s1", "EDITOR", 3, 7);
    }

    @Test
    void listPassesOptionalSpaceId() {
        when(invites.list("actor-1", "s1")).thenReturn(List.of());
        assertThat(controller.list(requestWithUser(), "s1").data()).isEmpty();
        verify(invites).list("actor-1", "s1");

        when(invites.list(eq("actor-1"), isNull())).thenReturn(List.of());
        controller.list(requestWithUser(), null);
        verify(invites).list("actor-1", null);
    }

    @Test
    void revokePassesActorAndInviteId() {
        var view = new InviteService.InviteView("inv-1", "AF-CODE-****-CODE", "s1", "Space A",
                "EDITOR", 1, 0, "2026-12-31T00:00:00Z", "admin-1", "admin@example.com", "Admin",
                true, "2026-12-20T00:00:00Z", "2026-12-20T00:00:00Z", "REVOKED");
        when(invites.revoke("actor-1", "inv-1")).thenReturn(view);

        assertThat(controller.revoke(requestWithUser(), "inv-1").data().status())
                .isEqualTo("REVOKED");
        verify(invites).revoke("actor-1", "inv-1");
    }

    @Test
    void missingAuthenticatedUserIsForbidden() {
        var request = new MockHttpServletRequest("GET", "/api/v1/admin/invites");
        assertThatThrownBy(() -> controller.list(request, "s1"))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).errorCode())
                .isEqualTo(ErrorCode.WF_FORBIDDEN_001);
        verify(invites, org.mockito.Mockito.never()).create(anyString(), anyString(), anyString(),
                anyInt(), anyInt());
        verify(invites, org.mockito.Mockito.never()).list(any(), any());
        verify(invites, org.mockito.Mockito.never()).revoke(anyString(), anyString());
    }
}
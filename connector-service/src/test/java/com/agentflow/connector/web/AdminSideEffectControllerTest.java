package com.agentflow.connector.web;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.agentflow.common.error.BusinessException;
import com.agentflow.common.error.ErrorCode;
import com.agentflow.common.security.AuthenticatedUser;
import com.agentflow.connector.service.SideEffectAdminService;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

/** AF3-19：管理员查询与处置外部调用记录。 */
class AdminSideEffectControllerTest {

    private final SideEffectAdminService service = mock(SideEffectAdminService.class);
    private final AdminSideEffectController controller = new AdminSideEffectController(service);

    private static MockHttpServletRequest request(String... roles) {
        var request = new MockHttpServletRequest();
        request.setAttribute(JwtAuthFilter.ATTR_USER,
                new AuthenticatedUser("u-1", List.of(roles)));
        return request;
    }

    @Test
    void nonAdminIsForbidden() {
        var error = assertThrows(BusinessException.class,
                () -> controller.list(request("USER"), null, null, 50));
        assertEquals(ErrorCode.WF_FORBIDDEN_001, error.errorCode());
    }

    @Test
    void adminCanListAndResolveUnknown() {
        when(service.list("space", "IN_PROGRESS", 50)).thenReturn(List.of());

        assertEquals(List.of(), controller.list(request("ADMIN"), "space", "IN_PROGRESS", 50).data());
        assertTrue(controller.markUnknown(request("ADMIN"), "k-1").data().containsKey("status"));
        assertTrue((Boolean) controller.delete(request("ADMIN"), "k-1").data().get("deleted"));
        verify(service).markUnknown("k-1");
        verify(service).delete("k-1");
    }

    @Test
    void missingRecordIs404() {
        doThrow(new BusinessException(ErrorCode.WF_NOT_FOUND_001, "resource not found"))
                .when(service).markUnknown("ghost");
        var error = assertThrows(BusinessException.class,
                () -> controller.markUnknown(request("ADMIN"), "ghost"));
        assertEquals(ErrorCode.WF_NOT_FOUND_001, error.errorCode());
    }
}

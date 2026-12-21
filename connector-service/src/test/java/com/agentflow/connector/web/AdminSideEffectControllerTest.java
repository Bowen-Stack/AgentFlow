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
import com.agentflow.connector.dto.ConnectorDtos.SideEffectActionRequest;
import com.agentflow.connector.service.SideEffectAdminService;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

/** 管理员查询与处置外部调用记录（幂等键走 JSON 请求体）。 */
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
    void adminCanListAndResolveUnknownWithSlashAndHashInKey() {
        when(service.list("space", "IN_PROGRESS", 50)).thenReturn(List.of());
        String key = "exec-1/node-1#fingerprint-abc";

        assertEquals(List.of(), controller.list(request("ADMIN"), "space", "IN_PROGRESS", 50).data());
        assertTrue(controller.markUnknown(request("ADMIN"),
                new SideEffectActionRequest(key, "investigating", null))
                .data().containsKey("status"));
        assertTrue((Boolean) controller.delete(request("ADMIN"),
                new SideEffectActionRequest(key, "duplicate confirmed", "DELETE"))
                .data().get("deleted"));
        verify(service).markUnknown(key, "u-1", "investigating");
        verify(service).delete(key, "u-1", "duplicate confirmed");
    }

    @Test
    void blankKeyIsRejectedWithValidationError() {
        var error = assertThrows(BusinessException.class,
                () -> controller.markUnknown(request("ADMIN"), new SideEffectActionRequest(" ")));
        assertEquals(ErrorCode.COM_VALIDATION_001, error.errorCode());

        var missing = assertThrows(BusinessException.class,
                () -> controller.delete(request("ADMIN"), null));
        assertEquals(ErrorCode.COM_VALIDATION_001, missing.errorCode());
    }

    @Test
    void deleteRequiresExplicitConfirmationText() {
        var error = assertThrows(BusinessException.class,
                () -> controller.delete(request("ADMIN"), new SideEffectActionRequest("k")));
        assertEquals(ErrorCode.COM_VALIDATION_001, error.errorCode());
    }

    @Test
    void missingRecordIs404() {
        doThrow(new BusinessException(ErrorCode.WF_NOT_FOUND_001, "resource not found"))
                .when(service).markUnknown("ghost", "u-1", null);
        var error = assertThrows(BusinessException.class,
                () -> controller.markUnknown(request("ADMIN"), new SideEffectActionRequest("ghost")));
        assertEquals(ErrorCode.WF_NOT_FOUND_001, error.errorCode());
    }
}

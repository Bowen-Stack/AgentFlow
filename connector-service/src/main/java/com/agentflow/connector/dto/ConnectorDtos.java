package com.agentflow.connector.dto;

/** 连接器 API 请求/响应体。config 内不含任何密钥（密钥只走 /authorize）。 */
public final class ConnectorDtos {

    private ConnectorDtos() {
    }

    public record CreateRequest(String name, String type, String authType,
                                java.util.Map<String, Object> config) {
    }

    public record UpdateRequest(String name, String authType,
                                java.util.Map<String, Object> config, Boolean enabled) {
    }

    public record AuthorizeRequest(String secret) {
    }

    public record OAuthCallbackRequest(String code, String state) {
    }

    public record ConnectorView(String id, String tenantId, String name, String type,
                                String authType, java.util.Map<String, Object> config,
                                boolean enabled, boolean hasCredential, boolean inherited) {
    }

    public record InvokeRequest(String tenantId, String callId, String operation,
                                java.util.Map<String, Object> params, Integer timeoutMs,
                                String traceId, String mcpMethod, String capability) {
        /** 兼容旧调用/测试：不声明幂等能力（连接器按最保守口径处理）。 */
        public InvokeRequest(String tenantId, String callId, String operation,
                             java.util.Map<String, Object> params, Integer timeoutMs,
                             String traceId, String mcpMethod) {
            this(tenantId, callId, operation, params, timeoutMs, traceId, mcpMethod, null);
        }
    }

    public record InvokeResponse(boolean ok, java.util.Map<String, Object> data,
                                 String errorCode, boolean transientError, long latencyMs) {
    }

    public record IdSummary(String id, String name, String tenantId) {
    }

    /** 管理端处置外部调用记录：幂等键可能含 / 与 #，放请求体而不是路径参数。 */
    public record SideEffectActionRequest(String idempotencyKey, String reason,
                                          String confirmText) {
        /** 兼容旧调用（测试/旧客户端）：不携带原因与确认文本。 */
        public SideEffectActionRequest(String idempotencyKey) {
            this(idempotencyKey, null, null);
        }
    }

    /** 管理端外部调用记录视图。 */
    public record SideEffectView(String idempotencyKey, String tenantId, String connectorId,
                                 String operation, String status, String errorCode,
                                 java.sql.Timestamp createdAt, java.sql.Timestamp updatedAt,
                                 java.sql.Timestamp leaseExpiresAt) {
    }
}

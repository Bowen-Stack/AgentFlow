package com.agentflow.common.error;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 业务异常：携带错误码 + 细节 + 字段级错误 + 可选扩展属性（如冲突时的当前校验值）。 */
public class BusinessException extends RuntimeException {

    private final ErrorCode errorCode;
    private final transient List<FieldViolation> fieldErrors;
    private final transient Map<String, Object> properties;

    public BusinessException(ErrorCode errorCode, String detail) {
        this(errorCode, detail, List.of());
    }

    public BusinessException(ErrorCode errorCode, String detail, List<FieldViolation> fieldErrors) {
        this(errorCode, detail, fieldErrors, Map.of());
    }

    public BusinessException(ErrorCode errorCode, String detail, List<FieldViolation> fieldErrors,
                             Map<String, Object> properties) {
        super(detail);
        this.errorCode = errorCode;
        this.fieldErrors = fieldErrors == null ? List.of() : List.copyOf(fieldErrors);
        this.properties = properties == null
                ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(properties));
    }

    public ErrorCode errorCode() {
        return errorCode;
    }

    public List<FieldViolation> fieldErrors() {
        return fieldErrors;
    }

    /** 附加到 problem+json 顶层属性的扩展字段（例如 currentChecksum）。 */
    public Map<String, Object> properties() {
        return properties;
    }
}

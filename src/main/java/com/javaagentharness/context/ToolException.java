package com.javaagentharness.context;

import com.javaagentharness.schema.ToolErrorCode;

import java.util.Objects;

/**
 * 携带标准化 {@link ToolErrorCode} 的工具执行异常（非受检，便于工具内部抛出）。
 */
public class ToolException extends RuntimeException {

    private final ToolErrorCode code;

    public ToolException(ToolErrorCode code, String message) {
        super(message);
        this.code = Objects.requireNonNull(code, "code");
    }

    public ToolException(ToolErrorCode code, String message, Throwable cause) {
        super(message, cause);
        this.code = Objects.requireNonNull(code, "code");
    }

    public ToolErrorCode getCode() {
        return code;
    }
}

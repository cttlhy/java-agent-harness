package com.javaagentharness.tools;

import com.javaagentharness.context.RequestContext;
import com.javaagentharness.schema.ToolCall;
import com.javaagentharness.schema.ToolErrorCode;

import java.util.Objects;

/**
 * 全局工具中间件签名。
 * <p>
 * 在底层工具逻辑执行前依次调用；任一中间件拒绝则中断执行并回传拒绝理由。
 */
@FunctionalInterface
public interface MiddlewareFunc {

    /**
     * 判定是否允许本次工具调用。
     *
     * @return 是否放行，以及拦截时的原因（放行时 reason 可为 null）
     */
    Decision apply(RequestContext context, ToolCall call);

    /**
     * 中间件判定结果，对应 Go 的 {@code (allowed bool, rejectReason string)}。
     */
    record Decision(boolean allowed, String rejectReason, ToolErrorCode errorCode) {

        public static Decision allow() {
            return new Decision(true, null, null);
        }

        public static Decision reject(String reason) {
            return reject(reason, ToolErrorCode.UNKNOWN);
        }

        public static Decision reject(String reason, ToolErrorCode errorCode) {
            return new Decision(
                    false,
                    Objects.requireNonNull(reason, "reason"),
                    errorCode == null ? ToolErrorCode.UNKNOWN : errorCode);
        }
    }
}

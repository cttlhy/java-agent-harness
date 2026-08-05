package com.javaagentharness.feishu;

import com.javaagentharness.context.RequestContext;
import com.javaagentharness.safety.Approver;
import com.javaagentharness.safety.FeishuApprover;
import com.javaagentharness.safety.PermissionEngine;
import com.javaagentharness.safety.PermissionMode;
import com.javaagentharness.safety.PermissionVerdict;
import com.javaagentharness.schema.ToolErrorCode;
import com.javaagentharness.tools.MiddlewareFunc;

import java.util.Objects;

/**
 * 统一权限守卫：委托 {@link PermissionEngine} 裁决 ALLOW / ASK / DENY，
 * ASK 态由 {@link Approver} 阻塞等待渠道应答。
 * <p>
 * 推送渠道依赖执行线程上已绑定的 {@link FeishuReporter}（由 Scheduler 在
 * {@code engine.run} 前 {@link FeishuReporter#bind()}）。未绑定时回退终端打印。
 */
public final class ApprovalMiddleware {

    private ApprovalMiddleware() {
    }

    /** 使用全局 {@link ApprovalManager#GLOBAL} 与 {@link PermissionMode#ASK}。 */
    public static MiddlewareFunc create() {
        return create(ApprovalManager.GLOBAL);
    }

    /** 使用指定审批管理器（便于测试注入短超时策略）。 */
    public static MiddlewareFunc create(ApprovalManager manager) {
        PermissionEngine engine = new PermissionEngine(manager.safetyPolicy(), PermissionMode.ASK);
        return create(engine, FeishuApprover.of(manager));
    }

    /** 显式指定引擎与应答器（CLI / 测试 / 自定义渠道）。 */
    public static MiddlewareFunc create(PermissionEngine engine, Approver approver) {
        Objects.requireNonNull(engine, "engine");
        Objects.requireNonNull(approver, "approver");
        return (RequestContext ctx, com.javaagentharness.schema.ToolCall call) -> {
            PermissionVerdict verdict = engine.evaluate(call.name(), call.arguments(), ctx);
            return switch (verdict) {
                case ALLOW -> MiddlewareFunc.Decision.allow();
                case DENY -> MiddlewareFunc.Decision.reject(
                        "操作被安全策略禁止。",
                        ToolErrorCode.PERMISSION_DENIED);
                case ASK -> resolveAsk(engine, approver, ctx, call);
            };
        };
    }

    private static MiddlewareFunc.Decision resolveAsk(
            PermissionEngine engine,
            Approver approver,
            RequestContext ctx,
            com.javaagentharness.schema.ToolCall call) {
        String argsStr = PermissionEngine.formatArgs(call.arguments());
        String taskId = call.id() == null || call.id().isBlank()
                ? call.name() + "-" + System.nanoTime()
                : call.id();
        Approver.Outcome outcome = approver.ask(taskId, call.name(), argsStr, ctx);
        if (outcome.allowed()) {
            return MiddlewareFunc.Decision.allow();
        }
        ToolErrorCode code = outcome.timedOut()
                ? ToolErrorCode.APPROVAL_TIMEOUT
                : ToolErrorCode.PERMISSION_DENIED;
        String reason = outcome.reason() == null ? "操作未获批准。" : outcome.reason();
        return MiddlewareFunc.Decision.reject(reason, code);
    }
}

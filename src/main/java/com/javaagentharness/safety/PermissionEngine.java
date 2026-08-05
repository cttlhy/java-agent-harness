package com.javaagentharness.safety;

import com.fasterxml.jackson.databind.JsonNode;
import com.javaagentharness.context.RequestContext;

import java.util.Map;
import java.util.Objects;

/**
 * 统一权限裁决：对 {@code (toolName, args, RequestContext)} 返回 ALLOW / ASK / DENY。
 * <p>
 * 策略规则来自 {@link SafetyPolicy}；{@link PermissionMode} 决定 ASK 是否降级为 ALLOW 或 DENY。
 */
public final class PermissionEngine {

    private final SafetyPolicy policy;
    private final PermissionMode mode;

    public PermissionEngine(SafetyPolicy policy, PermissionMode mode) {
        this.policy = Objects.requireNonNull(policy, "policy");
        this.mode = Objects.requireNonNull(mode, "mode");
    }

    public static PermissionEngine withDefaultPolicy(PermissionMode mode) {
        return new PermissionEngine(SafetyPolicy.loadDefault(), mode);
    }

    public SafetyPolicy policy() {
        return policy;
    }

    public PermissionMode mode() {
        return mode;
    }

    /**
     * 对工具调用做三态裁决。
     */
    public PermissionVerdict evaluate(String toolName, JsonNode args, RequestContext context) {
        Objects.requireNonNull(context, "context");
        if (policy.isDenied(toolName, args)) {
            return PermissionVerdict.DENY;
        }
        if (policy.requiresApproval(toolName, args)) {
            return switch (mode) {
                case AUTO -> PermissionVerdict.ALLOW;
                case ASK -> PermissionVerdict.ASK;
                case DENY -> PermissionVerdict.DENY;
            };
        }
        return PermissionVerdict.ALLOW;
    }

    /** 便于测试或非 JsonNode 场景。 */
    public PermissionVerdict evaluate(String toolName, Map<String, ?> args, RequestContext context) {
        Objects.requireNonNull(context, "context");
        if (policy.isDenied(toolName, args)) {
            return PermissionVerdict.DENY;
        }
        if (policy.requiresApproval(toolName, args)) {
            return switch (mode) {
                case AUTO -> PermissionVerdict.ALLOW;
                case ASK -> PermissionVerdict.ASK;
                case DENY -> PermissionVerdict.DENY;
            };
        }
        return PermissionVerdict.ALLOW;
    }

    /** 供 Approver 展示与日志使用的参数摘要。 */
    public static String formatArgs(JsonNode args) {
        return PolicyArgsNormalizer.normalize(args);
    }
}

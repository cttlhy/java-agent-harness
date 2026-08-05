package com.javaagentharness.safety;

import com.javaagentharness.context.RequestContext;

/**
 * AUTO 模式：ASK 态由 {@link PermissionEngine} 直接降级为 ALLOW，本实现不应被调用。
 */
public final class AutoApprover implements Approver {

    public static final AutoApprover INSTANCE = new AutoApprover();

    private AutoApprover() {
    }

    @Override
    public Outcome ask(String taskId, String toolName, String args, RequestContext context) {
        return Outcome.approved();
    }
}

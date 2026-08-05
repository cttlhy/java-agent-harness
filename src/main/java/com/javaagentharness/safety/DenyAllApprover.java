package com.javaagentharness.safety;

import com.javaagentharness.context.RequestContext;

/**
 * CI / 只读环境：一切 ASK 态均拒绝。
 */
public final class DenyAllApprover implements Approver {

    public static final DenyAllApprover INSTANCE = new DenyAllApprover();

    private DenyAllApprover() {
    }

    @Override
    public Outcome ask(String taskId, String toolName, String args, RequestContext context) {
        return Outcome.rejected("当前环境禁止需审批的操作。");
    }
}

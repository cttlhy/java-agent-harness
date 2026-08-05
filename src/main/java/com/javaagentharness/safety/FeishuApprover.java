package com.javaagentharness.safety;

import com.javaagentharness.context.RequestContext;
import com.javaagentharness.feishu.ApprovalManager;
import com.javaagentharness.feishu.FeishuReporter;

import java.util.Objects;

/**
 * 飞书口令审批：委托 {@link ApprovalManager} 阻塞等待 Webhook 回调。
 */
public final class FeishuApprover implements Approver {

    private final ApprovalManager manager;

    public FeishuApprover(ApprovalManager manager) {
        this.manager = Objects.requireNonNull(manager, "manager");
    }

    public static FeishuApprover of(ApprovalManager manager) {
        return new FeishuApprover(manager);
    }

    @Override
    public Outcome ask(String taskId, String toolName, String args, RequestContext context) {
        ApprovalManager.ApprovalResult result = manager.waitForApproval(
                taskId, toolName, args, FeishuReporter.current());
        if (result.allowed()) {
            return Outcome.approved();
        }
        if (result.timedOut()) {
            return Outcome.timedOut(result.reason());
        }
        return Outcome.rejected(result.reason());
    }
}

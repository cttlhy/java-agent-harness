package com.javaagentharness.safety;

import com.javaagentharness.context.RequestContext;

/**
 * 渠道提供的审批应答器：在 {@link PermissionVerdict#ASK} 时阻塞等待人类或自动化决策。
 */
public interface Approver {

    /**
     * 审批结果。
     *
     * @param allowed  是否放行
     * @param reason   拒绝或超时说明（放行时可为 null）
     * @param timedOut 是否因等待超时未获应答
     */
    record Outcome(boolean allowed, String reason, boolean timedOut) {

        public static Outcome approved() {
            return new Outcome(true, null, false);
        }

        public static Outcome rejected(String reason) {
            return new Outcome(false, reason, false);
        }

        public static Outcome timedOut(String reason) {
            return new Outcome(false, reason, true);
        }
    }

    /**
     * 请求对一次 ASK 态工具调用进行审批。
     *
     * @param taskId   唯一任务 ID（与飞书口令对齐）
     * @param toolName 工具名
     * @param args     已规范化的参数摘要
     * @param context  当前请求上下文
     */
    Outcome ask(String taskId, String toolName, String args, RequestContext context);
}

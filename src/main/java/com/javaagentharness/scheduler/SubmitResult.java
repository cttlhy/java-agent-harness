package com.javaagentharness.scheduler;

/**
 * {@link WorkspaceTaskScheduler#submit(AgentTask)} 的受理结果。
 */
public sealed interface SubmitResult {

    /** 已受理并开始执行（或即将在队列头执行）。 */
    record Accepted(TaskSnapshot snapshot, boolean queued) implements SubmitResult {
    }

    /** 因同 workDir 忙碌被拒绝（仅 {@link ConflictPolicy#REJECT_IF_BUSY}）。 */
    record Rejected(TaskSnapshot current) implements SubmitResult {
    }
}

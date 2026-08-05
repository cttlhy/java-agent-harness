package com.javaagentharness.scheduler;

/**
 * 同一 workDir 发生冲突时的策略。
 */
public enum ConflictPolicy {

    /**
     * 忙碌时立即拒绝后来者（运维群默认）。
     * <p>
     * 避免事故现场堆积过时指令；接管需先 {@code /cancel}。
     */
    REJECT_IF_BUSY,

    /**
     * 忙碌时进入该 workDir 的串行队列（多项目编码助手适用）。
     * <p>
     * 不同 workDir 之间仍可并发。
     */
    QUEUE
}

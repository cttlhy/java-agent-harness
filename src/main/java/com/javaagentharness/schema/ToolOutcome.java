package com.javaagentharness.schema;

/**
 * 工具执行终态。区别于 {@link ToolResult#isError()}：超时/强杀属于 {@link #UNKNOWN}，
 * 副作用可能已经发生，禁止当成「失败所以原样重试」。
 */
public enum ToolOutcome {

    /** 工具按预期完成（含 grep exit 1 等语义成功）。 */
    SUCCEEDED,

    /** 确定失败，工具未完成其副作用（或副作用被明确拒绝）。 */
    FAILED,

    /**
     * 最终状态未知：超时、中断、进程被强杀。外部动作可能已生效，
     * 必须先只读查证再决定补偿，禁止盲目重试。
     */
    UNKNOWN
}

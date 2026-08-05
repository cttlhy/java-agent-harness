package com.javaagentharness.engine;

/**
 * 单次 {@link Loop#run} 的结束结果。
 *
 * @param turnCount 实际执行的 Turn 数
 * @param outcome   结束原因
 */
public record RunResult(int turnCount, Outcome outcome) {

    public enum Outcome {
        /** 模型输出无 tool_call，正常收口 */
        COMPLETED,
        /** 外部取消 */
        CANCELLED,
        /** Reminder / 最大回合等强制终止（含强制收尾） */
        HALTED,
        /** Token / 费用预算熔断 */
        BUDGET
    }

    public static RunResult completed(int turnCount) {
        return new RunResult(turnCount, Outcome.COMPLETED);
    }

    public static RunResult cancelled(int turnCount) {
        return new RunResult(turnCount, Outcome.CANCELLED);
    }

    public static RunResult halted(int turnCount) {
        return new RunResult(turnCount, Outcome.HALTED);
    }

    public static RunResult budget(int turnCount) {
        return new RunResult(turnCount, Outcome.BUDGET);
    }
}

package com.javaagentharness.eval;

/**
 * 存放单次跑分结果。
 * <p>
 * 对应 Go 版 {@code internal/eval/benchmark.go} 的 {@code TestResult}。
 * <p>
 * 除正确性（{@code passed}）与成本/耗时外，还记录试错成本：
 * <ul>
 *   <li>{@code turnCount} — 完成路径长度（实际执行的 Agent Turn 数）</li>
 *   <li>{@code toolErrorCount} — 工具层失败次数（含后续被 Error Recovery 纠正的）</li>
 * </ul>
 */
public record TestResult(
        String testCaseId,
        boolean passed,
        double totalCostUsd,
        long durationMs,
        String errorMsg,
        int turnCount,
        int toolErrorCount
) {

    public TestResult {
        testCaseId = testCaseId == null ? "" : testCaseId;
        errorMsg = errorMsg == null ? "" : errorMsg;
        if (turnCount < 0) {
            turnCount = 0;
        }
        if (toolErrorCount < 0) {
            toolErrorCount = 0;
        }
    }

    public static TestResult pass(
            String testCaseId,
            double totalCostUsd,
            long durationMs,
            int turnCount,
            int toolErrorCount) {
        return new TestResult(testCaseId, true, totalCostUsd, durationMs, "",
                turnCount, toolErrorCount);
    }

    public static TestResult fail(
            String testCaseId,
            double totalCostUsd,
            long durationMs,
            String errorMsg,
            int turnCount,
            int toolErrorCount) {
        return new TestResult(testCaseId, false, totalCostUsd, durationMs, errorMsg,
                turnCount, toolErrorCount);
    }
}

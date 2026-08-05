package com.javaagentharness.engine;

/**
 * 单次 {@link Loop#run} 的资源熔断预算。
 * <ul>
 *   <li>{@code maxTurns}：Thinking+Action 计 1 回合；{@code <=0} 表示不限（主熔断靠费用/Token）</li>
 *   <li>{@code maxTotalTokens}：本 run 累计 prompt+completion；{@code <=0} 表示不限</li>
 *   <li>{@code maxCostUsd}：本 Session 累计费用（美元估算，依赖 CostTracker）；{@code <=0} 表示不限</li>
 * </ul>
 */
public record RunBudget(int maxTurns, int maxTotalTokens, double maxCostUsd) {

    /** 默认累计 Token 上限（约覆盖中小重构满探索期）。 */
    public static final int DEFAULT_MAX_TOTAL_TOKENS = 1_000_000;

    /** 默认累计费用上限（美元估算）。 */
    public static final double DEFAULT_MAX_COST_USD = 2.0;

    public static RunBudget defaults() {
        return new RunBudget(
                0,
                DEFAULT_MAX_TOTAL_TOKENS,
                DEFAULT_MAX_COST_USD);
    }

    /** 显式回合上限，Token/费用沿用默认。 */
    public static RunBudget ofMaxTurns(int maxTurns) {
        if (maxTurns <= 0) {
            throw new IllegalArgumentException("ofMaxTurns 要求 maxTurns 为正数");
        }
        return new RunBudget(maxTurns, DEFAULT_MAX_TOTAL_TOKENS, DEFAULT_MAX_COST_USD);
    }

    /** 仅回合上限，关闭 Token 与费用熔断。 */
    public static RunBudget turnsOnly(int maxTurns) {
        if (maxTurns <= 0) {
            throw new IllegalArgumentException("turnsOnly 要求 maxTurns 为正数");
        }
        return new RunBudget(maxTurns, 0, 0);
    }

    public boolean turnLimited() {
        return maxTurns > 0;
    }

    public boolean tokenLimited() {
        return maxTotalTokens > 0;
    }

    public boolean costLimited() {
        return maxCostUsd > 0;
    }
}

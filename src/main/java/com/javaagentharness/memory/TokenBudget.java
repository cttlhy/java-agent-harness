package com.javaagentharness.memory;

/**
 * 输入侧 Token 水位线。
 * <ul>
 *   <li>{@code softLimit} — 触发内容降级</li>
 *   <li>{@code hardLimit} — 触发更激进降级 / 裁剪</li>
 *   <li>{@code targetLimit} — 压缩目标（滞回，避免抖动）</li>
 *   <li>{@code inputBudget} — 可用输入上限（窗 − 输出预留 − 安全余量）</li>
 * </ul>
 */
public record TokenBudget(int softLimit, int hardLimit, int targetLimit, int inputBudget) {

    public TokenBudget {
        if (softLimit <= 0 || hardLimit <= 0 || targetLimit <= 0 || inputBudget <= 0) {
            throw new IllegalArgumentException("budget limits must be > 0");
        }
    }

    /** 测试/演示：以 soft 为基准推导 hard/target。 */
    public static TokenBudget ofSoftLimit(int softLimitTokens) {
        int soft = Math.max(1, softLimitTokens);
        int hard = Math.max(soft + 1, (int) Math.ceil(soft / 0.70 * 0.85));
        int target = Math.max(1, (int) Math.floor(soft * 0.55 / 0.70));
        int input = Math.max(hard, (int) Math.ceil(soft / 0.70));
        return new TokenBudget(soft, hard, target, input);
    }
}

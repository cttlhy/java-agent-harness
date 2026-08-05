package com.javaagentharness.memory;

import java.util.Locale;
import java.util.Objects;

/**
 * 模型上下文窗口画像：决定输入预算与 soft/hard/target 水位比例。
 */
public final class ModelProfile {

    public static final double DEFAULT_SOFT_RATIO = 0.70;
    public static final double DEFAULT_HARD_RATIO = 0.85;
    public static final double DEFAULT_TARGET_RATIO = 0.55;
    public static final double DEFAULT_CHARS_PER_TOKEN = 3.5;
    public static final int DEFAULT_PER_MESSAGE_OVERHEAD = 4;
    public static final double DEFAULT_SAFETY_RESERVE_RATIO = 0.05;

    private final String modelId;
    private final int contextWindow;
    private final int maxOutputTokens;
    private final double softRatio;
    private final double hardRatio;
    private final double targetRatio;
    private final double charsPerTokenSeed;
    private final int perMessageOverheadTokens;
    private final double safetyReserveRatio;

    public ModelProfile(
            String modelId,
            int contextWindow,
            int maxOutputTokens,
            double softRatio,
            double hardRatio,
            double targetRatio,
            double charsPerTokenSeed,
            int perMessageOverheadTokens,
            double safetyReserveRatio) {
        this.modelId = Objects.requireNonNull(modelId, "modelId");
        if (contextWindow <= 0) {
            throw new IllegalArgumentException("contextWindow must be > 0");
        }
        this.contextWindow = contextWindow;
        this.maxOutputTokens = Math.max(0, maxOutputTokens);
        this.softRatio = clampRatio(softRatio, DEFAULT_SOFT_RATIO);
        this.hardRatio = clampRatio(hardRatio, DEFAULT_HARD_RATIO);
        this.targetRatio = clampRatio(targetRatio, DEFAULT_TARGET_RATIO);
        this.charsPerTokenSeed = charsPerTokenSeed > 0 ? charsPerTokenSeed : DEFAULT_CHARS_PER_TOKEN;
        this.perMessageOverheadTokens = Math.max(0, perMessageOverheadTokens);
        this.safetyReserveRatio = Math.max(0, Math.min(0.3, safetyReserveRatio));
        if (this.targetRatio >= this.softRatio || this.softRatio >= this.hardRatio) {
            throw new IllegalArgumentException(
                    "require targetRatio < softRatio < hardRatio, got "
                            + this.targetRatio + " / " + this.softRatio + " / " + this.hardRatio);
        }
    }

    /** 通用默认：128k 窗，适合多数云端对话模型。 */
    public static ModelProfile defaults() {
        return zhipuGlm("default");
    }

    public static ModelProfile zhipuGlm(String modelId) {
        return new ModelProfile(
                modelId == null || modelId.isBlank() ? "glm" : modelId,
                128_000,
                4_096,
                DEFAULT_SOFT_RATIO,
                DEFAULT_HARD_RATIO,
                DEFAULT_TARGET_RATIO,
                DEFAULT_CHARS_PER_TOKEN,
                DEFAULT_PER_MESSAGE_OVERHEAD,
                DEFAULT_SAFETY_RESERVE_RATIO);
    }

    /** 本地/小窗模型（如 8k Llama）。 */
    public static ModelProfile local8k(String modelId) {
        return new ModelProfile(
                modelId == null || modelId.isBlank() ? "local-8k" : modelId,
                8_192,
                1_024,
                DEFAULT_SOFT_RATIO,
                DEFAULT_HARD_RATIO,
                DEFAULT_TARGET_RATIO,
                DEFAULT_CHARS_PER_TOKEN,
                DEFAULT_PER_MESSAGE_OVERHEAD,
                DEFAULT_SAFETY_RESERVE_RATIO);
    }

    /** Gemini 类超大窗。 */
    public static ModelProfile gemini1m(String modelId) {
        return new ModelProfile(
                modelId == null || modelId.isBlank() ? "gemini" : modelId,
                1_000_000,
                8_192,
                DEFAULT_SOFT_RATIO,
                DEFAULT_HARD_RATIO,
                DEFAULT_TARGET_RATIO,
                DEFAULT_CHARS_PER_TOKEN,
                DEFAULT_PER_MESSAGE_OVERHEAD,
                DEFAULT_SAFETY_RESERVE_RATIO);
    }

    /**
     * 按模型名启发式选择画像；未知模型回退 128k。
     */
    public static ModelProfile forModel(String modelId) {
        String id = modelId == null ? "" : modelId.toLowerCase(Locale.ROOT);
        if (id.contains("gemini")) {
            return gemini1m(modelId);
        }
        if (id.contains("llama") || id.contains("8k") || id.contains("qwen2.5-7b")) {
            return local8k(modelId);
        }
        return zhipuGlm(modelId == null || modelId.isBlank() ? "default" : modelId);
    }

    /**
     * 演示用极小窗口，便于观察自适应压缩触发。
     */
    public static ModelProfile demoAggressive(String modelId) {
        return new ModelProfile(
                modelId == null || modelId.isBlank() ? "demo" : modelId,
                2_048,
                256,
                0.55,
                0.75,
                0.40,
                DEFAULT_CHARS_PER_TOKEN,
                DEFAULT_PER_MESSAGE_OVERHEAD,
                0.05);
    }

    public TokenBudget budget() {
        int reserve = (int) Math.ceil(contextWindow * safetyReserveRatio);
        int inputBudget = Math.max(256, contextWindow - maxOutputTokens - reserve);
        return new TokenBudget(
                Math.max(1, (int) Math.floor(inputBudget * softRatio)),
                Math.max(1, (int) Math.floor(inputBudget * hardRatio)),
                Math.max(1, (int) Math.floor(inputBudget * targetRatio)),
                inputBudget);
    }

    public String modelId() {
        return modelId;
    }

    public int contextWindow() {
        return contextWindow;
    }

    public int maxOutputTokens() {
        return maxOutputTokens;
    }

    public double softRatio() {
        return softRatio;
    }

    public double hardRatio() {
        return hardRatio;
    }

    public double targetRatio() {
        return targetRatio;
    }

    public double charsPerTokenSeed() {
        return charsPerTokenSeed;
    }

    public int perMessageOverheadTokens() {
        return perMessageOverheadTokens;
    }

    public double safetyReserveRatio() {
        return safetyReserveRatio;
    }

    private static double clampRatio(double value, double fallback) {
        if (value <= 0 || value >= 1) {
            return fallback;
        }
        return value;
    }
}

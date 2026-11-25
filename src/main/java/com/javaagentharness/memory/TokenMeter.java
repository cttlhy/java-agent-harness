package com.javaagentharness.memory;

import com.javaagentharness.schema.Message;
import com.javaagentharness.schema.ToolCall;
import com.javaagentharness.schema.ToolDefinition;
import com.javaagentharness.schema.Usage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 本地 Prompt Token 估算器，并用 API {@link Usage#promptTokens()} 做闭环校准。
 * <p>
 * 估算结构：
 * {@code contentChars / charsPerToken + msgOverhead + toolSchemaTokens}，
 * 再乘以由真实 Usage 学习的 {@code scaleFactor}。
 */
public final class TokenMeter {

    private static final Logger log = LoggerFactory.getLogger(TokenMeter.class);
    private static final double ALPHA = 0.35;
    private static final double MIN_SCALE = 0.5;
    private static final double MAX_SCALE = 2.0;

    private final ModelProfile profile;
    private final AtomicReference<Double> charsPerToken;
    private final AtomicReference<Double> scaleFactor;
    private volatile int lastPromptTokens;
    private volatile double lastUtilization;

    public TokenMeter(ModelProfile profile) {
        this.profile = profile == null ? ModelProfile.defaults() : profile;
        this.charsPerToken = new AtomicReference<>(this.profile.charsPerTokenSeed());
        this.scaleFactor = new AtomicReference<>(1.0);
    }

    public ModelProfile profile() {
        return profile;
    }

    public int lastPromptTokens() {
        return lastPromptTokens;
    }

    /** 上一轮真实 promptTokens / inputBudget；尚无数据时为 0。 */
    public double lastUtilization() {
        return lastUtilization;
    }

    public double charsPerToken() {
        return charsPerToken.get();
    }

    public double scaleFactor() {
        return scaleFactor.get();
    }

    public int estimatePromptTokens(List<Message> messages, List<ToolDefinition> tools) {
        int raw = rawEstimate(messages) + estimateTools(tools);
        return Math.max(1, (int) Math.ceil(raw * scaleFactor.get()));
    }

    public int estimateMessages(List<Message> messages) {
        return Math.max(0, (int) Math.ceil(rawEstimate(messages) * scaleFactor.get()));
    }

    public int estimateMessage(Message message) {
        if (message == null) {
            return 0;
        }
        return Math.max(1, (int) Math.ceil(rawEstimateMessage(message) * scaleFactor.get()));
    }

    public int estimateTools(List<ToolDefinition> tools) {
        if (tools == null || tools.isEmpty()) {
            return 0;
        }
        int chars = 0;
        for (ToolDefinition tool : tools) {
            if (tool == null) {
                continue;
            }
            chars += len(tool.name());
            chars += len(tool.description());
            if (tool.inputSchema() != null) {
                chars += tool.inputSchema().toString().length();
            }
        }
        double cpt = charsPerToken.get();
        int contentTokens = (int) Math.ceil(chars / cpt);
        return contentTokens + tools.size() * 8;
    }

    /**
     * 拆开一次 prompt 估算：消息正文与工具定义各占多少。
     * {@link PromptBreakdown#totalTokens()} 与 {@link #estimatePromptTokens} 相同。
     */
    public PromptBreakdown breakdown(List<Message> messages, List<ToolDefinition> tools) {
        int messageRaw = rawEstimate(messages);
        int toolRaw = estimateTools(tools);
        double scale = scaleFactor.get();
        int messageTokens = messageRaw <= 0 ? 0 : (int) Math.ceil(messageRaw * scale);
        int toolTokens = toolRaw <= 0 ? 0 : (int) Math.ceil(toolRaw * scale);
        return new PromptBreakdown(estimatePromptTokens(messages, tools), messageTokens, toolTokens);
    }

    /**
     * 一次发给模型的窗口估算。{@code messageTokens + toolTokens} 可能与 {@code totalTokens}
     * 差 1，因为总估算只做一次取整。占比用拆开后的两部分计算。
     */
    public record PromptBreakdown(int totalTokens, int messageTokens, int toolTokens) {

        public double toolShare() {
            int parts = messageTokens + toolTokens;
            if (toolTokens <= 0 || parts <= 0) {
                return 0;
            }
            return Math.round(toolTokens * 10_000.0 / parts) / 10_000.0;
        }
    }

    /**
     * 用本轮 API 回传的真实 promptTokens 校准估算器。
     *
     * @param estimatedPromptTokens 发送前本地估算值
     * @param usage                 API Usage；无有效 promptTokens 时忽略
     */
    public void observe(int estimatedPromptTokens, Usage usage) {
        if (usage == null || !usage.isPresent() || usage.promptTokens() <= 0) {
            return;
        }
        int actual = usage.promptTokens();
        lastPromptTokens = actual;
        int inputBudget = profile.budget().inputBudget();
        lastUtilization = inputBudget <= 0 ? 0 : (double) actual / inputBudget;

        if (estimatedPromptTokens > 0) {
            double ratio = (double) actual / estimatedPromptTokens;
            ratio = Math.max(MIN_SCALE, Math.min(MAX_SCALE, ratio));
            double prev = scaleFactor.get();
            double next = ALPHA * ratio + (1 - ALPHA) * prev;
            scaleFactor.set(next);
            log.debug("[TokenMeter] calibrate scale {} -> {} (actual={}, est={})",
                    prev, next, actual, estimatedPromptTokens);
        }
    }

    private int rawEstimate(List<Message> messages) {
        if (messages == null || messages.isEmpty()) {
            return 0;
        }
        int sum = 0;
        for (Message message : messages) {
            sum += rawEstimateMessage(message);
        }
        return sum;
    }

    private int rawEstimateMessage(Message message) {
        if (message == null) {
            return 0;
        }
        int chars = 0;
        String content = message.getContent();
        if (content != null) {
            chars += content.length();
        }
        List<ToolCall> calls = message.getToolCalls();
        if (calls != null) {
            for (ToolCall call : calls) {
                if (call == null) {
                    continue;
                }
                chars += len(call.id());
                chars += len(call.name());
                if (call.arguments() != null) {
                    chars += call.arguments().toString().length();
                }
            }
        }
        chars += len(message.getToolCallId());
        double cpt = charsPerToken.get();
        int contentTokens = chars <= 0 ? 0 : (int) Math.ceil(chars / cpt);
        return contentTokens + profile.perMessageOverheadTokens();
    }

    private static int len(String s) {
        return s == null ? 0 : s.length();
    }
}

package com.javaagentharness.observability;

import com.javaagentharness.context.RequestContext;
import com.javaagentharness.engine.Session;
import com.javaagentharness.provider.LLMProvider;
import com.javaagentharness.provider.TokenSink;
import com.javaagentharness.schema.GenerationResult;
import com.javaagentharness.schema.Message;
import com.javaagentharness.schema.ToolDefinition;
import com.javaagentharness.schema.Usage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 包装真实 {@link LLMProvider} 的装饰器：统计耗时、按价目表估算费用，并累加到 {@link Session}。
 * <p>
 * 若当前 {@link RequestContext} 已绑定 Span，会把 Token / 费用 / 模型写回该 Span 的 attributes。
 * 流式路径下耗时仍按「首字节到完整结束」计量；增量文本由底层 Provider 直接推给 {@link TokenSink}。
 */
public final class CostTracker implements LLMProvider {

    private static final Logger log = LoggerFactory.getLogger(CostTracker.class);

    /**
     * 不同大模型的计费标准（单位：美元 / 1M Tokens）。
     * 演示用硬编码；与 Go 版 {@code PricingModel} 对齐。
     */
    public static final Map<String, Price> PRICING_MODEL = Map.of(
            "glm-4.7", new Price(0.15, 0.15),
            // 与 FeishuApplication / JavaAgentHarnessApplication 默认模型对齐（演示价目）
            "glm-5.2", new Price(0.15, 0.15)
    );

    private final LLMProvider nextProvider;
    private final String modelName;
    private final Session session;

    /**
     * @param next      真实底层 Provider
     * @param modelName 用于查价目表的模型名
     * @param session   当前会话（可为 null；非 null 时累加总成本）
     */
    public CostTracker(LLMProvider next, String modelName, Session session) {
        this.nextProvider = Objects.requireNonNull(next, "next");
        this.modelName = modelName == null ? "" : modelName;
        this.session = session;
    }

    @Override
    public String modelId() {
        return modelName.isEmpty() ? nextProvider.modelId() : modelName;
    }

    @Override
    public GenerationResult generate(
            RequestContext context,
            List<Message> messages,
            List<ToolDefinition> availableTools) {
        return track(context, () -> nextProvider.generate(context, messages, availableTools));
    }

    @Override
    public GenerationResult generateStreaming(
            RequestContext context,
            List<Message> messages,
            List<ToolDefinition> availableTools,
            TokenSink sink) {
        return track(context,
                () -> nextProvider.generateStreaming(context, messages, availableTools, sink));
    }

    private GenerationResult track(RequestContext context, ApiCall call) {
        Span span = Trace.spanOf(context);
        if (span != null && !modelName.isEmpty()) {
            span.addAttribute("model", modelName);
        }

        long startNanos = System.nanoTime();
        try {
            GenerationResult result = call.invoke();
            long latencyMs = (System.nanoTime() - startNanos) / 1_000_000L;

            Usage usage = result.usage();
            if (usage != null && usage.isPresent()) {
                int promptTokens = usage.promptTokens();
                int completionTokens = usage.completionTokens();
                double cost = 0.0;
                Price price = PRICING_MODEL.get(modelName);
                if (price != null) {
                    // 花费 = (输入Tokens * 输入单价 + 输出Tokens * 输出单价) / 1_000_000
                    cost = (promptTokens * price.inputPrice()
                            + completionTokens * price.outputPrice()) / 1_000_000.0;
                }

                writeUsageToSpan(span, promptTokens, completionTokens, usage.totalTokens(), cost, latencyMs);

                log.info("[Tracker] 📊 API 调用完成 | 耗时: {}ms | 输入: {} tk | 输出: {} tk | 花费: ${}",
                        latencyMs, promptTokens, completionTokens,
                        String.format("%.6f", cost));

                if (session != null) {
                    session.recordUsage(promptTokens, completionTokens, cost);
                    log.info("[Tracker] 💰 当前会话 ({}) 累计花费: ${}",
                            session.getId(),
                            String.format("%.6f", session.getTotalCostUsd()));
                }
            } else {
                if (span != null) {
                    span.addAttribute("latency_ms", latencyMs);
                }
                log.info("[Tracker] ⚠️ API 调用完成，但未返回 Usage 数据 | 耗时: {}ms", latencyMs);
            }
            return result;
        } catch (RuntimeException e) {
            long latencyMs = (System.nanoTime() - startNanos) / 1_000_000L;
            if (span != null) {
                span.addAttribute("latency_ms", latencyMs);
                span.recordError(e);
            }
            log.warn("[Tracker] ❌ API 调用失败，耗时: {}ms", latencyMs);
            throw e;
        }
    }

    private static void writeUsageToSpan(
            Span span,
            int promptTokens,
            int completionTokens,
            int totalTokens,
            double cost,
            long latencyMs) {
        if (span == null) {
            return;
        }
        span.addAttribute("prompt_tokens", promptTokens);
        span.addAttribute("completion_tokens", completionTokens);
        span.addAttribute("total_tokens", totalTokens);
        span.addAttribute("estimated_cost", cost);
        span.addAttribute("latency_ms", latencyMs);
    }

    @FunctionalInterface
    private interface ApiCall {
        GenerationResult invoke();
    }

    /** 单模型输入/输出单价（美元 / 1M Tokens）。 */
    public record Price(double inputPrice, double outputPrice) {
    }
}

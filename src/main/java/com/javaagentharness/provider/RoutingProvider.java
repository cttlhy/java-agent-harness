package com.javaagentharness.provider;

import com.javaagentharness.context.RequestContext;
import com.javaagentharness.schema.GenerationResult;
import com.javaagentharness.schema.Message;
import com.javaagentharness.schema.ToolDefinition;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 按 {@link ProviderTaskType} 选择底层 Provider；主模型连续失败时 fallback 到备用模型。
 */
public final class RoutingProvider implements LLMProvider {

    private static final Logger log = LoggerFactory.getLogger(RoutingProvider.class);

    private final Map<ProviderTaskType, LLMProvider> routes;
    private final LLMProvider fallback;
    private final int mainFailureThreshold;
    private final AtomicInteger consecutiveMainFailures = new AtomicInteger();

    public RoutingProvider(
            LLMProvider mainProvider,
            LLMProvider fallbackProvider,
            Map<ProviderTaskType, LLMProvider> overrides,
            int mainFailureThreshold) {
        Objects.requireNonNull(mainProvider, "mainProvider");
        this.routes = new EnumMap<>(ProviderTaskType.class);
        this.routes.put(ProviderTaskType.MAIN, mainProvider);
        if (overrides != null) {
            this.routes.putAll(overrides);
        }
        this.fallback = fallbackProvider;
        this.mainFailureThreshold = Math.max(1, mainFailureThreshold);
    }

    public static RoutingProvider withFallback(LLMProvider mainProvider, LLMProvider fallbackProvider) {
        return new RoutingProvider(mainProvider, fallbackProvider, Map.of(), 2);
    }

    @Override
    public String modelId() {
        LLMProvider main = routes.get(ProviderTaskType.MAIN);
        return main == null ? "unknown" : main.modelId();
    }

    @Override
    public GenerationResult generate(
            RequestContext context,
            List<Message> messages,
            List<ToolDefinition> availableTools) {
        LLMProvider provider = route(context);
        boolean usedMain = isMainProvider(provider);
        try {
            GenerationResult result = provider.generate(context, messages, availableTools);
            if (usedMain) {
                consecutiveMainFailures.set(0);
            }
            return result;
        } catch (RuntimeException e) {
            if (usedMain) {
                onMainFailure();
            }
            throw e;
        }
    }

    @Override
    public GenerationResult generateStreaming(
            RequestContext context,
            List<Message> messages,
            List<ToolDefinition> availableTools,
            TokenSink sink) {
        LLMProvider provider = route(context);
        boolean usedMain = isMainProvider(provider);
        try {
            GenerationResult result = provider.generateStreaming(context, messages, availableTools, sink);
            if (usedMain) {
                consecutiveMainFailures.set(0);
            }
            return result;
        } catch (RuntimeException e) {
            if (usedMain) {
                onMainFailure();
            }
            throw e;
        }
    }

    private boolean isMainProvider(LLMProvider provider) {
        return provider == routes.get(ProviderTaskType.MAIN);
    }

    private LLMProvider route(RequestContext context) {
        ProviderTaskType taskType = context.providerTaskType();
        LLMProvider selected = routes.getOrDefault(taskType, routes.get(ProviderTaskType.MAIN));
        if (selected == null) {
            throw new IllegalStateException("未配置 Provider 路由: " + taskType);
        }
        if (taskType == ProviderTaskType.MAIN
                && fallback != null
                && consecutiveMainFailures.get() >= mainFailureThreshold) {
            log.warn("[RoutingProvider] 主模型连续失败 {} 次，fallback 到 {}",
                    consecutiveMainFailures.get(), fallback.modelId());
            return fallback;
        }
        return selected;
    }

    private void onMainFailure() {
        int failures = consecutiveMainFailures.incrementAndGet();
        log.warn("[RoutingProvider] 主模型失败计数: {}", failures);
    }

    int consecutiveMainFailures() {
        return consecutiveMainFailures.get();
    }
}

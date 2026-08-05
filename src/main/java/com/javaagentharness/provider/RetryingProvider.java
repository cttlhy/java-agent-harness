package com.javaagentharness.provider;

import com.javaagentharness.context.RequestContext;
import com.javaagentharness.schema.GenerationResult;
import com.javaagentharness.schema.Message;
import com.javaagentharness.schema.ToolDefinition;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.SocketTimeoutException;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeoutException;

/**
 * 包装真实 {@link LLMProvider} 的装饰器：对 429 / 5xx / 网络超时做指数退避 + 抖动重试。
 * <p>
 * 对齐 {@link com.javaagentharness.observability.CostTracker} 的装饰器风格；每次重试前检查
 * {@link RequestContext#isCancelled()} 与 {@link RequestContext#isPastDeadline()}。
 */
public final class RetryingProvider implements LLMProvider {

    private static final Logger log = LoggerFactory.getLogger(RetryingProvider.class);

    static final int DEFAULT_MAX_RETRIES = 3;
    static final long BASE_DELAY_MS = 500L;
    static final long MAX_DELAY_MS = 8_000L;

    private final LLMProvider nextProvider;
    private final int maxRetries;

    public RetryingProvider(LLMProvider nextProvider) {
        this(nextProvider, DEFAULT_MAX_RETRIES);
    }

    public RetryingProvider(LLMProvider nextProvider, int maxRetries) {
        this.nextProvider = Objects.requireNonNull(nextProvider, "nextProvider");
        if (maxRetries < 0) {
            throw new IllegalArgumentException("maxRetries 不能为负数");
        }
        this.maxRetries = maxRetries;
    }

    @Override
    public String modelId() {
        return nextProvider.modelId();
    }

    @Override
    public GenerationResult generate(
            RequestContext context,
            List<Message> messages,
            List<ToolDefinition> availableTools) {
        return withRetry(context, () -> nextProvider.generate(context, messages, availableTools));
    }

    @Override
    public GenerationResult generateStreaming(
            RequestContext context,
            List<Message> messages,
            List<ToolDefinition> availableTools,
            TokenSink sink) {
        return withRetry(context,
                () -> nextProvider.generateStreaming(context, messages, availableTools, sink));
    }

    private GenerationResult withRetry(RequestContext context, ApiCall call) {
        RuntimeException last = null;
        for (int attempt = 0; attempt <= maxRetries; attempt++) {
            if (attempt > 0) {
                if (context.isCancelled()) {
                    throw new IllegalStateException("请求已取消");
                }
                if (context.isPastDeadline()) {
                    throw new IllegalStateException("请求已超过 deadline");
                }
                sleep(backoffDelayMs(attempt));
            }
            try {
                return call.invoke();
            } catch (RuntimeException e) {
                last = e;
                if (attempt >= maxRetries || !isRetryable(e)) {
                    throw e;
                }
                log.warn("[RetryingProvider] 可重试失败 (attempt {}/{}): {}",
                        attempt + 1, maxRetries + 1, rootMessage(e));
            }
        }
        throw last == null ? new IllegalStateException("重试耗尽") : last;
    }

    static boolean isRetryable(Throwable error) {
        Throwable cur = error;
        while (cur != null) {
            if (cur instanceof SocketTimeoutException
                    || cur instanceof TimeoutException
                    || cur instanceof IOException) {
                return true;
            }
            String msg = cur.getMessage();
            if (msg != null) {
                String lower = msg.toLowerCase(Locale.ROOT);
                if (containsHttpStatus(lower, 429)
                        || containsHttpStatus(lower, 500)
                        || containsHttpStatus(lower, 502)
                        || containsHttpStatus(lower, 503)
                        || containsHttpStatus(lower, 504)
                        || lower.contains("rate limit")
                        || lower.contains("too many requests")
                        || lower.contains("timeout")
                        || lower.contains("timed out")
                        || lower.contains("connection reset")
                        || lower.contains("connection refused")
                        || lower.contains("temporarily unavailable")
                        || lower.contains("service unavailable")) {
                    return true;
                }
            }
            cur = cur.getCause();
        }
        return false;
    }

    private static boolean containsHttpStatus(String lowerMessage, int status) {
        return lowerMessage.contains(String.valueOf(status))
                || lowerMessage.contains("status " + status)
                || lowerMessage.contains("status=" + status)
                || lowerMessage.contains("http " + status);
    }

    static long backoffDelayMs(int attempt) {
        long exp = BASE_DELAY_MS * (1L << Math.min(attempt - 1, 6));
        long capped = Math.min(exp, MAX_DELAY_MS);
        long jitter = ThreadLocalRandom.current().nextLong(capped / 2, capped + 1);
        return Math.max(BASE_DELAY_MS, jitter);
    }

    private static void sleep(long delayMs) {
        try {
            Thread.sleep(delayMs);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("重试等待被中断", e);
        }
    }

    private static String rootMessage(Throwable error) {
        Throwable cur = error;
        while (cur.getCause() != null) {
            cur = cur.getCause();
        }
        return cur.getMessage();
    }

    @FunctionalInterface
    interface ApiCall {
        GenerationResult invoke();
    }
}

package com.javaagentharness.provider;

import com.javaagentharness.context.BackgroundRequestContext;
import com.javaagentharness.context.CancellableRequestContext;
import com.javaagentharness.context.RequestContext;
import com.javaagentharness.schema.GenerationResult;
import com.javaagentharness.schema.Message;
import com.javaagentharness.schema.Role;
import com.javaagentharness.schema.ToolDefinition;
import org.junit.jupiter.api.Test;

import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RetryingProviderTest {

    @Test
    void retriesOn429ThenSucceeds() {
        AtomicInteger attempts = new AtomicInteger();
        LLMProvider inner = new LLMProvider() {
            @Override
            public GenerationResult generate(
                    RequestContext context,
                    List<Message> messages,
                    List<ToolDefinition> availableTools) {
                if (attempts.incrementAndGet() < 3) {
                    throw new IllegalStateException("HTTP 429 Too Many Requests");
                }
                return GenerationResult.of(new Message(Role.ASSISTANT, "ok"));
            }
        };

        RetryingProvider retrying = new RetryingProvider(inner, 3);
        GenerationResult result = retrying.generate(
                BackgroundRequestContext.INSTANCE,
                List.of(new Message(Role.USER, "hi")),
                Collections.emptyList());

        assertThat(result.message().getContent()).isEqualTo("ok");
        assertThat(attempts.get()).isEqualTo(3);
    }

    @Test
    void doesNotRetryWhenCancelledBeforeRetry() {
        AtomicInteger attempts = new AtomicInteger();
        CancellableRequestContext ctx = new CancellableRequestContext();
        LLMProvider inner = new LLMProvider() {
            @Override
            public GenerationResult generate(
                    RequestContext context,
                    List<Message> messages,
                    List<ToolDefinition> availableTools) {
                attempts.incrementAndGet();
                throw new IllegalStateException("HTTP 503 Service Unavailable");
            }
        };

        RetryingProvider retrying = new RetryingProvider(inner, 3);
        ctx.cancel();

        assertThatThrownBy(() -> retrying.generate(
                ctx,
                List.of(new Message(Role.USER, "hi")),
                Collections.emptyList()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("取消");
        assertThat(attempts.get()).isEqualTo(1);
    }

    @Test
    void detectsRetryableErrors() {
        assertThat(RetryingProvider.isRetryable(new IllegalStateException("HTTP 429 rate limit")))
                .isTrue();
        assertThat(RetryingProvider.isRetryable(new IllegalStateException("HTTP 500 internal")))
                .isTrue();
        assertThat(RetryingProvider.isRetryable(new IllegalStateException("validation failed")))
                .isFalse();
    }

    @Test
    void backoffUsesJitterWithinBounds() {
        long delay = RetryingProvider.backoffDelayMs(2);
        assertThat(delay).isBetween(RetryingProvider.BASE_DELAY_MS, RetryingProvider.MAX_DELAY_MS);
    }
}

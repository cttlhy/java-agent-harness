package com.javaagentharness.provider;

import com.javaagentharness.context.BackgroundRequestContext;
import com.javaagentharness.context.RequestContext;
import com.javaagentharness.schema.GenerationResult;
import com.javaagentharness.schema.Message;
import com.javaagentharness.schema.Role;
import com.javaagentharness.schema.ToolDefinition;
import org.junit.jupiter.api.Test;

import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

class RoutingProviderTest {

    @Test
    void routesSubagentTaskToDedicatedProvider() {
        AtomicInteger mainCalls = new AtomicInteger();
        AtomicInteger subCalls = new AtomicInteger();

        LLMProvider main = countingProvider(mainCalls, "main");
        LLMProvider sub = countingProvider(subCalls, "sub");

        RoutingProvider routing = new RoutingProvider(
                main,
                null,
                Map.of(ProviderTaskType.SUBAGENT, sub),
                2);

        RequestContext subCtx = BackgroundRequestContext.INSTANCE
                .withProviderTaskType(ProviderTaskType.SUBAGENT);
        routing.generate(subCtx, List.of(new Message(Role.USER, "task")), Collections.emptyList());

        assertThat(mainCalls.get()).isZero();
        assertThat(subCalls.get()).isEqualTo(1);
    }

    @Test
    void fallsBackAfterConsecutiveMainFailures() {
        AtomicInteger mainCalls = new AtomicInteger();
        AtomicInteger fallbackCalls = new AtomicInteger();

        LLMProvider main = new LLMProvider() {
            @Override
            public String modelId() {
                return "main";
            }

            @Override
            public GenerationResult generate(
                    RequestContext context,
                    List<Message> messages,
                    List<ToolDefinition> availableTools) {
                mainCalls.incrementAndGet();
                throw new IllegalStateException("main down");
            }
        };
        LLMProvider fallback = countingProvider(fallbackCalls, "fallback");

        RoutingProvider routing = new RoutingProvider(main, fallback, Map.of(), 2);
        RequestContext ctx = BackgroundRequestContext.INSTANCE;

        try {
            routing.generate(ctx, List.of(new Message(Role.USER, "a")), Collections.emptyList());
        } catch (RuntimeException ignored) {
        }
        try {
            routing.generate(ctx, List.of(new Message(Role.USER, "b")), Collections.emptyList());
        } catch (RuntimeException ignored) {
        }

        routing.generate(ctx, List.of(new Message(Role.USER, "c")), Collections.emptyList());

        assertThat(mainCalls.get()).isEqualTo(2);
        assertThat(fallbackCalls.get()).isEqualTo(1);
        assertThat(routing.consecutiveMainFailures()).isGreaterThanOrEqualTo(2);
    }

    private static LLMProvider countingProvider(AtomicInteger counter, String modelId) {
        return new LLMProvider() {
            @Override
            public String modelId() {
                return modelId;
            }

            @Override
            public GenerationResult generate(
                    RequestContext context,
                    List<Message> messages,
                    List<ToolDefinition> availableTools) {
                counter.incrementAndGet();
                return GenerationResult.of(new Message(Role.ASSISTANT, modelId));
            }
        };
    }
}

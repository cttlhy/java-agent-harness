package com.javaagentharness.engine;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.javaagentharness.context.BackgroundRequestContext;
import com.javaagentharness.context.RequestContext;
import com.javaagentharness.provider.LLMProvider;
import com.javaagentharness.schema.GenerationResult;
import com.javaagentharness.schema.Message;
import com.javaagentharness.schema.Role;
import com.javaagentharness.schema.ToolCall;
import com.javaagentharness.schema.ToolDefinition;
import com.javaagentharness.tools.BaseTool;
import com.javaagentharness.tools.DefaultRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

class LoopToolConcurrencyTest {

    @TempDir
    Path tempDir;

    @Test
    void runsReadOnlyToolsInParallelButSideEffectToolsSerially() {
        AtomicInteger activeReads = new AtomicInteger();
        AtomicInteger maxActiveReads = new AtomicInteger();
        CyclicBarrier readBarrier = new CyclicBarrier(2);

        AtomicInteger activeWrites = new AtomicInteger();
        AtomicInteger maxActiveWrites = new AtomicInteger();
        CyclicBarrier writeBarrier = new CyclicBarrier(2);
        List<String> writeOrder = new CopyOnWriteArrayList<>();

        BaseTool readTool = trackingTool(
                "read_probe", true, activeReads, maxActiveReads, readBarrier, null);
        BaseTool writeTool = trackingTool(
                "write_probe", false, activeWrites, maxActiveWrites, writeBarrier, writeOrder);

        List<ToolCall> calls = List.of(
                call("r1", "read_probe"),
                call("r2", "read_probe"),
                call("w1", "write_probe"),
                call("w2", "write_probe"));
        runOneToolTurn(calls, readTool, writeTool);

        assertThat(maxActiveReads.get()).isEqualTo(2);
        assertThat(maxActiveWrites.get()).isEqualTo(1);
        assertThat(writeOrder).containsExactly("w1", "w2");
    }

    private void runOneToolTurn(List<ToolCall> calls, BaseTool... tools) {
        AtomicInteger generations = new AtomicInteger();
        LLMProvider provider = (context, messages, availableTools) -> {
            if (generations.getAndIncrement() == 0) {
                return GenerationResult.of(new Message(Role.ASSISTANT, "", calls, null));
            }
            return GenerationResult.of(new Message(Role.ASSISTANT, "done"));
        };

        DefaultRegistry registry = DefaultRegistry.newRegistry();
        for (BaseTool tool : tools) {
            registry.register(tool);
        }
        Loop loop = new Loop(provider, ignored -> registry);
        Session session = new Session("tool-concurrency", tempDir.toString(), List.of(), false);
        session.append(new Message(Role.USER, "run"));

        int turns = loop.run(BackgroundRequestContext.INSTANCE, session, null).turnCount();

        assertThat(turns).isEqualTo(2);
    }

    private static BaseTool trackingTool(
            String name,
            boolean readOnly,
            AtomicInteger active,
            AtomicInteger maxActive,
            CyclicBarrier barrier,
            List<String> order) {
        ToolDefinition definition = new ToolDefinition(
                name,
                "并发测试工具",
                JsonNodeFactory.instance.objectNode().put("type", "object"));
        return new BaseTool() {
            @Override
            public String name() {
                return name;
            }

            @Override
            public ToolDefinition definition() {
                return definition;
            }

            @Override
            public boolean isReadOnly() {
                return readOnly;
            }

            @Override
            public String execute(RequestContext context, JsonNode args) {
                String id = args.path("id").asText();
                if (order != null) {
                    order.add(id);
                }
                int now = active.incrementAndGet();
                maxActive.accumulateAndGet(now, Math::max);
                try {
                    barrier.await(150, TimeUnit.MILLISECONDS);
                } catch (Exception ignored) {
                    // 串行执行时屏障必然超时；并行执行时两次调用会同时通过。
                } finally {
                    active.decrementAndGet();
                }
                return id;
            }
        };
    }

    private static ToolCall call(String id, String name) {
        return new ToolCall(
                id,
                name,
                JsonNodeFactory.instance.objectNode().put("id", id));
    }
}

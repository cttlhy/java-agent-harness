package com.javaagentharness.engine;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.javaagentharness.context.BackgroundRequestContext;
import com.javaagentharness.memory.Compactor;
import com.javaagentharness.memory.ModelProfile;
import com.javaagentharness.provider.LLMProvider;
import com.javaagentharness.schema.GenerationResult;
import com.javaagentharness.schema.Message;
import com.javaagentharness.schema.Role;
import com.javaagentharness.schema.ToolCall;
import com.javaagentharness.schema.ToolDefinition;
import com.javaagentharness.schema.Usage;
import com.javaagentharness.tools.DefaultRegistry;
import com.javaagentharness.tools.ReadFileTool;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

class LoopBudgetTest {

    @TempDir
    Path tempDir;

    @Test
    void runHaltsBeforeNextTurnWhenTokenBudgetExceeded() throws Exception {
        Files.writeString(tempDir.resolve("note.txt"), "hi");

        AtomicInteger llmCalls = new AtomicInteger();
        LLMProvider provider = new LLMProvider() {
            @Override
            public String modelId() {
                return "mock-budget";
            }

            @Override
            public GenerationResult generate(
                    com.javaagentharness.context.RequestContext context,
                    List<Message> messages,
                    List<ToolDefinition> availableTools) {
                llmCalls.incrementAndGet();
                return GenerationResult.of(
                        new Message(
                                Role.ASSISTANT,
                                "继续读",
                                List.of(new ToolCall(
                                        "c1",
                                        "read_file",
                                        JsonNodeFactory.instance.objectNode()
                                                .put("path", "note.txt"))),
                                null),
                        new Usage(80, 40, 120));
            }
        };

        var registry = DefaultRegistry.newRegistry();
        registry.register(new ReadFileTool(tempDir.toString()));

        Loop loop = new Loop(
                provider,
                ignored -> registry,
                false,
                Compactor.withDefaults(),
                ModelProfile.forModel(provider.modelId()),
                null,
                new RunBudget(30, 100, 0));

        Session session = new Session("budget-test", tempDir.toString(), List.of(), false);
        session.append(new Message(Role.USER, "读一下 note.txt"));

        int turns = loop.run(BackgroundRequestContext.INSTANCE, session, null).turnCount();

        // Turn1 消耗 120 token；Turn2 开局熔断后强制无工具收尾（再打 1 次 LLM）
        assertThat(llmCalls.get()).isEqualTo(2);
        assertThat(turns).isEqualTo(1);
        assertThat(session.getWorkingMemory().stream()
                .map(Message::getContent)
                .filter(c -> c != null && c.contains("Token 预算"))
                .findFirst()).isPresent();
    }

    @Test
    void runHaltsWhenSessionCostBudgetExceeded() throws Exception {
        Files.writeString(tempDir.resolve("note.txt"), "hi");

        AtomicInteger llmCalls = new AtomicInteger();
        LLMProvider provider = new LLMProvider() {
            @Override
            public String modelId() {
                return "mock-cost";
            }

            @Override
            public GenerationResult generate(
                    com.javaagentharness.context.RequestContext context,
                    List<Message> messages,
                    List<ToolDefinition> availableTools) {
                llmCalls.incrementAndGet();
                return GenerationResult.of(
                        new Message(
                                Role.ASSISTANT,
                                "继续",
                                List.of(new ToolCall(
                                        "c1",
                                        "read_file",
                                        JsonNodeFactory.instance.objectNode()
                                                .put("path", "note.txt"))),
                                null),
                        new Usage(10, 10, 20));
            }
        };

        var registry = DefaultRegistry.newRegistry();
        registry.register(new ReadFileTool(tempDir.toString()));

        Loop loop = new Loop(
                provider,
                ignored -> registry,
                false,
                Compactor.withDefaults(),
                ModelProfile.forModel(provider.modelId()),
                null,
                new RunBudget(30, 0, 0.01));

        Session session = new Session("cost-test", tempDir.toString(), List.of(), false);
        session.append(new Message(Role.USER, "任务"));
        // 模拟 CostTracker 已记账
        session.recordUsage(1000, 1000, 0.02);

        int turns = loop.run(BackgroundRequestContext.INSTANCE, session, null).turnCount();

        // 开局即费用熔断，仍会强制无工具收尾打 1 次 LLM
        assertThat(llmCalls.get()).isEqualTo(1);
        assertThat(turns).isZero();
        assertThat(session.getWorkingMemory().stream()
                .map(Message::getContent)
                .filter(c -> c != null && c.contains("费用预算"))
                .findFirst()).isPresent();
    }
}

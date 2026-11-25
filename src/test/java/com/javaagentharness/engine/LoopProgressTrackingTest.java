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
import com.javaagentharness.tools.DefaultRegistry;
import com.javaagentharness.tools.ReadFileTool;
import com.javaagentharness.tools.TodoStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class LoopProgressTrackingTest {

    @TempDir
    Path tempDir;

    @Test
    void planModeHoldsOnceWhenOpenTodosRemain() throws Exception {
        TodoStore.save(tempDir.toString(), "gate", List.of(
                new TodoStore.TodoItem("1", "把 version 改成 v2", "pending")));

        List<List<Message>> prompts = new ArrayList<>();
        LLMProvider provider = (context, messages, tools) -> {
            prompts.add(List.copyOf(messages));
            String text = prompts.size() == 1 ? "已经完成了" : "这项先不做，原因是缺发布窗口";
            return GenerationResult.of(new Message(Role.ASSISTANT, text), null);
        };

        RunResult result = loop(provider, true, RunBudget.turnsOnly(6))
                .run(BackgroundRequestContext.INSTANCE, session("gate", "把 config 的 version 改成 v2"), null);

        assertThat(result.outcome()).isEqualTo(RunResult.Outcome.COMPLETED);
        assertThat(result.turnCount()).isEqualTo(2);
        assertThat(prompts).hasSize(2);
        assertThat(prompts.get(1))
                .anyMatch(m -> m.getContent() != null && m.getContent().contains("[COMPLETION GATE]"));
        assertThat(prompts.get(1))
                .anyMatch(m -> m.getContent() != null && m.getContent().contains("把 version 改成 v2"));
        long gates = prompts.get(1).stream()
                .filter(m -> m.getContent() != null && m.getContent().contains("[COMPLETION GATE]"))
                .count();
        assertThat(gates).isEqualTo(1);
    }

    @Test
    void finishedTodosDoNotHold() throws Exception {
        TodoStore.save(tempDir.toString(), "done", List.of(
                new TodoStore.TodoItem("1", "改版本号", "completed")));

        List<List<Message>> prompts = new ArrayList<>();
        LLMProvider provider = (context, messages, tools) -> {
            prompts.add(List.copyOf(messages));
            return GenerationResult.of(new Message(Role.ASSISTANT, "完成"), null);
        };

        RunResult result = loop(provider, true, RunBudget.turnsOnly(4))
                .run(BackgroundRequestContext.INSTANCE, session("done", "改版本号"), null);

        assertThat(result.outcome()).isEqualTo(RunResult.Outcome.COMPLETED);
        assertThat(result.turnCount()).isEqualTo(1);
        assertThat(prompts.get(0))
                .noneMatch(m -> m.getContent() != null && m.getContent().contains("[COMPLETION GATE]"));
    }

    @Test
    void gateStaysOffOutsidePlanMode() throws Exception {
        TodoStore.save(tempDir.toString(), "free", List.of(
                new TodoStore.TodoItem("1", "还没做", "pending")));

        List<List<Message>> prompts = new ArrayList<>();
        LLMProvider provider = (context, messages, tools) -> {
            prompts.add(List.copyOf(messages));
            return GenerationResult.of(new Message(Role.ASSISTANT, "完成"), null);
        };

        RunResult result = loop(provider, false, RunBudget.turnsOnly(4))
                .run(BackgroundRequestContext.INSTANCE, session("free", "随便做点事"), null);

        assertThat(result.turnCount()).isEqualTo(1);
        assertThat(result.outcome()).isEqualTo(RunResult.Outcome.COMPLETED);
        assertThat(prompts).hasSize(1);
    }

    @Test
    void recitesGoalWhenTodosDoNotMove() throws Exception {
        Files.writeString(tempDir.resolve("note.txt"), "hi");
        TodoStore.save(tempDir.toString(), "stall", List.of(
                new TodoStore.TodoItem("1", "改 version", "pending")));

        List<List<Message>> prompts = new ArrayList<>();
        LLMProvider provider = (context, messages, tools) -> {
            prompts.add(List.copyOf(messages));
            return GenerationResult.of(
                    new Message(Role.ASSISTANT, "再读一次", List.of(new ToolCall(
                            "c1",
                            "read_file",
                            JsonNodeFactory.instance.objectNode().put("path", "note.txt"))),
                            null),
                    null);
        };

        DefaultRegistry registry = DefaultRegistry.newRegistry();
        registry.register(new ReadFileTool(tempDir.toString()));
        Loop engine = new Loop(
                provider,
                ignored -> registry,
                true,
                Compactor.withDefaults(),
                ModelProfile.forModel("mock-stall"),
                null,
                RunBudget.turnsOnly(5));

        RunResult result = engine.run(
                BackgroundRequestContext.INSTANCE,
                session("stall", "只把 version 改成 v2，不要顺手重构"),
                null);

        assertThat(result.turnCount()).isEqualTo(5);
        assertThat(prompts.get(3))
                .noneMatch(m -> m.getContent() != null && m.getContent().contains("[PROGRESS RECITATION]"));
        assertThat(prompts.get(4))
                .anyMatch(m -> m.getContent() != null
                        && m.getContent().contains("[PROGRESS RECITATION]")
                        && m.getContent().contains("只把 version 改成 v2"));
    }

    private Loop loop(LLMProvider provider, boolean planMode, RunBudget budget) {
        DefaultRegistry registry = DefaultRegistry.newRegistry();
        return new Loop(
                provider,
                ignored -> registry,
                planMode,
                Compactor.withDefaults(),
                ModelProfile.forModel("mock-progress"),
                null,
                budget);
    }

    private Session session(String id, String goal) {
        Session session = new Session(id, tempDir.toString(), List.of(), false);
        session.append(new Message(Role.USER, goal));
        return session;
    }
}

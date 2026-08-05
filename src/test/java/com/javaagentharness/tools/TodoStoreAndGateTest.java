package com.javaagentharness.tools;

import com.javaagentharness.schema.ToolDefinition;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TodoStoreAndGateTest {

    @TempDir
    Path workDir;

    @Test
    void savesAndFormatsSnapshot() throws Exception {
        List<TodoStore.TodoItem> items = List.of(
                new TodoStore.TodoItem("1", "写文件", "pending"),
                new TodoStore.TodoItem("2", "跑测试", "completed"));
        TodoStore.save(workDir.toString(), "sess-1", items);

        assertTrue(TodoStore.todosFile(workDir.toString(), "sess-1").toFile().exists());
        String snap = TodoStore.formatSnapshot(workDir.toString(), "sess-1");
        assertTrue(snap.contains("[ ] 1: 写文件"));
        assertTrue(snap.contains("[x] 2: 跑测试"));
    }

    @Test
    void hidesSpawnWhenDepthPositive() {
        ToolGate gate = new ToolGate();
        List<ToolDefinition> all = List.of(
                new ToolDefinition("read_file", "r", null),
                new ToolDefinition("spawn_subagent", "s", null),
                new ToolDefinition("todo_write", "t", null));

        var filtered = gate.filter(all, new com.javaagentharness.context.RequestContext() {
            @Override
            public boolean isCancelled() {
                return false;
            }

            @Override
            public int spawnDepth() {
                return 1;
            }
        }, ToolGate.GateOptions.plan(true));

        assertEquals(2, filtered.size());
        assertTrue(filtered.stream().noneMatch(d -> d.name().equals("spawn_subagent")));
        assertTrue(filtered.stream().anyMatch(d -> d.name().equals("todo_write")));
    }

    @Test
    void planModeHidesWriteAndBash() {
        ToolGate gate = new ToolGate();
        List<ToolDefinition> all = List.of(
                new ToolDefinition("read_file", "r", null),
                new ToolDefinition("write_file", "w", null),
                new ToolDefinition("bash", "b", null),
                new ToolDefinition("todo_write", "t", null));

        var filtered = gate.filter(all, null, ToolGate.GateOptions.plan(true));
        assertTrue(filtered.stream().anyMatch(d -> d.name().equals("read_file")));
        assertTrue(filtered.stream().anyMatch(d -> d.name().equals("todo_write")));
        assertFalse(filtered.stream().anyMatch(d -> d.name().equals("write_file")));
        assertFalse(filtered.stream().anyMatch(d -> d.name().equals("bash")));
    }
}

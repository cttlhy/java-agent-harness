package com.javaagentharness.engine;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.javaagentharness.context.BackgroundRequestContext;
import com.javaagentharness.demo.MockProvider;
import com.javaagentharness.memory.Compactor;
import com.javaagentharness.memory.ModelProfile;
import com.javaagentharness.provider.LLMProvider;
import com.javaagentharness.schema.GenerationResult;
import com.javaagentharness.schema.Message;
import com.javaagentharness.schema.Role;
import com.javaagentharness.schema.SubagentReport;
import com.javaagentharness.schema.ToolCall;
import com.javaagentharness.schema.ToolDefinition;
import com.javaagentharness.schema.Usage;
import com.javaagentharness.tools.DefaultRegistry;
import com.javaagentharness.tools.ReadFileTool;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

class LoopRunSubTest {

    @TempDir
    Path tempDir;

    @Test
    void collectTouchedFilesExtractsPaths() {
        Set<String> out = new LinkedHashSet<>();
        Loop.collectTouchedFiles(List.of(
                new ToolCall("1", "read_file",
                        JsonNodeFactory.instance.objectNode().put("path", "a.txt")),
                new ToolCall("2", "bash",
                        JsonNodeFactory.instance.objectNode().put("command", "ls")),
                new ToolCall("3", "edit_file",
                        JsonNodeFactory.instance.objectNode()
                                .put("path", "b.txt")
                                .put("old_string", "x")
                                .put("new_string", "y"))), out);
        assertThat(out).containsExactly("a.txt", "b.txt");
    }

    @Test
    void runSubAggregatesUsageAndTracksFiles() throws Exception {
        Files.writeString(tempDir.resolve("secret.txt"), "password=42");

        AtomicInteger turn = new AtomicInteger();
        LLMProvider provider = new LLMProvider() {
            @Override
            public String modelId() {
                return "mock-sub";
            }

            @Override
            public GenerationResult generate(
                    com.javaagentharness.context.RequestContext context,
                    List<Message> messages,
                    List<ToolDefinition> availableTools) {
                int t = turn.incrementAndGet();
                if (t == 1) {
                    return GenerationResult.of(
                            new Message(
                                    Role.ASSISTANT,
                                    "读取文件",
                                    List.of(new ToolCall(
                                            "c1",
                                            "read_file",
                                            JsonNodeFactory.instance.objectNode()
                                                    .put("path", "secret.txt"))),
                                    null),
                            new Usage(100, 10, 110));
                }
                return GenerationResult.of(
                        new Message(Role.ASSISTANT, "密码是 42"),
                        new Usage(80, 20, 100));
            }
        };

        var registry = DefaultRegistry.newRegistry();
        registry.register(new ReadFileTool(tempDir.toString()));

        Loop loop = new Loop(
                provider,
                ignored -> registry,
                false,
                Compactor.withDefaults(),
                ModelProfile.forModel(provider.modelId()));

        SubagentReport report = loop.runSub(
                BackgroundRequestContext.INSTANCE.withSpawnDepth(1),
                "找出密码",
                registry,
                null);

        assertThat(report.success()).isTrue();
        assertThat(report.summary()).contains("密码是 42");
        assertThat(report.filesTouched()).containsExactly("secret.txt");
        assertThat(report.usage()).isEqualTo(new Usage(180, 30, 210));
    }

    @Test
    void runSubWithMockProviderReturnsSuccess() throws Exception {
        var registry = DefaultRegistry.newRegistry();
        // MockProvider 会调 bash；无 bash 工具时第一轮仍会请求 bash，第二轮总结
        // 这里用空 registry：第一轮调不存在的工具也无所谓，第二轮返回文本
        // 实际 MockProvider 在 availableTools 非空时才走 bash 分支
        registry.register(new com.javaagentharness.demo.BashMockTool());

        Loop loop = new Loop(
                new MockProvider(),
                ignored -> registry,
                false,
                Compactor.withDefaults(),
                ModelProfile.forModel("mock"));

        SubagentReport report = loop.runSub(
                BackgroundRequestContext.INSTANCE,
                "列出文件",
                registry,
                null);

        assertThat(report.success()).isTrue();
        assertThat(report.summary()).contains("任务完成");
        assertThat(report.usage().isPresent()).isTrue();
    }
}

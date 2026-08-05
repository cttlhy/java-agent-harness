package com.javaagentharness.tools;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.javaagentharness.context.BackgroundRequestContext;
import com.javaagentharness.context.ToolException;
import com.javaagentharness.schema.ToolCall;
import com.javaagentharness.schema.ToolResult;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class BashToolTest {

    private final Path workDir = Path.of(".").toAbsolutePath().normalize();

    @Test
    void grepNoMatchIsSuccessWithExitOne() throws Exception {
        assumeBashAvailable();
        BashTool tool = new BashTool(workDir.toString());
        ToolCall call = new ToolCall(
                "tc-1",
                "bash",
                JsonNodeFactory.instance.objectNode()
                        .put("command", "printf 'hello\\n' | grep 'definitely-not-present-xyz'"));

        ToolResult result = tool.run(BackgroundRequestContext.INSTANCE, call);

        assertThat(result.isError()).isFalse();
        assertThat(result.exitCode()).isEqualTo(1);
        assertThat(result.output()).contains("exit=1");
        assertThat(result.output()).contains("未找到匹配");
    }

    @Test
    void echoSucceedsWithExitZero() throws Exception {
        assumeBashAvailable();
        BashTool tool = new BashTool(workDir.toString());
        ToolCall call = new ToolCall(
                "tc-1",
                "bash",
                JsonNodeFactory.instance.objectNode().put("command", "echo hello"));

        ToolResult result = tool.run(BackgroundRequestContext.INSTANCE, call);

        assertThat(result.isError()).isFalse();
        assertThat(result.exitCode()).isEqualTo(0);
        assertThat(result.output()).contains("hello");
    }

    @Test
    void unknownCommandThrowsToolException() {
        assumeBashAvailable();
        BashTool tool = new BashTool(workDir.toString());
        ToolCall call = new ToolCall(
                "tc-1",
                "bash",
                JsonNodeFactory.instance.objectNode()
                        .put("command", "javaagentharness_nonexistent_cmd_xyz_123"));

        assertThatThrownBy(() -> tool.run(BackgroundRequestContext.INSTANCE, call))
                .isInstanceOf(ToolException.class)
                .hasMessageContaining("退出码");
    }

    @Test
    void oversizedOutputSpillsToArtifact() throws Exception {
        assumeBashAvailable();
        // 不用 @TempDir：Windows 上 Process.cwd 会锁住目录导致 JUnit 清理失败
        Path tempWorkDir = Files.createTempDirectory("bash-spill-");
        try {
            int spillSize = ArtifactStore.SPILL_THRESHOLD_BYTES + 500;
            BashTool tool = new BashTool(tempWorkDir.toString());
            ToolCall call = new ToolCall(
                    "bash-large",
                    "bash",
                    JsonNodeFactory.instance.objectNode()
                            .put("command", "yes X | head -c " + spillSize));

            ToolResult result = tool.run(BackgroundRequestContext.INSTANCE, call);

            assertThat(result.isError()).isFalse();
            Path artifact = ArtifactStore.artifactPath(tempWorkDir.toString(), "default", "bash-large");
            assertThat(Files.isRegularFile(artifact)).isTrue();
            String artifactText = Files.readString(artifact, java.nio.charset.StandardCharsets.UTF_8);
            assertThat(artifactText.length()).isGreaterThanOrEqualTo(spillSize);
            assertThat(artifactText).contains("X");

            String output = result.output();
            assertThat(output).contains("bash grep/sed");
            assertThat(output).contains("完整 artifact 路径:");
            assertThat(output).contains(artifact.toAbsolutePath().normalize().toString());
            assertThat(result.content().stream()
                    .anyMatch(b -> b instanceof com.javaagentharness.schema.ContentBlock.FileRef)).isTrue();
        } finally {
            try (var walk = Files.walk(tempWorkDir)) {
                walk.sorted(java.util.Comparator.reverseOrder()).forEach(p -> {
                    try {
                        Files.deleteIfExists(p);
                    } catch (Exception ignored) {
                        // best-effort on Windows
                    }
                });
            }
        }
    }

    private static void assumeBashAvailable() {
        try {
            Process p = new ProcessBuilder("bash", "-c", "true").start();
            boolean finished = p.waitFor(5, java.util.concurrent.TimeUnit.SECONDS);
            Assumptions.assumeTrue(finished && p.exitValue() == 0, "bash 不可用，跳过");
        } catch (Exception e) {
            Assumptions.assumeTrue(false, "bash 不可用，跳过: " + e.getMessage());
        }
    }
}

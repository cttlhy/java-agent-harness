package com.javaagentharness.tools;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.javaagentharness.context.BackgroundRequestContext;
import com.javaagentharness.schema.ToolCall;
import com.javaagentharness.schema.ToolErrorCode;
import com.javaagentharness.schema.ToolOutcome;
import com.javaagentharness.schema.ToolResult;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

class WriteFileAndBashGuardTest {

    @TempDir
    Path workDir;

    @Test
    void writeFilePostCheckPasses() throws Exception {
        WriteFileTool tool = new WriteFileTool(workDir.toString());
        String result = tool.execute(
                BackgroundRequestContext.INSTANCE,
                JsonNodeFactory.instance.objectNode()
                        .put("path", "hello.txt")
                        .put("content", "hello world"));
        assertThat(result).contains("成功将内容写入");
        assertThat(result).contains("[POST] 回读校验通过");
        assertThat(Files.readString(workDir.resolve("hello.txt"), StandardCharsets.UTF_8))
                .isEqualTo("hello world");
    }

    @Test
    void bashTimeoutReturnsUnknownNotFailedRetry() throws Exception {
        assumeBashAvailable();
        // 不用 @TempDir：Windows 上 Process.cwd 会锁住目录导致 JUnit 清理失败
        Path tempWorkDir = Files.createTempDirectory("bash-timeout-");
        try {
            BashTool tool = new BashTool(tempWorkDir.toString(), 1);
            ToolResult result = tool.run(
                    BackgroundRequestContext.INSTANCE,
                    new ToolCall(
                            "tc-timeout",
                            "bash",
                            JsonNodeFactory.instance.objectNode().put("command", "sleep 8")));
            assertThat(result.isError()).isTrue();
            assertThat(result.isUnknown()).isTrue();
            assertThat(result.outcome()).isEqualTo(ToolOutcome.UNKNOWN);
            assertThat(result.errorCode()).isEqualTo(ToolErrorCode.BASH_TIMEOUT);
            assertThat(result.output()).contains("禁止原样重试");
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

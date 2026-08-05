package com.javaagentharness.tools;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.javaagentharness.context.BackgroundRequestContext;
import com.javaagentharness.schema.ToolCall;
import com.javaagentharness.schema.ToolResult;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

class ReadFileToolTest {

    @TempDir
    Path workDir;

    @Test
    void oversizedFileSpillsToArtifact() throws Exception {
        String payload = "L".repeat(ArtifactStore.SPILL_THRESHOLD_BYTES + 200);
        Path file = workDir.resolve("large.txt");
        Files.writeString(file, payload);

        ReadFileTool tool = new ReadFileTool(workDir.toString());
        ToolCall call = new ToolCall(
                "read-large",
                "read_file",
                JsonNodeFactory.instance.objectNode().put("path", "large.txt"));

        ToolResult result = tool.run(BackgroundRequestContext.INSTANCE, call);

        assertThat(result.isError()).isFalse();
        Path artifact = ArtifactStore.artifactPath(workDir.toString(), "default", "read-large");
        assertThat(Files.isRegularFile(artifact)).isTrue();
        assertThat(Files.readString(artifact, StandardCharsets.UTF_8)).isEqualTo(payload);

        String output = result.output();
        assertThat(output).contains("bash grep/sed");
        assertThat(output).contains("完整 artifact 路径:");
        assertThat(output).contains(artifact.toAbsolutePath().normalize().toString());
        assertThat(output.length()).isLessThan(payload.length());
    }

    @Test
    void smallFileReturnsContentDirectly() throws Exception {
        Files.writeString(workDir.resolve("small.txt"), "tiny");

        ReadFileTool tool = new ReadFileTool(workDir.toString());
        ToolCall call = new ToolCall(
                "read-small",
                "read_file",
                JsonNodeFactory.instance.objectNode().put("path", "small.txt"));

        ToolResult result = tool.run(BackgroundRequestContext.INSTANCE, call);

        assertThat(result.output()).isEqualTo("tiny");
        assertThat(Files.exists(
                ArtifactStore.artifactPath(workDir.toString(), "default", "read-small")))
                .isFalse();
    }
}

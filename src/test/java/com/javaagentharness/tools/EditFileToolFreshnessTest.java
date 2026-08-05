package com.javaagentharness.tools;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.javaagentharness.context.BackgroundRequestContext;
import com.javaagentharness.context.ToolException;
import com.javaagentharness.schema.ToolErrorCode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class EditFileToolFreshnessTest {

    @TempDir
    Path workDir;

    @AfterEach
    void tearDown() {
        FileFreshnessTracker.clearForWorkDir(workDir.toString());
    }

    @Test
    void editWithoutReadIsRejected() throws Exception {
        Files.writeString(workDir.resolve("f.txt"), "alpha", StandardCharsets.UTF_8);
        EditFileTool tool = new EditFileTool(workDir.toString());

        assertThatThrownBy(() -> tool.execute(
                BackgroundRequestContext.INSTANCE,
                JsonNodeFactory.instance.objectNode()
                        .put("path", "f.txt")
                        .put("old_text", "alpha")
                        .put("new_text", "beta")))
                .isInstanceOf(ToolException.class)
                .satisfies(ex -> assertThat(((ToolException) ex).getCode())
                        .isEqualTo(ToolErrorCode.EDIT_FILE_NOT_READ));
    }

    @Test
    void editAfterReadAndExternalChangeIsRejected() throws Exception {
        Path file = workDir.resolve("f.txt");
        Files.writeString(file, "alpha", StandardCharsets.UTF_8);

        ReadFileTool readTool = new ReadFileTool(workDir.toString());
        readTool.execute(
                BackgroundRequestContext.INSTANCE,
                JsonNodeFactory.instance.objectNode().put("path", "f.txt"));

        Files.writeString(file, "alpha\ninjected", StandardCharsets.UTF_8);

        EditFileTool editTool = new EditFileTool(workDir.toString());
        assertThatThrownBy(() -> editTool.execute(
                BackgroundRequestContext.INSTANCE,
                JsonNodeFactory.instance.objectNode()
                        .put("path", "f.txt")
                        .put("old_text", "alpha")
                        .put("new_text", "beta")))
                .isInstanceOf(ToolException.class)
                .satisfies(ex -> assertThat(((ToolException) ex).getCode())
                        .isEqualTo(ToolErrorCode.EDIT_FILE_STALE));
    }

    @Test
    void editAfterReadSucceeds() throws Exception {
        Path file = workDir.resolve("f.txt");
        Files.writeString(file, "alpha", StandardCharsets.UTF_8);

        ReadFileTool readTool = new ReadFileTool(workDir.toString());
        readTool.execute(
                BackgroundRequestContext.INSTANCE,
                JsonNodeFactory.instance.objectNode().put("path", "f.txt"));

        EditFileTool editTool = new EditFileTool(workDir.toString());
        String result = editTool.execute(
                BackgroundRequestContext.INSTANCE,
                JsonNodeFactory.instance.objectNode()
                        .put("path", "f.txt")
                        .put("old_text", "alpha")
                        .put("new_text", "beta"));

        assertThat(result).contains("成功编辑");
        assertThat(Files.readString(file, StandardCharsets.UTF_8)).isEqualTo("beta");
    }
}

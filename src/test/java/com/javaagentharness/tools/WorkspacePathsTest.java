package com.javaagentharness.tools;

import com.javaagentharness.context.ToolException;
import com.javaagentharness.schema.ToolErrorCode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WorkspacePathsTest {

    @TempDir
    Path workDir;

    @Test
    void allowsRelativePathInsideWorkspace() throws Exception {
        Path nested = workDir.resolve("src/main.java");
        Files.createDirectories(nested.getParent());
        Files.writeString(nested, "ok");

        Path resolved = WorkspacePaths.resolveInside(workDir.toString(), "src/main.java");
        assertEquals(nested.toAbsolutePath().normalize(), resolved);
    }

    @Test
    void blocksParentDirectoryEscape() {
        ToolException ex = assertThrows(
                ToolException.class,
                () -> WorkspacePaths.resolveInside(workDir.toString(), "../../etc/passwd"));
        assertEquals(ToolErrorCode.PATH_ESCAPE, ex.getCode());
        assertTrue(ex.getMessage().contains("工作区"));
    }

    @Test
    void blocksAbsolutePathOutsideWorkspace() {
        Path outside = workDir.getRoot().resolve("outside-escape.txt");
        ToolException ex = assertThrows(
                ToolException.class,
                () -> WorkspacePaths.resolveInside(workDir.toString(), outside.toString()));
        assertEquals(ToolErrorCode.PATH_ESCAPE, ex.getCode());
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    void blocksSymlinkEscape() throws Exception {
        Path outside = Files.createTempDirectory("outside-ws");
        Path outsideFile = outside.resolve("secret.txt");
        Files.writeString(outsideFile, "secret");

        Path link = workDir.resolve("link-out");
        Files.createSymbolicLink(link, outside);

        ToolException ex = assertThrows(
                ToolException.class,
                () -> WorkspacePaths.resolveInside(workDir.toString(), "link-out/secret.txt"));
        assertEquals(ToolErrorCode.PATH_ESCAPE, ex.getCode());
    }

    @Test
    void readFileToolSurfacesPathEscape() {
        ReadFileTool tool = new ReadFileTool(workDir.toString());
        ToolException ex = assertThrows(
                ToolException.class,
                () -> tool.execute(null, com.fasterxml.jackson.databind.node.JsonNodeFactory.instance
                        .objectNode()
                        .put("path", "../escape.txt")));
        assertEquals(ToolErrorCode.PATH_ESCAPE, ex.getCode());
    }
}

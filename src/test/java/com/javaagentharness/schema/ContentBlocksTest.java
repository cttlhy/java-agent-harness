package com.javaagentharness.schema;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ContentBlocksTest {

    @Test
    void rendersTextAndFileRef() {
        List<ContentBlock> blocks = List.of(
                new ContentBlock.Text("hello"),
                ContentBlock.FileRef.of("/tmp/a.txt", 12),
                ContentBlock.Meta.of("note", "use grep"));
        String text = ContentBlocks.renderText(blocks);
        assertTrue(text.contains("hello"));
        assertTrue(text.contains("完整 artifact 路径: /tmp/a.txt"));
        assertTrue(text.contains("[note] use grep"));
    }

    @Test
    void toolResultOutputCompat() {
        ToolResult result = ToolResult.ok("id-1", List.of(
                new ContentBlock.Text("body"),
                ContentBlock.FileRef.of("/abs/path.txt")));
        assertEquals(false, result.isError());
        assertTrue(result.output().contains("body"));
        assertTrue(result.output().contains("/abs/path.txt"));
    }
}

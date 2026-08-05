package com.javaagentharness.tools;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.javaagentharness.context.RequestContext;
import com.javaagentharness.context.ToolErrorClassifier;
import com.javaagentharness.context.ToolException;
import com.javaagentharness.schema.ContentBlocks;
import com.javaagentharness.schema.ToolCall;
import com.javaagentharness.schema.ToolDefinition;
import com.javaagentharness.schema.ToolResult;

import java.nio.file.Files;
import java.nio.file.Path;

/**
 * 读取本地文件内容的工具。
 */
public class ReadFileTool implements BaseTool {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final ToolDefinition DEFINITION;

    static {
        ObjectNode pathProperty = JsonNodeFactory.instance.objectNode();
        pathProperty.put("type", "string");
        pathProperty.put("description", "要读取的文件路径，如 src/main/java/App.java");
        ObjectNode properties = JsonNodeFactory.instance.objectNode();
        properties.set("path", pathProperty);
        ObjectNode inputSchema = JsonNodeFactory.instance.objectNode();
        inputSchema.put("type", "object");
        inputSchema.set("properties", properties);
        inputSchema.set("required", JsonNodeFactory.instance.arrayNode().add("path"));
        DEFINITION = new ToolDefinition(
                "read_file",
                "读取指定路径的文件内容。请提供相对工作区的路径。",
                inputSchema);
    }

    private final String workDir;

    public ReadFileTool(String workDir) {
        this.workDir = workDir;
    }

    @Override
    public String name() {
        return DEFINITION.name();
    }

    @Override
    public ToolDefinition definition() {
        return DEFINITION;
    }

    @Override
    public boolean isReadOnly() {
        return true;
    }

    @Override
    public ToolResult run(RequestContext context, ToolCall call) throws Exception {
        return ToolResult.ok(call.id(),
                ArtifactStore.spillToBlocks(
                        workDir, context, call.id(),
                        readBytes(call.arguments())));
    }

    @Override
    public String execute(RequestContext context, JsonNode args) throws Exception {
        return ContentBlocks.renderText(
                ArtifactStore.spillToBlocks(workDir, context, "inline", readBytes(args)));
    }

    private byte[] readBytes(JsonNode args) throws Exception {
        ReadFileArgs input;
        try {
            input = MAPPER.treeToValue(args, ReadFileArgs.class);
        } catch (Exception e) {
            throw new IllegalArgumentException("参数解析失败: " + e.getMessage(), e);
        }
        if (input.path() == null || input.path().isBlank()) {
            throw new IllegalArgumentException("参数解析失败: 缺少 path");
        }

        Path fullPath = WorkspacePaths.resolveInside(workDir, input.path());

        byte[] content;
        try {
            content = Files.readAllBytes(fullPath);
        } catch (Exception e) {
            throw new ToolException(
                    ToolErrorClassifier.fromThrowable(e),
                    "打开文件失败: " + e.getMessage(),
                    e);
        }

        FileFreshnessTracker.forWorkDir(workDir).record(fullPath, content);
        return content;
    }

    private record ReadFileArgs(String path) {
    }
}

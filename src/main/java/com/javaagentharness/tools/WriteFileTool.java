package com.javaagentharness.tools;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.javaagentharness.context.RequestContext;
import com.javaagentharness.context.ToolErrorClassifier;
import com.javaagentharness.context.ToolException;
import com.javaagentharness.schema.ToolDefinition;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * 创建或覆盖写入本地文件的工具。
 */
public class WriteFileTool implements BaseTool {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final ToolDefinition DEFINITION;

    static {
        ObjectNode pathProperty = JsonNodeFactory.instance.objectNode();
        pathProperty.put("type", "string");
        pathProperty.put("description", "要写入的文件路径，如 src/main.go");
        ObjectNode contentProperty = JsonNodeFactory.instance.objectNode();
        contentProperty.put("type", "string");
        contentProperty.put("description", "要写入的完整文件内容");
        ObjectNode properties = JsonNodeFactory.instance.objectNode();
        properties.set("path", pathProperty);
        properties.set("content", contentProperty);
        ObjectNode inputSchema = JsonNodeFactory.instance.objectNode();
        inputSchema.put("type", "object");
        inputSchema.set("properties", properties);
        inputSchema.set("required", JsonNodeFactory.instance.arrayNode().add("path").add("content"));
        DEFINITION = new ToolDefinition(
                "write_file",
                "创建或覆盖写入一个文件。如果目录不存在会自动创建。请提供相对于工作区的相对路径。",
                inputSchema);
    }

    private final String workDir;

    public WriteFileTool(String workDir) {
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
    public String execute(RequestContext context, JsonNode args) throws Exception {
        WriteFileArgs input;
        try {
            input = MAPPER.treeToValue(args, WriteFileArgs.class);
        } catch (Exception e) {
            throw new IllegalArgumentException("参数解析失败: " + e.getMessage(), e);
        }
        if (input.path() == null || input.path().isBlank()) {
            throw new IllegalArgumentException("参数解析失败: 缺少 path");
        }
        if (input.content() == null) {
            throw new IllegalArgumentException("参数解析失败: 缺少 content");
        }

        Path fullPath = WorkspacePaths.resolveInside(workDir, input.path());

        Path parent = fullPath.getParent();
        if (parent != null) {
            try {
                Files.createDirectories(parent);
            } catch (Exception e) {
                throw new ToolException(
                        ToolErrorClassifier.fromThrowable(e),
                        "创建父目录失败: " + e.getMessage(),
                        e);
            }
        }

        try {
            Files.writeString(fullPath, input.content(), StandardCharsets.UTF_8);
        } catch (Exception e) {
            throw new ToolException(
                    ToolErrorClassifier.fromThrowable(e),
                    "写入文件失败: " + e.getMessage(),
                    e);
        }

        String post = WritebackVerifier.requireExact(context, fullPath, input.content(), input.path());
        return String.format("成功将内容写入到文件: %s\n%s", input.path(), post);
    }

    private record WriteFileArgs(String path, String content) {
    }
}

package com.javaagentharness.tools;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.javaagentharness.context.RequestContext;
import com.javaagentharness.context.ToolErrorClassifier;
import com.javaagentharness.context.ToolException;
import com.javaagentharness.schema.ToolDefinition;
import com.javaagentharness.schema.ToolErrorCode;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * 对现有文件进行局部字符串替换的工具（read-before-edit 新鲜度校验 + 轻度模糊匹配）。
 */
public class EditFileTool implements BaseTool {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final ToolDefinition DEFINITION;

    static {
        ObjectNode pathProperty = JsonNodeFactory.instance.objectNode();
        pathProperty.put("type", "string");
        pathProperty.put("description", "要修改的文件路径");

        ObjectNode oldTextProperty = JsonNodeFactory.instance.objectNode();
        oldTextProperty.put("type", "string");
        oldTextProperty.put("description",
                "文件中原有的文本。必须包含足够的上下文（建议上下各多包含几行），以确保在文件中的唯一性。");

        ObjectNode newTextProperty = JsonNodeFactory.instance.objectNode();
        newTextProperty.put("type", "string");
        newTextProperty.put("description", "要替换成的新文本");

        ObjectNode properties = JsonNodeFactory.instance.objectNode();
        properties.set("path", pathProperty);
        properties.set("old_text", oldTextProperty);
        properties.set("new_text", newTextProperty);

        ObjectNode inputSchema = JsonNodeFactory.instance.objectNode();
        inputSchema.put("type", "object");
        inputSchema.set("properties", properties);
        inputSchema.set("required", JsonNodeFactory.instance.arrayNode()
                .add("path").add("old_text").add("new_text"));

        DEFINITION = new ToolDefinition(
                "edit_file",
                "对现有文件进行局部的字符串替换。这比重写整个文件更安全、更快速。请提供足够的 old_text 上下文以确保匹配的唯一性。",
                inputSchema);
    }

    private final String workDir;

    public EditFileTool(String workDir) {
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
        EditFileArgs input;
        try {
            input = MAPPER.treeToValue(args, EditFileArgs.class);
        } catch (Exception e) {
            throw new IllegalArgumentException("参数解析失败: " + e.getMessage(), e);
        }
        if (input.path() == null || input.path().isBlank()) {
            throw new IllegalArgumentException("参数解析失败: 缺少 path");
        }
        if (input.oldText() == null) {
            throw new IllegalArgumentException("参数解析失败: 缺少 old_text");
        }
        if (input.newText() == null) {
            throw new IllegalArgumentException("参数解析失败: 缺少 new_text");
        }

        Path fullPath = WorkspacePaths.resolveInside(workDir, input.path());
        FileFreshnessTracker.forWorkDir(workDir).requireFresh(fullPath, input.path());

        String originalContent;
        try {
            originalContent = Files.readString(fullPath, StandardCharsets.UTF_8);
        } catch (Exception e) {
            throw new ToolException(
                    ToolErrorClassifier.fromThrowable(e),
                    "读取文件失败: " + e.getMessage(),
                    e);
        }

        String updatedContent = fuzzyReplace(originalContent, input.oldText(), input.newText());

        try {
            Files.writeString(fullPath, updatedContent, StandardCharsets.UTF_8);
        } catch (Exception e) {
            throw new ToolException(
                    ToolErrorClassifier.fromThrowable(e),
                    "写入文件失败: " + e.getMessage(),
                    e);
        }

        FileFreshnessTracker.forWorkDir(workDir).invalidate(fullPath);
        String post = WritebackVerifier.requireExact(context, fullPath, updatedContent, input.path());
        return String.format("成功编辑文件: %s\n%s", input.path(), post);
    }

    /**
     * 轻度模糊替换：精确匹配 + 换行符归一化。
     */
    static String fuzzyReplace(String originalContent, String oldText, String newText) {
        int count = countOccurrences(originalContent, oldText);
        if (count == 1) {
            return replaceOnce(originalContent, oldText, newText);
        }
        if (count > 1) {
            throw new ToolException(
                    ToolErrorCode.EDIT_OLD_TEXT_AMBIGUOUS,
                    String.format("old_text 匹配到了 %d 处，请提供更多的上下文代码以确保唯一性", count));
        }

        String normalizedContent = originalContent.replace("\r\n", "\n");
        String normalizedOld = oldText.replace("\r\n", "\n");
        count = countOccurrences(normalizedContent, normalizedOld);
        if (count == 1) {
            return replaceOnce(normalizedContent, normalizedOld, newText);
        }
        if (count > 1) {
            throw new ToolException(
                    ToolErrorCode.EDIT_OLD_TEXT_AMBIGUOUS,
                    String.format("old_text 匹配到了 %d 处，请提供更多的上下文代码以确保唯一性", count));
        }

        throw new ToolException(
                ToolErrorCode.EDIT_OLD_TEXT_NOT_FOUND,
                "在文件中未找到 old_text，请先 read_file 确认最新内容与缩进");
    }

    private static int countOccurrences(String haystack, String needle) {
        if (needle.isEmpty()) {
            return 0;
        }
        int count = 0;
        int idx = 0;
        while ((idx = haystack.indexOf(needle, idx)) != -1) {
            count++;
            idx += needle.length();
        }
        return count;
    }

    private static String replaceOnce(String haystack, String needle, String replacement) {
        int idx = haystack.indexOf(needle);
        if (idx < 0) {
            return haystack;
        }
        return haystack.substring(0, idx) + replacement + haystack.substring(idx + needle.length());
    }

    private record EditFileArgs(
            String path,
            @JsonProperty("old_text") String oldText,
            @JsonProperty("new_text") String newText
    ) {
    }
}

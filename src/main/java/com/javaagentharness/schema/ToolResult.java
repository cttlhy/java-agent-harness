package com.javaagentharness.schema;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.List;

/**
 * 代表工具在本地执行完毕后返回的物理结果。
 * <p>
 * 内容以结构化 {@link ContentBlock} 列表持有；{@link #output()} 由 harness 渲染为
 * provider 可消费的纯文本（向后兼容）。
 * {@code errorCode} 供引擎层 {@code RecoveryManager} 做标准化自愈分发；
 * {@code exitCode} 为可选进程退出码（如 bash）。
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record ToolResult(
        @JsonProperty("tool_call_id") String toolCallId,
        /** 结构化内容块（文本 / 文件引用 / 元数据） */
        List<ContentBlock> content,
        /** 标记是否失败，供后续的驾驭工程进行错误自愈 */
        @JsonProperty("is_error") boolean isError,
        /** 标准化错误码；成功时为 null */
        @JsonProperty("error_code") ToolErrorCode errorCode,
        /** 可选：底层进程退出码；非进程类工具为 null */
        @JsonProperty("exit_code") Integer exitCode
) {
    public ToolResult {
        content = ContentBlocks.copyOf(content);
    }

    public ToolResult(String toolCallId, String output, boolean isError) {
        this(toolCallId, ContentBlocks.textOnly(output), isError,
                isError ? ToolErrorCode.UNKNOWN : null, null);
    }

    public ToolResult(String toolCallId, String output, boolean isError, ToolErrorCode errorCode) {
        this(toolCallId, ContentBlocks.textOnly(output), isError, errorCode, null);
    }

    /**
     * 渲染后的纯文本输出（兼容旧调用方与 OpenAI tool_result）。
     */
    @JsonIgnore
    public String output() {
        return ContentBlocks.renderText(content);
    }

    public static ToolResult ok(String toolCallId, String output) {
        return new ToolResult(toolCallId, ContentBlocks.textOnly(output), false, null, null);
    }

    public static ToolResult ok(String toolCallId, String output, int exitCode) {
        return new ToolResult(toolCallId, ContentBlocks.textOnly(output), false, null, exitCode);
    }

    public static ToolResult ok(String toolCallId, List<ContentBlock> content) {
        return new ToolResult(toolCallId, content, false, null, null);
    }

    public static ToolResult ok(String toolCallId, List<ContentBlock> content, int exitCode) {
        return new ToolResult(toolCallId, content, false, null, exitCode);
    }

    public static ToolResult error(String toolCallId, String output, ToolErrorCode errorCode) {
        return error(toolCallId, output, errorCode, null);
    }

    public static ToolResult error(
            String toolCallId, String output, ToolErrorCode errorCode, Integer exitCode) {
        return new ToolResult(
                toolCallId,
                ContentBlocks.textOnly(output),
                true,
                errorCode == null ? ToolErrorCode.UNKNOWN : errorCode,
                exitCode);
    }

    public static ToolResult error(
            String toolCallId, List<ContentBlock> content, ToolErrorCode errorCode) {
        return new ToolResult(
                toolCallId,
                content,
                true,
                errorCode == null ? ToolErrorCode.UNKNOWN : errorCode,
                null);
    }
}

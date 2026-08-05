package com.javaagentharness.schema;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.List;

/**
 * 代表上下文中传递的单条消息。
 * <ul>
 *   <li>{@code content} — 存放纯文本内容</li>
 *   <li>{@code toolCalls} — 模型决定调用工具时填充 (支持并行调用多个工具)</li>
 *   <li>{@code toolCallId} — 工具调用响应时必须填写，以关联上下文</li>
 *   <li>{@code usage} — 若为本轮 Assistant 回复，可存放本次 API 调用的 Token 消耗</li>
 * </ul>
 */
@JsonInclude(JsonInclude.Include.NON_EMPTY)
public class Message {

    private final Role role;
    private final String content;
    private final List<ToolCall> toolCalls;
    private final String toolCallId;
    private final Usage usage;

    public Message(Role role, String content) {
        this(role, content, null, null, null);
    }

    public Message(Role role, String content, List<ToolCall> toolCalls, String toolCallId) {
        this(role, content, toolCalls, toolCallId, null);
    }

    @JsonCreator
    public Message(
            @JsonProperty("role") Role role,
            @JsonProperty("content") String content,
            @JsonProperty("tool_calls") List<ToolCall> toolCalls,
            @JsonProperty("tool_call_id") String toolCallId,
            @JsonProperty("usage") Usage usage) {
        this.role = role;
        // JSONL 在 NON_EMPTY 下会省略空 content；反序列化后为 null。统一成 ""，
        // 避免下游 OpenAI Kotlin SDK 的 content(text) 非空参数 NPE。
        this.content = content == null ? "" : content;
        this.toolCalls = toolCalls;
        this.toolCallId = toolCallId;
        this.usage = usage;
    }

    public Role getRole() {
        return role;
    }

    public String getContent() {
        return content;
    }

    @JsonProperty("tool_calls")
    public List<ToolCall> getToolCalls() {
        return toolCalls;
    }

    @JsonProperty("tool_call_id")
    public String getToolCallId() {
        return toolCallId;
    }

    /** Assistant 回复时可选的 Token 用量；其它角色通常为 null。 */
    public Usage getUsage() {
        return usage;
    }
}

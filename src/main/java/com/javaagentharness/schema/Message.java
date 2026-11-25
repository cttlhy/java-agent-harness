package com.javaagentharness.schema;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.JsonDeserializer;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;
import com.fasterxml.jackson.databind.JavaType;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

import java.io.IOException;
import java.util.List;

/**
 * 代表上下文中传递的单条消息。
 * <ul>
 *   <li>{@code content} — 存放纯文本内容</li>
 *   <li>{@code toolCalls} — 模型决定调用工具时填充 (支持并行调用多个工具)</li>
 *   <li>{@code toolCallId} — 工具调用响应时必须填写，以关联上下文</li>
 *   <li>{@code usage} — 若为本轮 Assistant 回复，可存放本次 API 调用的 Token 消耗</li>
 *   <li>{@code outcome} / {@code errorCode} — 工具结果的终态与错误码，其它消息为 null</li>
 * </ul>
 */
@JsonDeserialize(using = Message.Reader.class)
@JsonInclude(JsonInclude.Include.NON_EMPTY)
public class Message {

    private final Role role;
    private final String content;
    private final List<ToolCall> toolCalls;
    private final String toolCallId;
    private final Usage usage;
    /** 工具结果终态。非工具消息为 null。 */
    private final ToolOutcome outcome;
    /** 工具结果错误码。成功或非工具消息为 null。 */
    private final ToolErrorCode errorCode;

    public Message(Role role, String content) {
        this(role, content, null, null, null);
    }

    public Message(Role role, String content, List<ToolCall> toolCalls, String toolCallId) {
        this(role, content, toolCalls, toolCallId, null);
    }

    public Message(
            Role role,
            String content,
            List<ToolCall> toolCalls,
            String toolCallId,
            Usage usage) {
        this(role, content, toolCalls, toolCallId, usage, null, null);
    }

    public Message(
            Role role,
            String content,
            List<ToolCall> toolCalls,
            String toolCallId,
            Usage usage,
            ToolOutcome outcome,
            ToolErrorCode errorCode) {
        this.role = role;
        // JSONL 在 NON_EMPTY 下会省略空 content；反序列化后为 null。统一成 ""，
        // 避免下游 OpenAI Kotlin SDK 的 content(text) 非空参数 NPE。
        this.content = content == null ? "" : content;
        this.toolCalls = toolCalls;
        this.toolCallId = toolCallId;
        this.usage = usage;
        this.outcome = outcome;
        this.errorCode = errorCode;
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

    /**
     * 工具结果终态。null 表示这条消息不是工具结果。
     * 会话 JSONL 会写出 null，以便和旧文件里“字段缺失”区分。
     */
    @JsonProperty("outcome")
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public ToolOutcome getOutcome() {
        return outcome;
    }

    /**
     * 工具结果错误码。成功或非工具消息为 null。
     */
    @JsonProperty("error_code")
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public ToolErrorCode getErrorCode() {
        return errorCode;
    }

    /**
     * 读会话 JSONL。字段缺失（旧文件）记为 {@link ToolOutcome#UNKNOWN} /
     * {@link ToolErrorCode#UNKNOWN}；显式 null 保持 null。
     */
    public static final class Reader extends JsonDeserializer<Message> {

        @Override
        public Message deserialize(JsonParser parser, DeserializationContext context) throws IOException {
            JsonNode node = parser.readValueAsTree();
            Role role = read(context, node.get("role"), Role.class);
            JsonNode contentNode = node.get("content");
            String content = contentNode == null || contentNode.isNull() ? null : contentNode.asText();
            List<ToolCall> toolCalls = null;
            if (node.hasNonNull("tool_calls")) {
                JavaType type = context.getTypeFactory()
                        .constructCollectionType(List.class, ToolCall.class);
                toolCalls = context.readTreeAsValue(node.get("tool_calls"), type);
            }
            String toolCallId = node.hasNonNull("tool_call_id") ? node.get("tool_call_id").asText() : null;
            Usage usage = read(context, node.get("usage"), Usage.class);
            ToolOutcome outcome = node.has("outcome")
                    ? read(context, node.get("outcome"), ToolOutcome.class)
                    : ToolOutcome.UNKNOWN;
            ToolErrorCode errorCode = node.has("error_code")
                    ? read(context, node.get("error_code"), ToolErrorCode.class)
                    : ToolErrorCode.UNKNOWN;
            return new Message(role, content, toolCalls, toolCallId, usage, outcome, errorCode);
        }

        private static <T> T read(DeserializationContext context, JsonNode node, Class<T> type)
                throws IOException {
            if (node == null || node.isNull()) {
                return null;
            }
            return context.readTreeAsValue(node, type);
        }
    }
}

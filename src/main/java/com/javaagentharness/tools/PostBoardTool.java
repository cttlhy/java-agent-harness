package com.javaagentharness.tools;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.javaagentharness.collab.Blackboard;
import com.javaagentharness.context.RequestContext;
import com.javaagentharness.schema.ToolDefinition;

/**
 * 向共享黑板写入一条发现（跨子智能体协作，不改动工作区文件）。
 */
public class PostBoardTool implements BaseTool {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final ToolDefinition DEFINITION;

    static {
        ObjectNode topicProp = JsonNodeFactory.instance.objectNode();
        topicProp.put("type", "string");
        topicProp.put("description", "主题，如 findings、password、errors");
        ObjectNode contentProp = JsonNodeFactory.instance.objectNode();
        contentProp.put("type", "string");
        contentProp.put("description", "要分享的精炼发现（一两句话即可）");
        ObjectNode authorProp = JsonNodeFactory.instance.objectNode();
        authorProp.put("type", "string");
        authorProp.put("description", "可选署名，默认按委派深度自动填写");
        ObjectNode properties = JsonNodeFactory.instance.objectNode();
        properties.set("topic", topicProp);
        properties.set("content", contentProp);
        properties.set("author", authorProp);
        ObjectNode inputSchema = JsonNodeFactory.instance.objectNode();
        inputSchema.put("type", "object");
        inputSchema.set("properties", properties);
        inputSchema.set("required", JsonNodeFactory.instance.arrayNode().add("topic").add("content"));
        DEFINITION = new ToolDefinition(
                "post_board",
                "把关键发现写到共享黑板，供其他智能体通过 read_board 读取。"
                        + "适合并行探索时避免重复劳动；不要写入大段原文。",
                inputSchema);
    }

    private final Blackboard board;

    public PostBoardTool(Blackboard board) {
        this.board = board;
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
        // 会写 Blackboard，不是语义只读；并行调度看 mutatesWorkspace()
        return false;
    }

    @Override
    public boolean mutatesWorkspace() {
        return false;
    }

    @Override
    public String execute(RequestContext context, JsonNode args) throws Exception {
        PostArgs input = MAPPER.treeToValue(args, PostArgs.class);
        if (input.topic() == null || input.topic().isBlank()) {
            throw new IllegalArgumentException("缺少 topic");
        }
        if (input.content() == null || input.content().isBlank()) {
            throw new IllegalArgumentException("缺少 content");
        }
        String author = input.author();
        if (author == null || author.isBlank()) {
            author = context.spawnDepth() == 0 ? "main" : "subagent-d" + context.spawnDepth();
        }
        Blackboard.Entry entry = board.post(input.topic(), author, input.content());
        return String.format("已写入黑板 topic=%s author=%s at=%s",
                input.topic().trim().toLowerCase(), entry.author(), entry.at());
    }

    private record PostArgs(
            String topic,
            String content,
            @JsonProperty("author") String author) {
    }
}

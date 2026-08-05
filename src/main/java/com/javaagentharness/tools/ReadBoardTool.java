package com.javaagentharness.tools;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.javaagentharness.collab.Blackboard;
import com.javaagentharness.context.RequestContext;
import com.javaagentharness.schema.ToolDefinition;

import java.util.List;

/**
 * 读取共享黑板上某 topic 的近期条目。
 */
public class ReadBoardTool implements BaseTool {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final ToolDefinition DEFINITION;

    static {
        ObjectNode topicProp = JsonNodeFactory.instance.objectNode();
        topicProp.put("type", "string");
        topicProp.put("description", "主题；留空则列出全部 topic");
        ObjectNode limitProp = JsonNodeFactory.instance.objectNode();
        limitProp.put("type", "integer");
        limitProp.put("description", "最多返回最近 N 条，默认 10");
        ObjectNode properties = JsonNodeFactory.instance.objectNode();
        properties.set("topic", topicProp);
        properties.set("limit", limitProp);
        ObjectNode inputSchema = JsonNodeFactory.instance.objectNode();
        inputSchema.put("type", "object");
        inputSchema.set("properties", properties);
        DEFINITION = new ToolDefinition(
                "read_board",
                "读取共享黑板。不传 topic 时列出已有主题；传 topic 则返回该主题近期条目。",
                inputSchema);
    }

    private final Blackboard board;

    public ReadBoardTool(Blackboard board) {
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
        return true;
    }

    @Override
    public String execute(RequestContext context, JsonNode args) throws Exception {
        ReadArgs input = args == null || args.isNull()
                ? new ReadArgs(null, null)
                : MAPPER.treeToValue(args, ReadArgs.class);

        if (input.topic() == null || input.topic().isBlank()) {
            List<String> topics = board.topics();
            if (topics.isEmpty()) {
                return "黑板为空，尚无任何 topic。";
            }
            return "黑板现有 topic:\n- " + String.join("\n- ", topics);
        }

        int limit = input.limit() == null || input.limit() <= 0 ? 10 : input.limit();
        List<Blackboard.Entry> entries = board.read(input.topic(), limit);
        if (entries.isEmpty()) {
            return "topic=" + input.topic().trim().toLowerCase() + " 暂无条目。";
        }
        StringBuilder sb = new StringBuilder();
        sb.append("topic=").append(input.topic().trim().toLowerCase())
                .append(" 最近 ").append(entries.size()).append(" 条:\n");
        for (int i = 0; i < entries.size(); i++) {
            Blackboard.Entry e = entries.get(i);
            sb.append(i + 1).append(". [").append(e.author()).append(" @ ")
                    .append(e.at()).append("] ").append(e.content()).append('\n');
        }
        return sb.toString().trim();
    }

    private record ReadArgs(String topic, Integer limit) {
    }
}

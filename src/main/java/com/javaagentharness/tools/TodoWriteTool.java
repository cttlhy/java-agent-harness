package com.javaagentharness.tools;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.javaagentharness.context.RequestContext;
import com.javaagentharness.schema.ToolDefinition;

import java.util.ArrayList;
import java.util.List;

/**
 * 由 harness 持有并落盘的待办列表工具（Plan Mode 核心约束）。
 */
public class TodoWriteTool implements BaseTool {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final ToolDefinition DEFINITION;

    static {
        ObjectNode item = JsonNodeFactory.instance.objectNode();
        item.put("type", "object");
        ObjectNode itemProps = JsonNodeFactory.instance.objectNode();
        ObjectNode idProp = JsonNodeFactory.instance.objectNode();
        idProp.put("type", "string");
        ObjectNode contentProp = JsonNodeFactory.instance.objectNode();
        contentProp.put("type", "string");
        ObjectNode statusProp = JsonNodeFactory.instance.objectNode();
        statusProp.put("type", "string");
        statusProp.put("description", "pending | in_progress | completed | cancelled");
        itemProps.set("id", idProp);
        itemProps.set("content", contentProp);
        itemProps.set("status", statusProp);
        item.set("properties", itemProps);
        item.set("required", JsonNodeFactory.instance.arrayNode().add("id").add("content").add("status"));

        ObjectNode todosProp = JsonNodeFactory.instance.objectNode();
        todosProp.put("type", "array");
        todosProp.set("items", item);
        todosProp.put("description", "完整待办列表（每次提交全量替换）");

        ObjectNode properties = JsonNodeFactory.instance.objectNode();
        properties.set("todos", todosProp);
        ObjectNode inputSchema = JsonNodeFactory.instance.objectNode();
        inputSchema.put("type", "object");
        inputSchema.set("properties", properties);
        inputSchema.set("required", JsonNodeFactory.instance.arrayNode().add("todos"));

        DEFINITION = new ToolDefinition(
                "todo_write",
                "创建或更新当前会话的完整待办列表。每次传入全量 todos（id/content/status）。"
                        + "系统会落盘并在每轮上下文中重新注入快照，你无需自行维护 TODO.md。",
                inputSchema);
    }

    private final String workDir;

    public TodoWriteTool(String workDir) {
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
        return false;
    }

    @Override
    public boolean mutatesWorkspace() {
        // 只写 .harness/state，不改业务工作区；允许与只读探索并行
        return false;
    }

    @Override
    public String execute(RequestContext context, JsonNode args) throws Exception {
        if (args == null || !args.has("todos") || !args.get("todos").isArray()) {
            throw new IllegalArgumentException("缺少 todos 数组");
        }
        ArrayNode arr = (ArrayNode) args.get("todos");
        List<TodoStore.TodoItem> items = new ArrayList<>(arr.size());
        for (JsonNode node : arr) {
            TodoStore.TodoItemDto dto = MAPPER.treeToValue(node, TodoStore.TodoItemDto.class);
            items.add(dto.toItem());
        }
        List<TodoStore.TodoItem> validated = TodoStore.validateAndCopy(items);
        String sessionId = context == null ? "default" : context.sessionId();
        TodoStore.save(workDir, sessionId, validated);

        long pending = validated.stream().filter(TodoStore.TodoItem::isPending).count();
        long done = validated.stream().filter(t -> "completed".equals(t.status())).count();
        return String.format(
                "已更新待办：共 %d 项（进行中/待办 %d，已完成 %d）。路径: %s",
                validated.size(),
                pending,
                done,
                TodoStore.todosFile(workDir, sessionId).toAbsolutePath().normalize());
    }
}

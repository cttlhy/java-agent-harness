package com.javaagentharness.demo;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.javaagentharness.context.RequestContext;
import com.javaagentharness.schema.ToolDefinition;
import com.javaagentharness.tools.BaseTool;

/**
 * 伪造的 bash 工具，直接返回一段伪造的终端输出。
 */
public class BashMockTool implements BaseTool {

    private static final ToolDefinition DEFINITION;

    static {
        ObjectNode properties = JsonNodeFactory.instance.objectNode();
        properties.set("command", JsonNodeFactory.instance.objectNode().put("type", "string"));
        ObjectNode inputSchema = JsonNodeFactory.instance.objectNode();
        inputSchema.put("type", "object");
        inputSchema.set("properties", properties);
        inputSchema.set("required", JsonNodeFactory.instance.arrayNode().add("command"));
        DEFINITION = new ToolDefinition("bash", "在终端执行 shell 命令", inputSchema);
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
    public String execute(RequestContext context, JsonNode args) {
        return "-rw-r--r--  1 user group  234 Oct 24 10:00 main.go\n";
    }
}

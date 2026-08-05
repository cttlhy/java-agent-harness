package com.javaagentharness.demo;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.javaagentharness.context.RequestContext;
import com.javaagentharness.schema.ToolDefinition;
import com.javaagentharness.tools.BaseTool;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 伪造的天气查询工具（用于测试 Provider 的工具提取能力）。
 */
public class WeatherTool implements BaseTool {

    private static final Logger log = LoggerFactory.getLogger(WeatherTool.class);

    private static final ToolDefinition DEFINITION;

    static {
        ObjectNode cityProperty = JsonNodeFactory.instance.objectNode();
        cityProperty.put("type", "string");
        ObjectNode properties = JsonNodeFactory.instance.objectNode();
        properties.set("city", cityProperty);
        ObjectNode inputSchema = JsonNodeFactory.instance.objectNode();
        inputSchema.put("type", "object");
        inputSchema.set("properties", properties);
        inputSchema.set("required", JsonNodeFactory.instance.arrayNode().add("city"));
        DEFINITION = new ToolDefinition(
                "get_weather",
                "获取指定城市的当前天气情况。",
                inputSchema);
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
        String city = args != null && args.has("city") ? args.get("city").asText() : "未知城市";
        log.info("  -> [Mock 工具执行] 获取 {} 的天气中...", city);
        return "API 返回：今天是晴天，气温 25 度。";
    }
}

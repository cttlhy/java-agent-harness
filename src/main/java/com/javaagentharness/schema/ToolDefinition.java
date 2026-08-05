package com.javaagentharness.schema;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.JsonNode;

/**
 * 描述了一个大模型可以调用的工具元信息 (供模型理解工具有什么用)。
 */
public record ToolDefinition(
        String name,
        String description,
        /** 对应 JSON Schema */
        @JsonProperty("input_schema") JsonNode inputSchema
) {
}

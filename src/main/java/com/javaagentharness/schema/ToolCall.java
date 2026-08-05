package com.javaagentharness.schema;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * 代表模型请求调用某个具体的工具。
 */
public record ToolCall(
        /** 工具调用的唯一 ID */
        String id,
        /** 想要调用的工具名称 (例如 "bash") */
        String name,
        /**
         * 存放 JSON 参数。使用 JsonNode 是为了延迟解析，将解析责任交给具体的工具。
         */
        JsonNode arguments
) {
}

package com.javaagentharness.safety;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Collectors;

/**
 * 将工具参数规范化为稳定字符串，供策略正则匹配（消除 JSON 字段顺序影响）。
 */
final class PolicyArgsNormalizer {

    private PolicyArgsNormalizer() {
    }

    static String normalize(JsonNode args) {
        if (args == null || args.isNull()) {
            return "";
        }
        if (args.isTextual()) {
            return args.asText();
        }
        if (args.isObject()) {
            TreeMap<String, String> fields = new TreeMap<>();
            args.fields().forEachRemaining(e ->
                    fields.put(e.getKey(), extractScalar(e.getValue())));
            return fields.entrySet().stream()
                    .map(e -> e.getKey() + "=" + e.getValue())
                    .collect(Collectors.joining("\n"));
        }
        if (args.isArray()) {
            StringBuilder sb = new StringBuilder();
            for (JsonNode item : args) {
                if (!sb.isEmpty()) {
                    sb.append('\n');
                }
                sb.append(extractScalar(item));
            }
            return sb.toString();
        }
        return args.asText("");
    }

    static String normalize(Map<String, ?> args) {
        if (args == null || args.isEmpty()) {
            return "";
        }
        TreeMap<String, String> fields = new TreeMap<>();
        for (Map.Entry<String, ?> e : args.entrySet()) {
            if (e.getKey() == null) {
                continue;
            }
            Object v = e.getValue();
            fields.put(e.getKey(), v == null ? "" : v.toString());
        }
        return fields.entrySet().stream()
                .map(e -> e.getKey() + "=" + e.getValue())
                .collect(Collectors.joining("\n"));
    }

    private static String extractScalar(JsonNode node) {
        if (node == null || node.isNull()) {
            return "";
        }
        if (node.isTextual()) {
            return node.asText();
        }
        if (node.isNumber() || node.isBoolean()) {
            return node.asText();
        }
        return node.toString();
    }
}

package com.javaagentharness.schema;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonSubTypes;
import com.fasterxml.jackson.annotation.JsonTypeInfo;

import java.util.Map;

/**
 * 工具结果的结构化内容块。
 * <p>
 * 由 harness 按 provider 能力决定如何渲染；目前默认折叠为纯文本。
 */
@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "type")
@JsonSubTypes({
        @JsonSubTypes.Type(value = ContentBlock.Text.class, name = "text"),
        @JsonSubTypes.Type(value = ContentBlock.FileRef.class, name = "file_ref"),
        @JsonSubTypes.Type(value = ContentBlock.Meta.class, name = "meta")
})
@JsonInclude(JsonInclude.Include.NON_NULL)
public sealed interface ContentBlock {

    /** 纯文本块。 */
    record Text(String text) implements ContentBlock {
        public Text {
            text = text == null ? "" : text;
        }
    }

    /**
     * 文件引用块（如 artifact 溢出路径）。
     *
     * @param path      绝对或工作区路径
     * @param mediaType 可选 MIME，如 text/plain
     * @param byteSize  可选字节数
     */
    record FileRef(String path, String mediaType, Long byteSize) implements ContentBlock {
        public FileRef {
            path = path == null ? "" : path;
        }

        public static FileRef of(String path) {
            return new FileRef(path, "text/plain", null);
        }

        public static FileRef of(String path, long byteSize) {
            return new FileRef(path, "text/plain", byteSize);
        }
    }

    /** 元数据块（退出码语义、截断说明等）。 */
    record Meta(Map<String, String> entries) implements ContentBlock {
        public Meta {
            entries = entries == null ? Map.of() : Map.copyOf(entries);
        }

        public static Meta of(String key, String value) {
            return new Meta(Map.of(key, value == null ? "" : value));
        }
    }
}

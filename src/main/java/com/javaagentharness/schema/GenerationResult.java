package com.javaagentharness.schema;

import java.util.Objects;

/**
 * LLM 一次推理的完整结果：消息正文 + 可选 Usage。
 */
public record GenerationResult(Message message, Usage usage) {

    public GenerationResult {
        Objects.requireNonNull(message, "message");
        if (usage == null) {
            usage = Usage.EMPTY;
        }
    }

    public static GenerationResult of(Message message) {
        return new GenerationResult(message, Usage.EMPTY);
    }

    public static GenerationResult of(Message message, Usage usage) {
        return new GenerationResult(message, usage == null ? Usage.EMPTY : usage);
    }
}

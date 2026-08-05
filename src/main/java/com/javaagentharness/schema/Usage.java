package com.javaagentharness.schema;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * 一次 LLM 调用的 Token 用量（对齐各家 API 的 usage 字段）。
 */
@JsonInclude(JsonInclude.Include.NON_DEFAULT)
@JsonIgnoreProperties(ignoreUnknown = true)
public record Usage(
        @JsonProperty("prompt_tokens") int promptTokens,
        @JsonProperty("completion_tokens") int completionTokens,
        @JsonProperty("total_tokens") int totalTokens) {

    public static final Usage EMPTY = new Usage(0, 0, 0);

    /** 逻辑判定，禁止写入 JSONL（否则会多出 {@code present} 字段导致反序列化失败）。 */
    @JsonIgnore
    public boolean isPresent() {
        return promptTokens > 0 || completionTokens > 0 || totalTokens > 0;
    }

    /** 累加两次调用的用量（用于子智能体多轮归集）。 */
    public Usage plus(Usage other) {
        if (other == null || !other.isPresent()) {
            return this;
        }
        if (!isPresent()) {
            return other;
        }
        return new Usage(
                promptTokens + other.promptTokens(),
                completionTokens + other.completionTokens(),
                totalTokens + other.totalTokens());
    }
}

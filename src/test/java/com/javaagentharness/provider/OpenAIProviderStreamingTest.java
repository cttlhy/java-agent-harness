package com.javaagentharness.provider;

import com.fasterxml.jackson.databind.json.JsonMapper;
import com.openai.core.ObjectMappers;
import com.openai.helpers.ChatCompletionAccumulator;
import com.openai.models.chat.completions.ChatCompletion;
import com.openai.models.chat.completions.ChatCompletionChunk;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 复现并锁定智谱兼容端点的流式尾包 bug：末尾只带 usage、省略 choices 字段的 chunk
 * 会让 SDK 累加器在 {@code accumulate()} 内 build 时抛 {@code choices is required}。
 */
class OpenAIProviderStreamingTest {

    private static final JsonMapper MAPPER = ObjectMappers.jsonMapper();

    private static final String CONTENT_CHUNK = """
            {"id":"c1","object":"chat.completion.chunk","created":1,"model":"glm-4.6",
             "choices":[{"index":0,"delta":{"role":"assistant","content":"你好"},"finish_reason":"stop"}]}
            """;

    // 智谱等兼容端点的尾包：带 usage，但完全省略 choices 字段
    private static final String USAGE_ONLY_TAIL_CHUNK = """
            {"id":"c1","object":"chat.completion.chunk","created":1,"model":"glm-4.6",
             "usage":{"prompt_tokens":10,"completion_tokens":5,"total_tokens":15}}
            """;

    @Test
    void hasChoicesDistinguishesTailChunk() throws Exception {
        ChatCompletionChunk content = MAPPER.readValue(CONTENT_CHUNK, ChatCompletionChunk.class);
        ChatCompletionChunk tail = MAPPER.readValue(USAGE_ONLY_TAIL_CHUNK, ChatCompletionChunk.class);

        assertThat(OpenAIProvider.hasChoices(content)).isTrue();
        assertThat(OpenAIProvider.hasChoices(tail)).isFalse();
        assertThat(tail.usage()).isPresent();
    }

    @Test
    void unguardedAccumulateOnTailChunkReproducesTheCrash() throws Exception {
        // 还原线上崩溃：usage 尾包到达时，累加器会立即 build() 一个尚不完整的
        // ChatCompletion，触发 SDK 的必填字段校验（线上因前序块已设好 id/model，
        // 卡在 `choices is required`）。这里断言同一类崩溃：Check.checkRequired 抛出。
        ChatCompletionAccumulator accumulator = ChatCompletionAccumulator.create();
        ChatCompletionChunk tail = MAPPER.readValue(USAGE_ONLY_TAIL_CHUNK, ChatCompletionChunk.class);

        assertThatThrownBy(() -> accumulator.accumulate(tail))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("is required");
    }

    @Test
    void skippingTailChunkLetsCompletionBuildSuccessfully() throws Exception {
        ChatCompletionAccumulator accumulator = ChatCompletionAccumulator.create();

        for (String json : new String[] {CONTENT_CHUNK, USAGE_ONLY_TAIL_CHUNK}) {
            ChatCompletionChunk chunk = MAPPER.readValue(json, ChatCompletionChunk.class);
            if (OpenAIProvider.hasChoices(chunk)) {
                accumulator.accumulate(chunk);
            }
        }

        ChatCompletion completion = accumulator.chatCompletion();
        assertThat(completion.choices()).isNotEmpty();
        assertThat(completion.choices().get(0).message().content()).contains("你好");
    }
}

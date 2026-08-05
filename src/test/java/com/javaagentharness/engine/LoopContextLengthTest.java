package com.javaagentharness.engine;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class LoopContextLengthTest {

    @Test
    void detectsCommonContextLengthErrors() {
        assertThat(Loop.isContextLengthError(
                new IllegalStateException("This model's maximum context length is 8192 tokens")))
                .isTrue();
        assertThat(Loop.isContextLengthError(
                new RuntimeException(new RuntimeException("prompt is too long"))))
                .isTrue();
        assertThat(Loop.isContextLengthError(new IllegalStateException("rate limit exceeded")))
                .isFalse();
    }
}

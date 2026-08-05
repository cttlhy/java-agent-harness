package com.javaagentharness.memory;

import com.javaagentharness.provider.LLMProvider;

/**
 * 大跳压缩时的可选上下文：用于 LLM 摘要与 summary.md 落盘。
 */
public record CompactionContext(
        LLMProvider summaryProvider,
        String workDir,
        String sessionId) {

    public boolean enabled() {
        return workDir != null && !workDir.isBlank()
                && sessionId != null && !sessionId.isBlank();
    }
}

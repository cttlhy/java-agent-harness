package com.javaagentharness.provider;

import com.javaagentharness.context.RequestContext;
import com.javaagentharness.schema.GenerationResult;
import com.javaagentharness.schema.Message;
import com.javaagentharness.schema.ToolDefinition;

import java.util.List;

/**
 * 定义了与大模型通信的统一契约。
 */
public interface LLMProvider {

    /**
     * 发起一次大模型推理（阻塞等待完整响应）。
     * <p>
     * @return 消息 + 可选 Usage（用于 TokenMeter 校准）
     */
    GenerationResult generate(
            RequestContext context,
            List<Message> messages,
            List<ToolDefinition> availableTools);

    /**
     * 流式推理：content 增量通过 {@link TokenSink} 实时回调，最终仍返回完整
     * {@link GenerationResult}（含 tool_calls / usage）。
     * <p>
     * 默认实现回退到 {@link #generate}，完成后一次性推送全文；真正的 SSE 流由
     * {@code OpenAIProvider} 等覆盖。
     *
     * @param sink 可为 null（不推送增量，仅返回完整结果）
     */
    default GenerationResult generateStreaming(
            RequestContext context,
            List<Message> messages,
            List<ToolDefinition> availableTools,
            TokenSink sink) {
        GenerationResult result = generate(context, messages, availableTools);
        if (sink != null && result != null && result.message() != null) {
            String content = result.message().getContent();
            if (content != null && !content.isEmpty()) {
                sink.accept(content);
            }
            sink.onComplete();
        }
        return result;
    }

    /** 模型标识，用于选择 {@code ModelProfile}。 */
    default String modelId() {
        return "unknown";
    }
}

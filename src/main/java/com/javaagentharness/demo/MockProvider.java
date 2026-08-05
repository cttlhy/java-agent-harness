package com.javaagentharness.demo;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.javaagentharness.context.RequestContext;
import com.javaagentharness.provider.LLMProvider;
import com.javaagentharness.schema.GenerationResult;
import com.javaagentharness.schema.Message;
import com.javaagentharness.schema.Role;
import com.javaagentharness.schema.ToolCall;
import com.javaagentharness.schema.ToolDefinition;
import com.javaagentharness.schema.Usage;

import java.util.List;

/**
 * 伪造的大模型 Provider：第一轮请求执行 bash，第二轮输出最终结果。
 */
public class MockProvider implements LLMProvider {

    private int turn;

    @Override
    public String modelId() {
        return "mock";
    }

    @Override
    public GenerationResult generate(
            RequestContext context,
            List<Message> messages,
            List<ToolDefinition> availableTools) {
        int promptChars = 0;
        if (messages != null) {
            for (Message m : messages) {
                if (m != null && m.getContent() != null) {
                    promptChars += m.getContent().length();
                }
            }
        }
        int promptTokens = Math.max(1, (promptChars + 3) / 4);
        Usage usage = new Usage(promptTokens, 16, promptTokens + 16);

        Message message;
        if (availableTools.isEmpty()) {
            message = new Message(
                    Role.ASSISTANT,
                    "用户想查看当前目录文件，应先列出目录内容再汇总结果。",
                    null,
                    null,
                    usage);
        } else {
            turn++;
            if (turn == 1) {
                message = new Message(
                        Role.ASSISTANT,
                        "让我来看看当前目录下有什么文件。",
                        List.of(new ToolCall(
                                "call_123",
                                "bash",
                                JsonNodeFactory.instance.objectNode().put("command", "ls -la"))),
                        null,
                        usage);
            } else {
                message = new Message(
                        Role.ASSISTANT,
                        "我看到了文件列表，里面包含 main.go，任务完成！",
                        null,
                        null,
                        usage);
            }
        }
        return GenerationResult.of(message, usage);
    }
}

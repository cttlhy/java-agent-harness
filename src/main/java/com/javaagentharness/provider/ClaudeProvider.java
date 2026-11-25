package com.javaagentharness.provider;

import com.anthropic.client.AnthropicClient;
import com.anthropic.client.okhttp.AnthropicOkHttpClient;
import com.anthropic.core.JsonValue;
import com.anthropic.models.messages.ContentBlock;
import com.anthropic.models.messages.ContentBlockParam;
import com.anthropic.models.messages.MessageCreateParams;
import com.anthropic.models.messages.TextBlockParam;
import com.anthropic.models.messages.Tool;
import com.anthropic.models.messages.ToolResultBlockParam;
import com.anthropic.models.messages.ToolUseBlock;
import com.anthropic.models.messages.ToolUseBlockParam;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.javaagentharness.context.RequestContext;
import com.javaagentharness.schema.GenerationResult;
import com.javaagentharness.schema.Message;
import com.javaagentharness.schema.Role;
import com.javaagentharness.schema.ToolCall;
import com.javaagentharness.schema.ToolDefinition;
import com.javaagentharness.schema.ToolOutcome;
import com.javaagentharness.schema.Usage;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 基于官方 Anthropic Java SDK，通过兼容端点接入智谱 Claude 模型。
 */
public class ClaudeProvider implements LLMProvider {

    private static final String ZHIPU_BASE_URL = "https://open.bigmodel.cn/api/paas/v4/";
    private static final long MAX_TOKENS = 4096L;
    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

    private final AnthropicClient client;
    private final String model;

    private ClaudeProvider(AnthropicClient client, String model) {
        this.client = client;
        this.model = model;
    }

    /**
     * 构造函数：基于 Anthropic Java SDK，指向智谱兼容端点。
     */
    public static ClaudeProvider newZhipuClaudeProvider(String model) {
        String apiKey = System.getenv("ZHIPU_API_KEY");
        if (apiKey == null || apiKey.isBlank()) {
            throw new IllegalStateException("请设置 ZHIPU_API_KEY 环境变量");
        }
        AnthropicClient client = AnthropicOkHttpClient.builder()
                .apiKey(apiKey)
                .baseUrl(ZHIPU_BASE_URL)
                .build();
        return new ClaudeProvider(client, model);
    }

    @Override
    public String modelId() {
        return model;
    }

    @Override
    public GenerationResult generate(
            RequestContext context,
            List<Message> messages,
            List<ToolDefinition> availableTools) {
        if (context.isCancelled()) {
            throw new IllegalStateException("请求已取消");
        }

        MessageCreateParams.Builder paramsBuilder = MessageCreateParams.builder()
                .model(model)
                .maxTokens(MAX_TOKENS);

        String systemPrompt = null;

        for (Message msg : messages) {
            // 用 if-else 而非 enum switch，避免 IDE 增量编译丢失 SwitchMap 合成类。
            Role role = msg.getRole();
            if (role == Role.SYSTEM) {
                systemPrompt = msg.getContent();
            } else if (role == Role.USER) {
                String text = msg.getContent() == null ? "" : msg.getContent();
                if (msg.getToolCallId() != null && !msg.getToolCallId().isBlank()) {
                    paramsBuilder.addUserMessageOfBlockParams(List.of(
                            ContentBlockParam.ofToolResult(
                                    ToolResultBlockParam.builder()
                                            .toolUseId(msg.getToolCallId())
                                            .content(text)
                                            .isError(isFailedObservation(msg))
                                            .build())));
                } else {
                    paramsBuilder.addUserMessageOfBlockParams(List.of(
                            ContentBlockParam.ofText(
                                    TextBlockParam.builder()
                                            .text(text)
                                            .build())));
                }
            } else if (role == Role.ASSISTANT) {
                List<ContentBlockParam> blocks = toAssistantBlocks(msg);
                if (!blocks.isEmpty()) {
                    paramsBuilder.addAssistantMessageOfBlockParams(blocks);
                }
            }
        }

        if (systemPrompt != null && !systemPrompt.isBlank()) {
            paramsBuilder.system(systemPrompt);
        }

        for (ToolDefinition toolDef : availableTools) {
            paramsBuilder.addTool(toAnthropicTool(toolDef));
        }

        com.anthropic.models.messages.Message response;
        try {
            response = client.messages().create(paramsBuilder.build());
        } catch (Exception e) {
            throw new IllegalStateException("Claude/Zhipu API 请求失败: " + e.getMessage(), e);
        }

        StringBuilder content = new StringBuilder();
        List<ToolCall> toolCalls = new ArrayList<>();

        for (ContentBlock block : response.content()) {
            if (block.isText()) {
                content.append(block.asText().text());
            } else if (block.isToolUse()) {
                ToolUseBlock toolUse = block.asToolUse();
                toolCalls.add(new ToolCall(
                        toolUse.id(),
                        toolUse.name(),
                        jsonValueToJsonNode(toolUse._input())));
            }
        }

        Usage usage = extractUsage(response);
        Message message = new Message(
                Role.ASSISTANT,
                content.toString(),
                toolCalls.isEmpty() ? null : toolCalls,
                null,
                usage.isPresent() ? usage : null);
        return GenerationResult.of(message, usage);
    }

    private static Usage extractUsage(com.anthropic.models.messages.Message response) {
        var usage = response.usage();
        if (usage == null) {
            return Usage.EMPTY;
        }
        int input = (int) usage.inputTokens();
        int output = (int) usage.outputTokens();
        return new Usage(input, output, input + output);
    }

    private static List<ContentBlockParam> toAssistantBlocks(Message msg) {
        List<ContentBlockParam> blocks = new ArrayList<>();
        if (msg.getContent() != null && !msg.getContent().isEmpty()) {
            blocks.add(ContentBlockParam.ofText(
                    TextBlockParam.builder()
                            .text(msg.getContent())
                            .build()));
        }
        if (msg.getToolCalls() != null) {
            for (ToolCall tc : msg.getToolCalls()) {
                blocks.add(ContentBlockParam.ofToolUse(
                        ToolUseBlockParam.builder()
                                .id(tc.id())
                                .name(tc.name())
                                .input(toToolInput(tc.arguments()))
                                .build()));
            }
        }
        return blocks;
    }

    private static boolean isFailedObservation(Message msg) {
        ToolOutcome outcome = msg.getOutcome();
        return outcome == ToolOutcome.FAILED || outcome == ToolOutcome.UNKNOWN;
    }

    private static Tool toAnthropicTool(ToolDefinition toolDef) {
        Tool.Builder toolBuilder = Tool.builder()
                .name(toolDef.name())
                .description(toolDef.description());

        JsonNode inputSchema = toolDef.inputSchema();
        if (inputSchema != null && !inputSchema.isNull()) {
            Tool.InputSchema.Builder schemaBuilder = Tool.InputSchema.builder();

            JsonNode properties = inputSchema.get("properties");
            if (properties != null && !properties.isNull()) {
                Tool.InputSchema.Properties.Builder propsBuilder =
                        Tool.InputSchema.Properties.builder();
                Map<String, Object> propsMap = OBJECT_MAPPER.convertValue(
                        properties, new TypeReference<Map<String, Object>>() {});
                for (Map.Entry<String, Object> entry : propsMap.entrySet()) {
                    propsBuilder.putAdditionalProperty(
                            entry.getKey(), JsonValue.from(entry.getValue()));
                }
                schemaBuilder.properties(propsBuilder.build());
            }

            JsonNode required = inputSchema.get("required");
            if (required != null && required.isArray()) {
                List<String> requiredList = new ArrayList<>();
                required.forEach(node -> requiredList.add(node.asText()));
                schemaBuilder.required(requiredList);
            }

            toolBuilder.inputSchema(schemaBuilder.build());
        }

        return toolBuilder.build();
    }

    private static ToolUseBlockParam.Input toToolInput(JsonNode arguments) {
        ToolUseBlockParam.Input.Builder builder = ToolUseBlockParam.Input.builder();
        if (arguments == null || arguments.isNull() || !arguments.isObject()) {
            return builder.build();
        }
        Map<String, Object> map = OBJECT_MAPPER.convertValue(
                arguments, new TypeReference<Map<String, Object>>() {});
        for (Map.Entry<String, Object> entry : map.entrySet()) {
            builder.putAdditionalProperty(entry.getKey(), JsonValue.from(entry.getValue()));
        }
        return builder.build();
    }

    private static JsonNode jsonValueToJsonNode(JsonValue jsonValue) {
        JsonNode node = jsonValue.convert(JsonNode.class);
        if (node == null) {
            return OBJECT_MAPPER.createObjectNode();
        }
        return node;
    }
}

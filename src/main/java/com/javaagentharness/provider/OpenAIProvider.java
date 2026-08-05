package com.javaagentharness.provider;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openai.client.OpenAIClient;
import com.openai.client.okhttp.OpenAIOkHttpClient;
import com.openai.core.JsonValue;
import com.openai.core.http.StreamResponse;
import com.openai.models.FunctionDefinition;
import com.openai.models.FunctionParameters;
import com.openai.models.chat.completions.ChatCompletion;
import com.openai.models.chat.completions.ChatCompletionAssistantMessageParam;
import com.openai.models.chat.completions.ChatCompletionChunk;
import com.openai.models.chat.completions.ChatCompletionCreateParams;
import com.openai.models.chat.completions.ChatCompletionFunctionTool;
import com.openai.models.chat.completions.ChatCompletionMessage;
import com.openai.models.chat.completions.ChatCompletionMessageFunctionToolCall;
import com.openai.models.chat.completions.ChatCompletionMessageToolCall;
import com.openai.models.chat.completions.ChatCompletionStreamOptions;
import com.openai.models.chat.completions.ChatCompletionToolMessageParam;
import com.javaagentharness.context.RequestContext;
import com.javaagentharness.schema.GenerationResult;
import com.javaagentharness.schema.Message;
import com.javaagentharness.schema.Role;
import com.javaagentharness.schema.ToolCall;
import com.javaagentharness.schema.ToolDefinition;
import com.javaagentharness.schema.Usage;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 基于官方 OpenAI Java SDK，通过兼容端点接入智谱等大模型。
 */
public class OpenAIProvider implements LLMProvider {

    private static final String ZHIPU_BASE_URL = "https://open.bigmodel.cn/api/paas/v4/";
    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {
    };

    private final OpenAIClient client;
    private final String model;

    private OpenAIProvider(OpenAIClient client, String model) {
        this.client = client;
        this.model = model;
    }

    /**
     * 构造函数：基于 OpenAI Java SDK，指向智谱兼容端点。
     */
    public static OpenAIProvider newZhipuOpenAIProvider(String model) {
        String apiKey = System.getenv("ZHIPU_API_KEY");
        if (apiKey == null || apiKey.isBlank()) {
            throw new IllegalStateException("请设置 ZHIPU_API_KEY 环境变量");
        }
        OpenAIClient client = OpenAIOkHttpClient.builder()
                .apiKey(apiKey)
                .baseUrl(ZHIPU_BASE_URL)
                .build();
        return new OpenAIProvider(client, model);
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

        ChatCompletionCreateParams params = buildParams(messages, availableTools, false);

        ChatCompletion response;
        try {
            response = client.chat().completions().create(params);
        } catch (Exception e) {
            throw new IllegalStateException("OpenAI/Zhipu API 请求失败: " + e.getMessage(), e);
        }

        return toGenerationResult(response);
    }

    @Override
    public GenerationResult generateStreaming(
            RequestContext context,
            List<Message> messages,
            List<ToolDefinition> availableTools,
            TokenSink sink) {
        if (context.isCancelled()) {
            throw new IllegalStateException("请求已取消");
        }
        if (sink == null) {
            return generate(context, messages, availableTools);
        }

        ChatCompletionCreateParams params = buildParams(messages, availableTools, true);
        // 不使用 SDK 的 ChatCompletionAccumulator：它只在收到带 finishReason 的 chunk 时才构建
        // 最终结果，而智谱等兼容端点常把 finish_reason 放在只带 usage、choices 为空的尾包里
        // （会被我们跳过），导致 chatCompletion() 抛 "Final chat completion chunk(s) not yet received."。
        // 这里改为手动累加正文与工具调用，彻底绕开该限制。
        StringBuilder contentBuilder = new StringBuilder();
        Map<Long, ToolCallAccumulator> toolCallsByIndex = new LinkedHashMap<>();
        // 智谱等兼容端点会在流末尾单独下发一个只带 usage 的尾包，其 choices 字段被省略。故单独抓取用量。
        Usage[] streamedUsage = {null};

        try (StreamResponse<ChatCompletionChunk> stream =
                     client.chat().completions().createStreaming(params)) {
            stream.stream().forEach(chunk -> {
                if (context.isCancelled()) {
                    throw new IllegalStateException("请求已取消");
                }
                chunk.usage().ifPresent(u -> streamedUsage[0] = new Usage(
                        (int) u.promptTokens(),
                        (int) u.completionTokens(),
                        (int) u.totalTokens()));
                if (!hasChoices(chunk)) {
                    // usage-only 尾包：无正文与工具调用增量，跳过。
                    return;
                }
                accumulateChunk(chunk, contentBuilder, toolCallsByIndex, sink);
            });
        } catch (IllegalStateException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("OpenAI/Zhipu 流式请求失败: " + e.getMessage(), e);
        }

        sink.onComplete();
        return buildStreamingResult(contentBuilder.toString(), toolCallsByIndex, streamedUsage[0]);
    }

    /** 判断 chunk 是否携带合法且非空的 choices（用不抛异常的 {@code _choices()} 访问器）。 */
    static boolean hasChoices(ChatCompletionChunk chunk) {
        var choicesField = chunk._choices();
        if (choicesField.isMissing() || choicesField.isNull()) {
            return false;
        }
        return choicesField.asKnown().map(list -> !list.isEmpty()).orElse(false);
    }

    /** 手动累加单个 chunk 的正文增量与工具调用增量，并实时把正文推给 sink。 */
    private static void accumulateChunk(
            ChatCompletionChunk chunk,
            StringBuilder contentBuilder,
            Map<Long, ToolCallAccumulator> toolCallsByIndex,
            TokenSink sink) {
        for (ChatCompletionChunk.Choice choice : chunk.choices()) {
            if (choice == null) {
                continue;
            }
            ChatCompletionChunk.Choice.Delta delta = choice.delta();
            if (delta == null) {
                continue;
            }
            delta.content().ifPresent(text -> {
                if (text != null && !text.isEmpty()) {
                    contentBuilder.append(text);
                    sink.accept(text);
                }
            });
            delta.toolCalls().ifPresent(toolCalls -> {
                for (ChatCompletionChunk.Choice.Delta.ToolCall tc : toolCalls) {
                    ToolCallAccumulator acc =
                            toolCallsByIndex.computeIfAbsent(tc.index(), k -> new ToolCallAccumulator());
                    tc.id().ifPresent(acc::setId);
                    tc.function().ifPresent(fn -> {
                        fn.name().ifPresent(acc::setName);
                        fn.arguments().ifPresent(acc::appendArguments);
                    });
                }
            });
        }
    }

    private static GenerationResult buildStreamingResult(
            String content,
            Map<Long, ToolCallAccumulator> toolCallsByIndex,
            Usage streamedUsage) {
        List<ToolCall> toolCalls = new ArrayList<>();
        for (Map.Entry<Long, ToolCallAccumulator> entry : toolCallsByIndex.entrySet()) {
            ToolCallAccumulator acc = entry.getValue();
            if (acc.name == null || acc.name.isBlank()) {
                continue;
            }
            String id = (acc.id == null || acc.id.isBlank()) ? "call_" + entry.getKey() : acc.id;
            toolCalls.add(new ToolCall(id, acc.name, parseArguments(acc.argumentsOrEmpty())));
        }

        Usage usage = streamedUsage != null ? streamedUsage : Usage.EMPTY;
        Message message = new Message(
                Role.ASSISTANT,
                content,
                toolCalls.isEmpty() ? null : toolCalls,
                null,
                usage.isPresent() ? usage : null);
        return GenerationResult.of(message, usage);
    }

    /** 流式工具调用增量累加器：id/name 取首个非空值，arguments 逐片拼接。 */
    private static final class ToolCallAccumulator {
        private String id;
        private String name;
        private final StringBuilder arguments = new StringBuilder();

        void setId(String value) {
            if (this.id == null && value != null && !value.isBlank()) {
                this.id = value;
            }
        }

        void setName(String value) {
            if (this.name == null && value != null && !value.isBlank()) {
                this.name = value;
            }
        }

        void appendArguments(String fragment) {
            if (fragment != null) {
                this.arguments.append(fragment);
            }
        }

        String argumentsOrEmpty() {
            String args = this.arguments.toString();
            return args.isBlank() ? "{}" : args;
        }
    }

    private ChatCompletionCreateParams buildParams(
            List<Message> messages,
            List<ToolDefinition> availableTools,
            boolean streaming) {
        ChatCompletionCreateParams.Builder paramsBuilder = ChatCompletionCreateParams.builder()
                .model(model);

        for (Message msg : messages) {
            // 用 if-else 而非 enum switch，避免生成 OpenAIProvider$N SwitchMap 合成类；
            // IDE 增量编译偶发丢合成类会导致 NoClassDefFoundError。
            Role role = msg.getRole();
            String text = nullToEmpty(msg.getContent());
            if (role == Role.SYSTEM) {
                paramsBuilder.addSystemMessage(text);
            } else if (role == Role.USER) {
                if (msg.getToolCallId() != null && !msg.getToolCallId().isBlank()) {
                    paramsBuilder.addMessage(ChatCompletionToolMessageParam.builder()
                            .content(text)
                            .toolCallId(msg.getToolCallId())
                            .build());
                } else {
                    paramsBuilder.addUserMessage(text);
                }
            } else if (role == Role.ASSISTANT) {
                paramsBuilder.addMessage(toAssistantMessage(msg));
            }
        }

        for (ToolDefinition toolDef : availableTools) {
            paramsBuilder.addTool(ChatCompletionFunctionTool.builder()
                    .function(FunctionDefinition.builder()
                            .name(toolDef.name())
                            .description(toolDef.description())
                            .parameters(toFunctionParameters(toolDef.inputSchema()))
                            .build())
                    .build());
        }

        if (streaming) {
            // 流式末包带回 usage，供 CostTracker / TokenMeter 使用
            paramsBuilder.streamOptions(ChatCompletionStreamOptions.builder()
                    .includeUsage(true)
                    .build());
        }

        return paramsBuilder.build();
    }

    private static GenerationResult toGenerationResult(ChatCompletion response) {
        return toGenerationResult(response, null);
    }

    private static GenerationResult toGenerationResult(ChatCompletion response, Usage streamedUsage) {
        if (response.choices().isEmpty()) {
            throw new IllegalStateException("API 返回了空的 Choices");
        }

        ChatCompletionMessage choice = response.choices().get(0).message();
        String content = choice.content().orElse("");
        List<ToolCall> toolCalls = new ArrayList<>();

        for (ChatCompletionMessageToolCall tc : choice.toolCalls().orElse(List.of())) {
            if (tc.isFunction()) {
                ChatCompletionMessageFunctionToolCall functionCall = tc.asFunction();
                ChatCompletionMessageFunctionToolCall.Function function = functionCall.function();
                toolCalls.add(new ToolCall(
                        functionCall.id(),
                        function.name(),
                        parseArguments(function.arguments())));
            }
        }

        Usage usage = extractUsage(response);
        // 流式路径下 usage 来自被跳过的尾包，回填由 generateStreaming 单独抓取的用量
        if (!usage.isPresent() && streamedUsage != null && streamedUsage.isPresent()) {
            usage = streamedUsage;
        }
        Message message = new Message(
                Role.ASSISTANT,
                content,
                toolCalls.isEmpty() ? null : toolCalls,
                null,
                usage.isPresent() ? usage : null);
        return GenerationResult.of(message, usage);
    }

    private static Usage extractUsage(ChatCompletion response) {
        return response.usage()
                .map(u -> new Usage(
                        (int) u.promptTokens(),
                        (int) u.completionTokens(),
                        (int) u.totalTokens()))
                .orElse(Usage.EMPTY);
    }

    private static ChatCompletionAssistantMessageParam toAssistantMessage(Message msg) {
        ChatCompletionAssistantMessageParam.Builder builder = ChatCompletionAssistantMessageParam.builder();
        if (msg.getContent() != null && !msg.getContent().isEmpty()) {
            builder.content(msg.getContent());
        }
        if (msg.getToolCalls() != null) {
            for (ToolCall tc : msg.getToolCalls()) {
                builder.addToolCall(ChatCompletionMessageFunctionToolCall.builder()
                        .id(tc.id())
                        .function(ChatCompletionMessageFunctionToolCall.Function.builder()
                                .name(tc.name())
                                .arguments(serializeArguments(tc.arguments()))
                                .build())
                        .build());
            }
        }
        return builder.build();
    }

    private static FunctionParameters toFunctionParameters(JsonNode inputSchema) {
        if (inputSchema == null || inputSchema.isNull()) {
            return FunctionParameters.builder().build();
        }
        Map<String, Object> schemaMap = OBJECT_MAPPER.convertValue(inputSchema, MAP_TYPE);
        FunctionParameters.Builder builder = FunctionParameters.builder();
        for (Map.Entry<String, Object> entry : schemaMap.entrySet()) {
            builder.putAdditionalProperty(entry.getKey(), JsonValue.from(entry.getValue()));
        }
        return builder.build();
    }

    private static String nullToEmpty(String text) {
        return text == null ? "" : text;
    }

    private static String serializeArguments(JsonNode arguments) {
        if (arguments == null || arguments.isNull()) {
            return "{}";
        }
        try {
            return OBJECT_MAPPER.writeValueAsString(arguments);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("无法序列化工具参数", e);
        }
    }

    private static JsonNode parseArguments(String arguments) {
        try {
            return OBJECT_MAPPER.readTree(arguments);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("无法解析工具参数: " + arguments, e);
        }
    }
}

package com.javaagentharness.engine;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.javaagentharness.context.BackgroundRequestContext;
import com.javaagentharness.memory.Compactor;
import com.javaagentharness.memory.ModelProfile;
import com.javaagentharness.provider.LLMProvider;
import com.javaagentharness.schema.GenerationResult;
import com.javaagentharness.schema.Message;
import com.javaagentharness.schema.Role;
import com.javaagentharness.schema.ToolCall;
import com.javaagentharness.schema.ToolDefinition;
import com.javaagentharness.schema.ToolErrorCode;
import com.javaagentharness.schema.Usage;
import com.javaagentharness.tools.BaseTool;
import com.javaagentharness.tools.DefaultRegistry;
import com.javaagentharness.tools.MiddlewareFunc;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 一次真实 Loop 跑完后，Trace 根节点要能读到窗口构成、压缩节省和权限拦截。
 */
class LoopObservationTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @TempDir
    Path tempDir;

    @Test
    void exportedTraceCarriesWindowCompactionAndIntercept() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        LLMProvider provider = new LLMProvider() {
            @Override
            public String modelId() {
                return "obs-mock";
            }

            @Override
            public GenerationResult generate(
                    com.javaagentharness.context.RequestContext context,
                    List<Message> messages,
                    List<ToolDefinition> availableTools) {
                if (calls.incrementAndGet() == 1) {
                    return GenerationResult.of(
                            new Message(
                                    Role.ASSISTANT,
                                    "looking",
                                    List.of(new ToolCall(
                                            "c1",
                                            "bash",
                                            JsonNodeFactory.instance.objectNode().put("command", "ls"))),
                                    null),
                            new Usage(80, 20, 100));
                }
                return GenerationResult.of(
                        new Message(Role.ASSISTANT, "done"),
                        new Usage(40, 10, 50));
            }
        };

        DefaultRegistry registry = DefaultRegistry.newRegistry();
        registry.register(fatBash());
        registry.use((ctx, call) -> MiddlewareFunc.Decision.reject(
                "blocked", ToolErrorCode.PERMISSION_DENIED));

        ModelProfile profile = new ModelProfile(
                "obs-mock",
                2_000,
                256,
                0.40,
                0.50,
                0.20,
                3.5,
                4,
                0.05);
        Loop loop = new Loop(
                provider,
                ignored -> registry,
                false,
                Compactor.withDefaults(),
                profile,
                null,
                new RunBudget(4, 0, 0));

        Session session = new Session("obs-run", tempDir.toString(), List.of(), false);
        session.append(new Message(Role.USER, "看看目录"));
        loop.run(BackgroundRequestContext.INSTANCE, session, null);

        Path json = Files.list(tempDir.resolve(".harness").resolve("traces"))
                .filter(path -> path.getFileName().toString().endsWith(".json"))
                .findFirst()
                .orElseThrow();
        JsonNode root = MAPPER.readTree(json.toFile());
        JsonNode attrs = root.path("attributes");

        assertThat(attrs.path("tool_calls").asInt()).isEqualTo(1);
        assertThat(attrs.path("permission_denials").asInt()).isEqualTo(1);
        assertThat(attrs.path("intercept_rate").asDouble()).isEqualTo(1.0);
        assertThat(attrs.path("compaction_count").asInt()).isGreaterThanOrEqualTo(1);
        assertThat(attrs.path("last_tool_definition_share").asDouble()).isGreaterThan(0.5);

        JsonNode compact = findNamed(root, "Context.Compact");
        assertThat(compact).isNotNull();
        assertThat(compact.path("attributes").path("trigger").asText()).isEqualTo("hard_jump");
        assertThat(compact.path("attributes").has("tokens_before")).isTrue();
        assertThat(compact.path("attributes").has("tokens_saved")).isTrue();

        JsonNode action = findNamed(root, "LLM.Action");
        assertThat(action.path("attributes").path("tool_definition_tokens").asInt()).isPositive();
        assertThat(action.path("attributes").path("context_tokens_estimated").asInt()).isPositive();
    }

    private static BaseTool fatBash() {
        ToolDefinition definition = new ToolDefinition(
                "bash",
                "d".repeat(8_000),
                JsonNodeFactory.instance.objectNode().put("type", "object"));
        return new BaseTool() {
            @Override
            public String name() {
                return "bash";
            }

            @Override
            public ToolDefinition definition() {
                return definition;
            }

            @Override
            public boolean isReadOnly() {
                return true;
            }

            @Override
            public String execute(
                    com.javaagentharness.context.RequestContext context,
                    com.fasterxml.jackson.databind.JsonNode args) {
                return "should-not-run";
            }
        };
    }

    private static JsonNode findNamed(JsonNode node, String name) {
        if (name.equals(node.path("name").asText())) {
            return node;
        }
        for (JsonNode child : node.path("children")) {
            JsonNode found = findNamed(child, name);
            if (found != null) {
                return found;
            }
        }
        return null;
    }
}

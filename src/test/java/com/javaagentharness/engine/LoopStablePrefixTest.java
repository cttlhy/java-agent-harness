package com.javaagentharness.engine;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.javaagentharness.context.BackgroundRequestContext;
import com.javaagentharness.demo.BashMockTool;
import com.javaagentharness.memory.Compactor;
import com.javaagentharness.memory.ModelProfile;
import com.javaagentharness.memory.TokenBudget;
import com.javaagentharness.provider.LLMProvider;
import com.javaagentharness.schema.GenerationResult;
import com.javaagentharness.schema.Message;
import com.javaagentharness.schema.Role;
import com.javaagentharness.schema.ToolCall;
import com.javaagentharness.schema.ToolDefinition;
import com.javaagentharness.schema.Usage;
import com.javaagentharness.tools.DefaultRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * B1：常规回合（未触 hard 水位）应保持 prompt 前缀稳定，便于 provider 侧 prompt caching。
 */
class LoopStablePrefixTest {

    @TempDir
    Path tempDir;

    @Test
    void consecutiveTurnsKeepStablePromptPrefixUnderHardLimit() {
        AtomicInteger llmCalls = new AtomicInteger();
        List<List<Message>> capturedPrompts = new ArrayList<>();

        LLMProvider provider = new LLMProvider() {
            @Override
            public String modelId() {
                return "mock-stable-prefix";
            }

            @Override
            public GenerationResult generate(
                    com.javaagentharness.context.RequestContext context,
                    List<Message> messages,
                    List<ToolDefinition> availableTools) {
                llmCalls.incrementAndGet();
                capturedPrompts.add(List.copyOf(messages));
                int turn = llmCalls.get();
                if (turn < 5) {
                    return GenerationResult.of(
                            new Message(
                                    Role.ASSISTANT,
                                    "working-" + turn,
                                    List.of(new ToolCall(
                                            "c" + turn,
                                            "bash",
                                            JsonNodeFactory.instance.objectNode()
                                                    .put("command", "echo " + turn))),
                                    null),
                            new Usage(50, 20, 70));
                }
                return GenerationResult.of(
                        new Message(Role.ASSISTANT, "done-" + turn),
                        new Usage(50, 20, 70));
            }
        };

        var registry = DefaultRegistry.newRegistry();
        registry.register(new BashMockTool());

        Loop loop = new Loop(
                provider,
                ignored -> registry,
                false,
                Compactor.withDefaults(),
                ModelProfile.forModel(provider.modelId()),
                null,
                new RunBudget(5, 0, 0));

        Session session = new Session("stable-prefix", tempDir.toString(), List.of(), false);
        session.append(new Message(Role.USER, "start task"));

        int turns = loop.run(BackgroundRequestContext.INSTANCE, session, null).turnCount();

        assertThat(turns).isEqualTo(5);
        assertThat(capturedPrompts).hasSizeGreaterThanOrEqualTo(5);

        String prevPrefixHash = null;
        int prevSize = 0;
        for (int i = 0; i < capturedPrompts.size(); i++) {
            List<Message> prompt = capturedPrompts.get(i);
            if (i == 0) {
                prevPrefixHash = prefixHash(prompt, prompt.size());
                prevSize = prompt.size();
                continue;
            }
            assertThat(prompt.size()).isGreaterThanOrEqualTo(prevSize);
            String prefixHash = prefixHash(prompt, prevSize);
            assertThat(prefixHash)
                    .as("turn %d prefix (first %d msgs) should match turn %d full prompt hash",
                            i + 1, prevSize, i)
                    .isEqualTo(prevPrefixHash);
            prevPrefixHash = prefixHash(prompt, prompt.size());
            prevSize = prompt.size();
        }
    }

    @Test
    void compactHardJumpSkipsBelowHardWatermark() {
        List<Message> msgs = List.of(
                new Message(Role.SYSTEM, "sys"),
                new Message(Role.USER, "hello"),
                new Message(Role.ASSISTANT, "hi"));
        Compactor compactor = Compactor.withDefaults();
        TokenBudget budget = new TokenBudget(10, 50_000, 5, 60_000);

        List<Message> out = compactor.compactHardJump(
                msgs, budget, new com.javaagentharness.memory.TokenMeter(ModelProfile.defaults()), List.of());

        assertThat(out).isSameAs(msgs);
    }

    private static String prefixHash(List<Message> messages, int count) {
        StringBuilder sb = new StringBuilder();
        int limit = Math.min(count, messages.size());
        for (int i = 0; i < limit; i++) {
            Message m = messages.get(i);
            sb.append(m.getRole()).append('|');
            sb.append(m.getContent() == null ? "" : m.getContent()).append('|');
            sb.append(m.getToolCallId() == null ? "" : m.getToolCallId()).append('\n');
        }
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(sb.toString().getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}

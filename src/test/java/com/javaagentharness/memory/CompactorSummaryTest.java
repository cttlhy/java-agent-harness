package com.javaagentharness.memory;

import com.javaagentharness.context.RequestContext;
import com.javaagentharness.provider.LLMProvider;
import com.javaagentharness.schema.GenerationResult;
import com.javaagentharness.schema.Message;
import com.javaagentharness.schema.Role;
import com.javaagentharness.schema.ToolDefinition;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class CompactorSummaryTest {

    @TempDir
    Path workDir;

    @Test
    void hardJumpWritesStructuralSummaryWhenNoProvider() throws Exception {
        List<Message> msgs = paddedHistory(24);
        Compactor compactor = new Compactor(4);
        TokenBudget budget = new TokenBudget(80, 100, 40, 200);
        TokenMeter meter = new TokenMeter(ModelProfile.defaults());

        List<Message> out = compactor.compactHardJump(
                msgs,
                budget,
                meter,
                List.of(),
                new CompactionContext(null, workDir.toString(), "sess-1"));

        assertThat(out.stream().anyMatch(m ->
                m.getRole() == Role.SYSTEM && m.getContent().contains("[会话压缩摘要]"))).isTrue();

        Path summaryFile = SessionSummaryStore.summaryFile(workDir.toString(), "sess-1");
        assertThat(Files.isRegularFile(summaryFile)).isTrue();
        String markdown = Files.readString(summaryFile, StandardCharsets.UTF_8);
        assertThat(markdown).contains("## Completed");
        assertThat(markdown).contains("Files touched");
    }

    @Test
    void hardJumpUsesLlmSummaryWhenProviderAvailable() throws Exception {
        List<Message> msgs = paddedHistory(24);
        Compactor compactor = new Compactor(4);
        TokenBudget budget = new TokenBudget(80, 100, 40, 200);
        TokenMeter meter = new TokenMeter(ModelProfile.defaults());

        LLMProvider summaryProvider = (RequestContext ctx, List<Message> messages, List<ToolDefinition> tools) ->
                GenerationResult.of(
                        new Message(Role.ASSISTANT, "## Completed\n- did thing\n## Conclusions\n- ok"),
                        null);

        List<Message> out = compactor.compactHardJump(
                msgs,
                budget,
                meter,
                List.of(),
                new CompactionContext(summaryProvider, workDir.toString(), "sess-llm"));

        Message summary = out.stream()
                .filter(m -> m.getRole() == Role.SYSTEM && m.getContent().contains("[会话压缩摘要]"))
                .findFirst()
                .orElseThrow();
        assertThat(summary.getContent()).contains("did thing");

        String markdown = Files.readString(
                SessionSummaryStore.summaryFile(workDir.toString(), "sess-llm"),
                StandardCharsets.UTF_8);
        assertThat(markdown).contains("did thing");
    }

    private static List<Message> paddedHistory(int pairs) {
        List<Message> msgs = new ArrayList<>();
        msgs.add(new Message(Role.SYSTEM, "sys"));
        for (int i = 0; i < pairs; i++) {
            msgs.add(new Message(Role.USER, "padding-" + i + "-" + "Z".repeat(200)));
            msgs.add(new Message(Role.ASSISTANT, "reply-" + i + "-" + "Y".repeat(200)));
        }
        return msgs;
    }
}

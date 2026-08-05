package com.javaagentharness.context;

import com.javaagentharness.engine.Loop;
import com.javaagentharness.engine.RunResult;
import com.javaagentharness.engine.Session;
import com.javaagentharness.memory.Compactor;
import com.javaagentharness.memory.ModelProfile;
import com.javaagentharness.provider.LLMProvider;
import com.javaagentharness.schema.GenerationResult;
import com.javaagentharness.schema.Message;
import com.javaagentharness.schema.Role;
import com.javaagentharness.schema.ToolDefinition;
import com.javaagentharness.tools.DefaultRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

class RequestContextDeadlineTest {

    @TempDir
    Path tempDir;

    @Test
    void deadlineForwardsThroughChildContext() {
        Instant deadline = Instant.now().plusSeconds(60);
        RequestContext parent = BackgroundRequestContext.INSTANCE.withDeadline(deadline);
        ChildRequestContext child = parent.spawnChild();

        assertThat(child.deadline()).contains(deadline);
        assertThat(child.isPastDeadline()).isFalse();
    }

    @Test
    void loopStopsWhenPastDeadline() {
        AtomicInteger llmCalls = new AtomicInteger();
        LLMProvider provider = new LLMProvider() {
            @Override
            public GenerationResult generate(
                    RequestContext context,
                    List<Message> messages,
                    List<ToolDefinition> availableTools) {
                llmCalls.incrementAndGet();
                return GenerationResult.of(new Message(Role.ASSISTANT, "done"));
            }
        };

        Loop loop = new Loop(
                provider,
                ignored -> DefaultRegistry.newRegistry(),
                false,
                Compactor.withDefaults(),
                ModelProfile.forModel("mock"));

        Session session = new Session("deadline-test", tempDir.toString(), List.of(), false);
        session.append(new Message(Role.USER, "hello"));

        RequestContext ctx = BackgroundRequestContext.INSTANCE
                .withDeadline(Instant.now().minusSeconds(1));

        RunResult result = loop.run(ctx, session, null);

        assertThat(result.outcome()).isEqualTo(RunResult.Outcome.CANCELLED);
        assertThat(llmCalls.get()).isZero();
    }
}

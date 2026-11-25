package com.javaagentharness.observability;

import com.javaagentharness.context.BackgroundRequestContext;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class ContextObservationTest {

    @Test
    void rollupKeepsToolShareFromLastRealCallAndSumsCompaction() {
        Trace.StartResult root = Trace.startSpan(BackgroundRequestContext.INSTANCE, "Agent.Run");

        Trace.StartResult action = Trace.startSpan(root.context(), "LLM.Action");
        ContextObservation.recordWindow(action.span(), 2600, 300, 2300);
        action.span().addAttribute("estimated_cost", 0.0015);
        action.span().endSpan();

        ContextObservation.recordCompaction(action.context(), "hard_jump", 3000, 1700, 18, 7);
        ContextObservation.recordCompaction(action.context(), "aggressive", 1700, 1900, 7, 7);

        Trace.StartResult wrap = Trace.startSpan(root.context(), "LLM.WrapUp");
        ContextObservation.recordWindow(wrap.span(), 120, 120, 0);
        wrap.span().endSpan();

        ContextObservation.rollup(root.span(), 4, 1);

        assertThat(root.span().getAttributes())
                .containsEntry("compaction_count", 2)
                .containsEntry("compaction_tokens_before", 4700)
                .containsEntry("compaction_tokens_after", 3600)
                .containsEntry("compaction_tokens_saved", 1100)
                .containsEntry("tool_calls", 4)
                .containsEntry("permission_denials", 1)
                .containsEntry("intercept_rate", 0.25)
                .containsEntry("last_tool_definition_share", ContextObservation.share(2300, 2600))
                .containsEntry("estimated_cost_usd", 0.0015);
        assertThat(action.span().getChildren()).hasSize(2);
        assertThat(action.span().getChildren().get(0).getAttributes())
                .containsEntry("tokens_saved", 1300)
                .containsEntry("trigger", "hard_jump");
    }

    @Test
    void unchangedCompactionDoesNotOpenSpan() {
        Trace.StartResult root = Trace.startSpan(BackgroundRequestContext.INSTANCE, "Agent.Run");
        ContextObservation.recordCompaction(root.context(), "hard_jump", 100, 100, 4, 4);
        assertThat(root.span().getChildren()).isEmpty();
    }

    @Test
    void compactionWithoutOpenTraceOnlyLogs() {
        ContextObservation.recordCompaction(BackgroundRequestContext.INSTANCE, "hard_jump", 10, 4, 3, 2);
        assertThat(Trace.spanOf(BackgroundRequestContext.INSTANCE)).isNull();
    }
}

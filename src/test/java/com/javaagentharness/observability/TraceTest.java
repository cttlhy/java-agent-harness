package com.javaagentharness.observability;

import com.javaagentharness.context.BackgroundRequestContext;
import com.javaagentharness.context.ChildRequestContext;
import com.javaagentharness.context.RequestContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

class TraceTest {

    @Test
    void childrenInheritTraceIdAndGetDistinctSpanIds() {
        Trace.StartResult root = Trace.startSpan(BackgroundRequestContext.INSTANCE, "Agent.Run");
        Trace.StartResult turn = Trace.startSpan(root.context(), "Turn-1");
        Trace.StartResult tool = Trace.startSpan(turn.context(), "Tool.bash");

        assertThat(root.span().getTraceId()).isEqualTo(turn.span().getTraceId());
        assertThat(turn.span().getTraceId()).isEqualTo(tool.span().getTraceId());
        assertThat(root.span().getSpanId())
                .isNotEqualTo(turn.span().getSpanId())
                .isNotEqualTo(tool.span().getSpanId());
        assertThat(root.span().getChildren()).containsExactly(turn.span());
        assertThat(turn.span().getChildren()).containsExactly(tool.span());
    }

    @Test
    void spanOfUnwrapsChildRequestContext() {
        Trace.StartResult root = Trace.startSpan(BackgroundRequestContext.INSTANCE, "Agent.Run");
        ChildRequestContext child = root.context().spawnChild();

        assertThat(Trace.spanOf(child)).isSameAs(root.span());
    }

    @Test
    void recordErrorSetsStatusAndMessage() {
        Trace.StartResult root = Trace.startSpan(BackgroundRequestContext.INSTANCE, "Agent.Run");
        root.span().recordError(new IllegalStateException("boom"));
        root.span().endSpan();

        assertThat(root.span().getStatus()).isEqualTo(Span.Status.ERROR);
        assertThat(root.span().getErrorMessage()).isEqualTo("boom");
        assertThat(root.span().getAttributes()).containsEntry("error", true);
    }

    @Test
    void endSpanDefaultsToOk(@TempDir Path workDir) throws Exception {
        Trace.StartResult root = Trace.startSpan(BackgroundRequestContext.INSTANCE, "Agent.Run");
        root.span().addAttribute("SessionID", "s1");
        root.span().endSpan();

        TraceExportResult exported = Trace.exportTrace(root.span(), workDir.toString(), "s1");
        String json = Files.readString(exported.jsonFile());
        String html = Files.readString(exported.htmlFile());

        assertThat(root.span().getStatus()).isEqualTo(Span.Status.OK);
        assertThat(json).contains("\"trace_id\"");
        assertThat(json).contains("\"span_id\"");
        assertThat(json).contains("\"status\"");
        assertThat(json).contains("Agent.Run");
        // 紧凑 JSON：无 pretty-print 缩进
        assertThat(json).doesNotContain("\n  ");
        assertThat(html).contains("JavaAgentHarness Trace Replay");
        assertThat(html).contains("trace-data");
        assertThat(html).contains("工具定义占比");
        assertThat(html).contains("权限拦截");
        assertThat(html).contains(root.span().getTraceId());
    }

    @Test
    void htmlGanttShowsParallelToolOverlap(@TempDir Path workDir) throws Exception {
        Trace.StartResult root = Trace.startSpan(BackgroundRequestContext.INSTANCE, "Agent.Run");
        Trace.StartResult turn = Trace.startSpan(root.context(), "Turn-1");
        Trace.StartResult bash = Trace.startSpan(turn.context(), "Tool.bash");
        Trace.StartResult write = Trace.startSpan(turn.context(), "Tool.write_file");
        bash.span().endSpan();
        write.span().endSpan();
        turn.span().endSpan();
        root.span().endSpan();

        TraceExportResult exported = Trace.exportTrace(root.span(), workDir.toString(), "parallel");
        String html = Files.readString(exported.htmlFile());

        assertThat(html).contains("Tool.bash");
        assertThat(html).contains("Tool.write_file");
        assertThat(html).contains("bar");
        assertThat(Files.exists(exported.jsonFile())).isTrue();
        assertThat(exported.htmlFile().getFileName().toString()).endsWith(".html");
    }

    @Test
    void toolTrackerCreatesChildSpanUnderParent() {
        RecordingRegistry inner = new RecordingRegistry();
        ToolLatencyTracker tracker = new ToolLatencyTracker(inner);

        Trace.StartResult turn = Trace.startSpan(BackgroundRequestContext.INSTANCE, "Turn-1");
        RequestContext turnCtx = turn.context();

        var call = new com.javaagentharness.schema.ToolCall("tc-1", "bash", null);
        tracker.execute(turnCtx, call);

        assertThat(turn.span().getChildren()).hasSize(1);
        Span toolSpan = turn.span().getChildren().get(0);
        assertThat(toolSpan.getName()).isEqualTo("Tool.bash");
        assertThat(toolSpan.getTraceId()).isEqualTo(turn.span().getTraceId());
        assertThat(toolSpan.getStatus()).isEqualTo(Span.Status.OK);
        assertThat(toolSpan.getAttributes())
                .containsEntry("tool_name", "bash")
                .containsEntry("tool_call_id", "tc-1")
                .containsKey("latency_ms");
        assertThat(inner.lastContext).isNotNull();
        assertThat(Trace.spanOf(inner.lastContext)).isSameAs(toolSpan);
    }

    /** 仅记录 execute 收到的 context，便于断言 Span 传播。 */
    private static final class RecordingRegistry implements com.javaagentharness.tools.Registry {
        RequestContext lastContext;

        @Override
        public void register(com.javaagentharness.tools.BaseTool tool) {
        }

        @Override
        public void use(com.javaagentharness.tools.MiddlewareFunc middleware) {
        }

        @Override
        public java.util.List<com.javaagentharness.schema.ToolDefinition> getAvailableTools() {
            return java.util.List.of();
        }

        @Override
        public boolean isReadOnly(String toolName) {
            return true;
        }

        @Override
        public com.javaagentharness.schema.ToolResult execute(RequestContext context, com.javaagentharness.schema.ToolCall call) {
            lastContext = context;
            return com.javaagentharness.schema.ToolResult.ok(call.id(), "ok");
        }
    }
}

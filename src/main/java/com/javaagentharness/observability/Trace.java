package com.javaagentharness.observability;

import com.javaagentharness.context.ChildRequestContext;
import com.javaagentharness.context.RequestContext;
import com.javaagentharness.provider.ProviderTaskType;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;

/**
 * 链路追踪：开启跨度、级联到 {@link RequestContext}、导出本地产物。
 * <p>
 * 默认同时写出紧凑 JSON（程序消费）与 HTML 甘特图（浏览器回放）。
 * 未来可挂 OTLP 等 {@link TraceExporter} 实现，而不改业务埋点。
 */
public final class Trace {

    private static final TraceExporter JSON_EXPORTER = new JsonTraceExporter();
    private static final TraceExporter HTML_EXPORTER = new HtmlGanttExporter();
    private static final TraceExporter OTLP_EXPORTER = new OtlpHttpTraceExporter();

    private Trace() {
    }

    /**
     * 开启新跨度，并挂到衍生 {@link RequestContext} 上（供后续子跨度查找父节点）。
     * <p>
     * 根跨度生成新 {@code trace_id}；子跨度继承父节点的 {@code trace_id}。
     */
    public static StartResult startSpan(RequestContext ctx, String name) {
        Objects.requireNonNull(ctx, "ctx");
        Objects.requireNonNull(name, "name");

        Span parent = spanOf(ctx);
        String traceId = parent != null ? parent.getTraceId() : Span.newTraceId();
        Span span = new Span(name, traceId);
        if (parent != null) {
            parent.addChild(span);
        }
        return new StartResult(new TraceBoundRequestContext(ctx, span), span);
    }

    /**
     * 从 Context 取出当前 Span；未绑定则返回 {@code null}。
     * <p>
     * 会沿 {@link ChildRequestContext} 向上解包，避免 spawn 后丢失父 Span。
     */
    public static Span spanOf(RequestContext ctx) {
        RequestContext cur = ctx;
        while (cur != null) {
            if (cur instanceof TraceBoundRequestContext bound) {
                return bound.span();
            }
            if (cur instanceof ChildRequestContext child) {
                cur = child.parent();
                continue;
            }
            break;
        }
        return null;
    }

    /**
     * 导出根 Span：紧凑 JSON + HTML 甘特图。
     * <p>
     * 文件位于 {@code workDir/.harness/traces/trace_{sessionId}_{epoch}.{json|html}}。
     */
    public static TraceExportResult exportTrace(Span rootSpan, String workDir, String sessionId)
            throws IOException {
        Objects.requireNonNull(rootSpan, "rootSpan");
        Objects.requireNonNull(workDir, "workDir");
        Objects.requireNonNull(sessionId, "sessionId");

        Path traceDir = Paths.get(workDir, ".harness", "traces");
        Files.createDirectories(traceDir);

        String basename = String.format("trace_%s_%d", sessionId, Instant.now().getEpochSecond());
        Path json = JSON_EXPORTER.export(rootSpan, traceDir, basename);
        Path html = HTML_EXPORTER.export(rootSpan, traceDir, basename);
        Path otlp = OTLP_EXPORTER.export(rootSpan, traceDir, basename);
        return new TraceExportResult(json, html, otlp);
    }

    /**
     * @deprecated 请使用 {@link #exportTrace}；保留本方法以兼容旧调用，返回 JSON 路径。
     */
    @Deprecated
    public static Path exportTraceToFile(Span rootSpan, String workDir, String sessionId)
            throws IOException {
        return exportTrace(rootSpan, workDir, sessionId).jsonFile();
    }

    /** {@link #startSpan} 的返回值：衍生上下文 + 新建跨度。 */
    public record StartResult(RequestContext context, Span span) {
        public StartResult {
            Objects.requireNonNull(context, "context");
            Objects.requireNonNull(span, "span");
        }
    }

    /**
     * 携带当前 Span 的 {@link RequestContext} 包装，对应 Go {@code context.WithValue(..., span)}。
     */
    static final class TraceBoundRequestContext implements RequestContext {

        private final RequestContext delegate;
        private final Span span;

        TraceBoundRequestContext(RequestContext delegate, Span span) {
            this.delegate = Objects.requireNonNull(delegate, "delegate");
            this.span = Objects.requireNonNull(span, "span");
        }

        Span span() {
            return span;
        }

        @Override
        public boolean isCancelled() {
            return delegate.isCancelled();
        }

        @Override
        public Optional<Instant> deadline() {
            return delegate.deadline();
        }

        @Override
        public ProviderTaskType providerTaskType() {
            return delegate.providerTaskType();
        }

        @Override
        public int spawnDepth() {
            return delegate.spawnDepth();
        }

        @Override
        public RequestContext withSpawnDepth(int depth) {
            return new TraceBoundRequestContext(delegate.withSpawnDepth(depth), span);
        }

        @Override
        public ChildRequestContext spawnChild() {
            return new ChildRequestContext(this, spawnDepth() + 1);
        }

        @Override
        public String sessionId() {
            return delegate.sessionId();
        }

        @Override
        public RequestContext withSessionId(String sessionId) {
            return new TraceBoundRequestContext(delegate.withSessionId(sessionId), span);
        }

        @Override
        public RequestContext withDeadline(Instant deadline) {
            return new TraceBoundRequestContext(delegate.withDeadline(deadline), span);
        }

        @Override
        public RequestContext withProviderTaskType(ProviderTaskType taskType) {
            return new TraceBoundRequestContext(delegate.withProviderTaskType(taskType), span);
        }
    }
}

package com.javaagentharness.observability;

import java.io.IOException;
import java.nio.file.Path;

/**
 * Trace 导出后端：本地 JSON、HTML 甘特图，或未来的 OTLP 均可实现本接口。
 */
@FunctionalInterface
public interface TraceExporter {

    /**
     * 将根 Span 导出到指定目录。
     *
     * @param rootSpan  已结束的根跨度
     * @param traceDir  {@code workDir/.harness/traces}
     * @param basename  不含扩展名的文件名，如 {@code trace_session_epoch}
     * @return 写出的主文件路径
     */
    Path export(Span rootSpan, Path traceDir, String basename) throws IOException;
}

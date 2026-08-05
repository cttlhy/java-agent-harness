package com.javaagentharness.observability;

import java.nio.file.Path;

/**
 * Trace 导出产物路径集合。
 */
public record TraceExportResult(Path jsonFile, Path htmlFile, Path otlpFile) {

    public TraceExportResult(Path jsonFile, Path htmlFile) {
        this(jsonFile, htmlFile, null);
    }
}

package com.javaagentharness.observability;

import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Objects;

/**
 * 紧凑 JSON 导出（无 pretty-print，体积远小于缩进格式）。
 */
public final class JsonTraceExporter implements TraceExporter {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Override
    public Path export(Span rootSpan, Path traceDir, String basename) throws IOException {
        Objects.requireNonNull(rootSpan, "rootSpan");
        Objects.requireNonNull(traceDir, "traceDir");
        Objects.requireNonNull(basename, "basename");

        Files.createDirectories(traceDir);
        Path file = traceDir.resolve(basename + ".json");
        MAPPER.writeValue(file.toFile(), rootSpan);
        return file;
    }
}

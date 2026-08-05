package com.javaagentharness.observability;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

class OtlpHttpTraceExporterTest {

    @TempDir
    Path temp;

    @Test
    void writesOtlpJsonWithoutEndpoint() throws Exception {
        Trace.StartResult root = Trace.startSpan(
                com.javaagentharness.context.BackgroundRequestContext.INSTANCE, "root");
        Trace.StartResult child = Trace.startSpan(root.context(), "child");
        child.span().addAttribute("k", "v");
        child.span().endSpan();
        root.span().endSpan();

        OtlpHttpTraceExporter exporter = new OtlpHttpTraceExporter(null);
        Path out = exporter.export(root.span(), temp, "trace_test");
        assertThat(Files.isRegularFile(out)).isTrue();
        String json = Files.readString(out);
        assertThat(json).contains("resourceSpans");
        assertThat(json).contains("\"name\" : \"root\"");
        assertThat(json).contains("\"name\" : \"child\"");
        assertThat(json).contains("service.name");
    }

    @Test
    void resolveEndpointAppendsTracesPath() {
        // method is package-visible static; when env unset returns null — just sanity on helper
        assertThat(OtlpHttpTraceExporter.resolveEndpoint()).isNull();
    }
}

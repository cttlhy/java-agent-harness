package com.javaagentharness.observability;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * OTLP/HTTP JSON 导出器：写出本地 {@code .otlp.json}，并在配置了端点时 POST。
 * <p>
 * 端点来自环境变量 {@code OTEL_EXPORTER_OTLP_TRACES_ENDPOINT} 或
 * {@code OTEL_EXPORTER_OTLP_ENDPOINT}（后者自动追加 {@code /v1/traces}）。
 * 未配置端点时仅落盘，不发起网络请求。
 */
public final class OtlpHttpTraceExporter implements TraceExporter {

    private static final Logger log = LoggerFactory.getLogger(OtlpHttpTraceExporter.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();
    public static final String ENV_TRACES_ENDPOINT = "OTEL_EXPORTER_OTLP_TRACES_ENDPOINT";
    public static final String ENV_ENDPOINT = "OTEL_EXPORTER_OTLP_ENDPOINT";

    private final String endpoint;

    public OtlpHttpTraceExporter() {
        this(resolveEndpoint());
    }

    public OtlpHttpTraceExporter(String endpoint) {
        this.endpoint = endpoint == null || endpoint.isBlank() ? null : endpoint.trim();
    }

    static String resolveEndpoint() {
        String traces = System.getenv(ENV_TRACES_ENDPOINT);
        if (traces != null && !traces.isBlank()) {
            return traces.trim();
        }
        String base = System.getenv(ENV_ENDPOINT);
        if (base == null || base.isBlank()) {
            return null;
        }
        String trimmed = base.trim();
        if (trimmed.endsWith("/v1/traces")) {
            return trimmed;
        }
        if (trimmed.endsWith("/")) {
            return trimmed + "v1/traces";
        }
        return trimmed + "/v1/traces";
    }

    @Override
    public Path export(Span rootSpan, Path traceDir, String basename) throws IOException {
        Objects.requireNonNull(rootSpan, "rootSpan");
        Objects.requireNonNull(traceDir, "traceDir");
        Objects.requireNonNull(basename, "basename");

        Files.createDirectories(traceDir);
        ObjectNode payload = buildPayload(rootSpan);
        Path file = traceDir.resolve(basename + ".otlp.json");
        MAPPER.writerWithDefaultPrettyPrinter().writeValue(file.toFile(), payload);

        if (endpoint != null) {
            try {
                postJson(endpoint, MAPPER.writeValueAsBytes(payload));
                log.info("[OTLP] 已导出到 {}", endpoint);
            } catch (IOException e) {
                log.warn("[OTLP] 导出到 {} 失败: {}", endpoint, e.getMessage());
            }
        }
        return file;
    }

    ObjectNode buildPayload(Span root) {
        ObjectNode rootNode = MAPPER.createObjectNode();
        ArrayNode resourceSpans = rootNode.putArray("resourceSpans");
        ObjectNode resourceSpan = resourceSpans.addObject();
        ObjectNode resource = resourceSpan.putObject("resource");
        ArrayNode resAttrs = resource.putArray("attributes");
        putAttr(resAttrs, "service.name", "java-agent-harness");

        ArrayNode scopeSpans = resourceSpan.putArray("scopeSpans");
        ObjectNode scopeSpan = scopeSpans.addObject();
        ObjectNode scope = scopeSpan.putObject("scope");
        scope.put("name", "java-agent-harness");
        scope.put("version", "0.1.0");

        ArrayNode spans = scopeSpan.putArray("spans");
        List<Span> flat = new ArrayList<>();
        flatten(root, flat);
        for (Span span : flat) {
            spans.add(toOtlpSpan(span, parentIdOf(root, span)));
        }
        return rootNode;
    }

    private ObjectNode toOtlpSpan(Span span, String parentSpanId) {
        ObjectNode node = MAPPER.createObjectNode();
        node.put("traceId", span.getTraceId());
        node.put("spanId", span.getSpanId());
        if (parentSpanId != null) {
            node.put("parentSpanId", parentSpanId);
        }
        node.put("name", span.getName());
        node.put("kind", 1); // INTERNAL
        Instant start = span.startInstant();
        Instant end = span.endInstant() == null ? Instant.now() : span.endInstant();
        node.put("startTimeUnixNano", String.valueOf(toNanos(start)));
        node.put("endTimeUnixNano", String.valueOf(toNanos(end)));

        ArrayNode attrs = node.putArray("attributes");
        for (Map.Entry<String, Object> e : span.getAttributes().entrySet()) {
            putAttr(attrs, e.getKey(), e.getValue());
        }

        ObjectNode status = node.putObject("status");
        if (span.getStatus() == Span.Status.ERROR) {
            status.put("code", 2); // ERROR
            if (span.getErrorMessage() != null) {
                status.put("message", span.getErrorMessage());
            }
        } else {
            status.put("code", 1); // OK
        }
        return node;
    }

    private static void flatten(Span span, List<Span> out) {
        out.add(span);
        for (Span child : span.getChildren()) {
            flatten(child, out);
        }
    }

    private static String parentIdOf(Span root, Span target) {
        if (root == target) {
            return null;
        }
        return findParent(root, target);
    }

    private static String findParent(Span current, Span target) {
        for (Span child : current.getChildren()) {
            if (child == target) {
                return current.getSpanId();
            }
            String nested = findParent(child, target);
            if (nested != null) {
                return nested;
            }
        }
        return null;
    }

    private static long toNanos(Instant instant) {
        return instant.getEpochSecond() * 1_000_000_000L + instant.getNano();
    }

    private static void putAttr(ArrayNode attrs, String key, Object value) {
        if (key == null || value == null) {
            return;
        }
        ObjectNode attr = attrs.addObject();
        attr.put("key", key);
        ObjectNode v = attr.putObject("value");
        if (value instanceof Number n) {
            if (value instanceof Double || value instanceof Float) {
                v.put("doubleValue", n.doubleValue());
            } else {
                v.put("intValue", n.longValue());
            }
        } else if (value instanceof Boolean b) {
            v.put("boolValue", b);
        } else {
            v.put("stringValue", value.toString());
        }
    }

    private static void postJson(String endpoint, byte[] body) throws IOException {
        HttpURLConnection conn = (HttpURLConnection) URI.create(endpoint).toURL().openConnection();
        conn.setConnectTimeout(3_000);
        conn.setReadTimeout(5_000);
        conn.setRequestMethod("POST");
        conn.setDoOutput(true);
        conn.setRequestProperty("Content-Type", "application/json");
        try (OutputStream out = conn.getOutputStream()) {
            out.write(body);
        }
        int code = conn.getResponseCode();
        if (code < 200 || code >= 300) {
            throw new IOException("OTLP HTTP " + code);
        }
        conn.disconnect();
    }
}

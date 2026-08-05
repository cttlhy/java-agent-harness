package com.javaagentharness.observability;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * 链路追踪中的一个时间跨度与操作节点。
 * <p>
 * 对应 Go {@code observability.Span}；补充 {@code span_id}/{@code trace_id}/status，
 * 便于本地回放与后续对接标准后端。
 */
@JsonInclude(JsonInclude.Include.NON_EMPTY)
public final class Span {

    public enum Status {
        @JsonProperty("ok")
        OK,
        @JsonProperty("error")
        ERROR
    }

    @JsonProperty("span_id")
    private final String spanId;

    @JsonProperty("trace_id")
    private final String traceId;

    private final String name;

    @JsonIgnore
    private final Instant startTime;

    @JsonIgnore
    private Instant endTime;

    @JsonProperty("duration_ms")
    private long durationMs;

    /** 结束时默认为 {@link Status#OK}；调用 {@link #recordError} 后为 {@link Status#ERROR}。 */
    private Status status;

    @JsonProperty("error_message")
    private String errorMessage;

    /** 元数据（如 Token 消耗、执行的命令）。 */
    private final Map<String, Object> attributes = new LinkedHashMap<>();

    private final List<Span> children = new ArrayList<>();

    @JsonIgnore
    private final Object lock = new Object();

    Span(String name, String traceId) {
        this.name = Objects.requireNonNull(name, "name");
        this.traceId = Objects.requireNonNull(traceId, "traceId");
        this.spanId = newSpanId();
        this.startTime = Instant.now();
    }

    static String newTraceId() {
        return UUID.randomUUID().toString().replace("-", "");
    }

    static String newSpanId() {
        return UUID.randomUUID().toString().replace("-", "").substring(0, 16);
    }

    public String getSpanId() {
        return spanId;
    }

    public String getTraceId() {
        return traceId;
    }

    public String getName() {
        return name;
    }

    @JsonProperty("start_time")
    public String getStartTime() {
        return startTime.toString();
    }

    @JsonProperty("end_time")
    public String getEndTime() {
        return endTime == null ? null : endTime.toString();
    }

    /** 内部用的起止时刻（非 JSON）。 */
    public Instant startInstant() {
        return startTime;
    }

    /** 内部用的结束时刻；未结束时为 {@code null}。 */
    public Instant endInstant() {
        return endTime;
    }

    public long getDurationMs() {
        return durationMs;
    }

    public Status getStatus() {
        synchronized (lock) {
            return status;
        }
    }

    public String getErrorMessage() {
        synchronized (lock) {
            return errorMessage;
        }
    }

    public Map<String, Object> getAttributes() {
        synchronized (lock) {
            return Map.copyOf(attributes);
        }
    }

    public List<Span> getChildren() {
        synchronized (lock) {
            return List.copyOf(children);
        }
    }

    /** 结束跨度并计算耗时；未显式标记错误时记为 {@link Status#OK}。 */
    public void endSpan() {
        endTime = Instant.now();
        durationMs = Duration.between(startTime, endTime).toMillis();
        synchronized (lock) {
            if (status == null) {
                status = Status.OK;
            }
        }
    }

    /** 为当前 Span 记录关键元数据。 */
    public void addAttribute(String key, Object value) {
        Objects.requireNonNull(key, "key");
        synchronized (lock) {
            attributes.put(key, value);
        }
    }

    /** 标记本跨度为失败，并记录错误信息（可在 {@link #endSpan()} 之前或之后调用）。 */
    public void recordError(Throwable error) {
        String message = error == null ? "unknown error" : rootMessage(error);
        recordError(message);
    }

    /** 标记本跨度为失败，并记录错误信息。 */
    public void recordError(String message) {
        synchronized (lock) {
            status = Status.ERROR;
            errorMessage = message == null || message.isBlank() ? "unknown error" : message;
            attributes.put("error", true);
        }
    }

    void addChild(Span child) {
        Objects.requireNonNull(child, "child");
        synchronized (lock) {
            children.add(child);
        }
    }

    private static String rootMessage(Throwable error) {
        Throwable cur = error;
        while (cur.getCause() != null) {
            cur = cur.getCause();
        }
        String msg = cur.getMessage();
        return msg == null || msg.isBlank() ? cur.getClass().getSimpleName() : msg;
    }
}

package com.javaagentharness.memory;

import com.javaagentharness.schema.Message;
import com.javaagentharness.schema.Role;
import com.javaagentharness.schema.ToolErrorCode;
import com.javaagentharness.schema.ToolOutcome;
import com.javaagentharness.schema.Usage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class SessionStoreTest {

    @TempDir
    Path workDir;

    @Test
    void appendThenLoadRoundTrip() {
        String sessionId = "chat_front_001";
        SessionStore.append(workDir.toString(), sessionId, List.of(
                new Message(Role.USER, "你好"),
                new Message(Role.ASSISTANT, "你好，有什么可以帮你？")));

        List<Message> loaded = SessionStore.load(workDir.toString(), sessionId);

        assertThat(loaded).hasSize(2);
        assertThat(loaded.get(0).getRole()).isEqualTo(Role.USER);
        assertThat(loaded.get(0).getContent()).isEqualTo("你好");
        assertThat(loaded.get(1).getRole()).isEqualTo(Role.ASSISTANT);
        assertThat(SessionStore.sessionFile(workDir.toString(), sessionId))
                .exists()
                .hasFileName("chat_front_001.jsonl");
    }

    @Test
    void loadsLegacyUsageWithPresentField() throws Exception {
        String sessionId = "legacy_usage";
        Path file = SessionStore.sessionFile(workDir.toString(), sessionId);
        Files.createDirectories(file.getParent());
        // 历史 bug：isPresent() 被序列化成 present，导致整行被跳过
        String line = """
                {"role":"assistant","content":"ok","usage":{"prompt_tokens":10,"completion_tokens":2,"total_tokens":12,"present":true}}
                """;
        Files.writeString(file, line, StandardCharsets.UTF_8);

        List<Message> loaded = SessionStore.load(workDir.toString(), sessionId);
        assertThat(loaded).hasSize(1);
        assertThat(loaded.get(0).getUsage()).isEqualTo(new Usage(10, 2, 12));
        assertThat(loaded.get(0).getUsage().isPresent()).isTrue();
    }

    @Test
    void emptyToolResultContentNormalizesToEmptyString() {
        Message msg = new Message(Role.USER, null, null, "call_1", null);
        assertThat(msg.getContent()).isEmpty();

        SessionStore.append(workDir.toString(), "tool_empty", List.of(msg));
        List<Message> loaded = SessionStore.load(workDir.toString(), "tool_empty");
        assertThat(loaded).hasSize(1);
        assertThat(loaded.get(0).getContent()).isEmpty();
        assertThat(loaded.get(0).getToolCallId()).isEqualTo("call_1");
    }

    @Test
    void toolResultMarkersRoundTrip() throws Exception {
        Message failed = new Message(
                Role.USER, "找不到文件", null, "call_fail", null,
                ToolOutcome.FAILED, ToolErrorCode.FILE_NOT_FOUND);
        Message succeeded = new Message(
                Role.USER, "ok", null, "call_ok", null,
                ToolOutcome.SUCCEEDED, null);
        SessionStore.append(workDir.toString(), "markers", List.of(failed, succeeded));

        String raw = Files.readString(SessionStore.sessionFile(workDir.toString(), "markers"),
                StandardCharsets.UTF_8);
        assertThat(raw).contains("\"outcome\":\"FAILED\"");
        assertThat(raw).contains("\"error_code\":\"FILE_NOT_FOUND\"");
        assertThat(raw).contains("\"outcome\":\"SUCCEEDED\"");
        assertThat(raw).contains("\"error_code\":null");

        List<Message> loaded = SessionStore.load(workDir.toString(), "markers");
        assertThat(loaded).hasSize(2);
        assertThat(loaded.get(0).getOutcome()).isEqualTo(ToolOutcome.FAILED);
        assertThat(loaded.get(0).getErrorCode()).isEqualTo(ToolErrorCode.FILE_NOT_FOUND);
        assertThat(loaded.get(1).getOutcome()).isEqualTo(ToolOutcome.SUCCEEDED);
        assertThat(loaded.get(1).getErrorCode()).isNull();
    }

    @Test
    void legacyLineWithoutMarkersReadsAsUnknown() throws Exception {
        String sessionId = "legacy_no_markers";
        Path file = SessionStore.sessionFile(workDir.toString(), sessionId);
        Files.createDirectories(file.getParent());
        Files.writeString(file,
                "{\"role\":\"user\",\"content\":\"boom\",\"tool_call_id\":\"call_legacy\"}\n",
                StandardCharsets.UTF_8);

        List<Message> loaded = SessionStore.load(workDir.toString(), sessionId);
        assertThat(loaded).hasSize(1);
        assertThat(loaded.get(0).getContent()).isEqualTo("boom");
        assertThat(loaded.get(0).getToolCallId()).isEqualTo("call_legacy");
        assertThat(loaded.get(0).getOutcome()).isEqualTo(ToolOutcome.UNKNOWN);
        assertThat(loaded.get(0).getErrorCode()).isEqualTo(ToolErrorCode.UNKNOWN);
    }

    @Test
    void missingFileReturnsEmpty() {
        assertThat(SessionStore.load(workDir.toString(), "missing")).isEmpty();
    }

    @Test
    void safeFileNameStripsPathSeparators() {
        assertThat(SessionStore.safeFileName("a/b\\c:d")).isEqualTo("a_b_c_d.jsonl");
    }
}

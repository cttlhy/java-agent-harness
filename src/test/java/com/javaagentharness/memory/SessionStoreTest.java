package com.javaagentharness.memory;

import com.javaagentharness.schema.Message;
import com.javaagentharness.schema.Role;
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
    void missingFileReturnsEmpty() {
        assertThat(SessionStore.load(workDir.toString(), "missing")).isEmpty();
    }

    @Test
    void safeFileNameStripsPathSeparators() {
        assertThat(SessionStore.safeFileName("a/b\\c:d")).isEqualTo("a_b_c_d.jsonl");
    }
}

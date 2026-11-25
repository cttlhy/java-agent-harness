package com.javaagentharness;

import com.javaagentharness.memory.SessionStore;
import com.javaagentharness.schema.Message;
import com.javaagentharness.schema.Role;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CliSessionTest {

    @TempDir
    Path workDir;

    @Test
    void defaultSessionIsANewCliId() {
        String id = JavaAgentHarnessApplication.resolveCliSession(workDir.toString(), null, false);
        assertTrue(id.startsWith("cli-"));
        assertTrue(!id.equals("cli_default_session"));
    }

    @Test
    void explicitSessionIsKept() {
        assertEquals("custom",
                JavaAgentHarnessApplication.resolveCliSession(workDir.toString(), "custom", false));
    }

    @Test
    void continueAndExplicitSessionConflict() {
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> JavaAgentHarnessApplication.resolveCliSession(workDir.toString(), "custom", true));
        assertTrue(ex.getMessage().contains("不能同时使用"));
    }

    @Test
    void continueFailsWhenNothingExists() {
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> JavaAgentHarnessApplication.resolveCliSession(workDir.toString(), null, true));
        assertTrue(ex.getMessage().contains("没有可恢复"));
    }

    @Test
    void continuePicksTheNewestCliSession() throws Exception {
        SessionStore.append(workDir.toString(), "cli-old", List.of(new Message(Role.USER, "old")));
        SessionStore.append(workDir.toString(), "cli-new", List.of(new Message(Role.USER, "new")));
        SessionStore.append(workDir.toString(), "feishu-chat", List.of(new Message(Role.USER, "group")));
        Files.setLastModifiedTime(
                SessionStore.sessionFile(workDir.toString(), "cli-old"),
                FileTime.from(Instant.parse("2026-01-01T00:00:00Z")));
        Files.setLastModifiedTime(
                SessionStore.sessionFile(workDir.toString(), "cli-new"),
                FileTime.from(Instant.parse("2026-06-01T00:00:00Z")));
        Files.setLastModifiedTime(
                SessionStore.sessionFile(workDir.toString(), "feishu-chat"),
                FileTime.from(Instant.parse("2026-12-01T00:00:00Z")));

        assertEquals("cli-new",
                JavaAgentHarnessApplication.resolveCliSession(workDir.toString(), null, true));
    }
}

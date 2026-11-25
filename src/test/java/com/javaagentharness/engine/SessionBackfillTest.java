package com.javaagentharness.engine;

import com.javaagentharness.memory.SessionStore;
import com.javaagentharness.schema.Message;
import com.javaagentharness.schema.Role;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

class SessionBackfillTest {

    @TempDir
    Path workDir;

    @Test
    void workingMemoryBackfillsEarlyAnchorAfterMemoryTrim() {
        Session session = new Session("backfill-test", workDir.toString(), null, true);
        session.append(new Message(Role.USER, "ANCHOR-SECRET-12345"));
        for (int i = 0; i < Session.MEMORY_SOFT_LIMIT + 5; i++) {
            session.append(new Message(Role.USER, "noise-" + i));
            session.append(new Message(Role.ASSISTANT, "ack-" + i));
        }

        assertThat(session.memorySize()).isLessThanOrEqualTo(Session.MEMORY_SOFT_LIMIT);

        var selected = session.getWorkingMemory(120, 8);
        assertThat(selected.get(0).getContent())
                .contains("会话早期上下文")
                .contains("ANCHOR-SECRET-12345");
    }

    @Test
    void snapshotHistoryIncludesDiskWhenTrimmed() {
        Session session = new Session("snap-test", workDir.toString(), null, true);
        session.append(new Message(Role.USER, "first-on-disk"));
        for (int i = 0; i < Session.MEMORY_SOFT_LIMIT + 3; i++) {
            session.append(new Message(Role.ASSISTANT, "tail-" + i));
        }

        var snapshot = session.snapshotHistory();
        assertThat(snapshot.get(0).getContent()).isEqualTo("first-on-disk");
        assertThat(snapshot.size()).isGreaterThan(session.memorySize());
    }

    @Test
    void snapshotKeepsEarlyMessagesAfterSessionFileIsRemoved() throws Exception {
        Session session = new Session("cache-test", workDir.toString(), null, true);
        session.append(new Message(Role.USER, "first-on-disk"));
        for (int i = 0; i < Session.MEMORY_SOFT_LIMIT + 3; i++) {
            session.append(new Message(Role.ASSISTANT, "tail-" + i));
        }
        Files.deleteIfExists(SessionStore.sessionFile(workDir.toString(), "cache-test"));

        var snapshot = session.snapshotHistory();
        assertThat(snapshot.get(0).getContent()).isEqualTo("first-on-disk");
        assertThat(snapshot.size()).isGreaterThan(session.memorySize());
    }
}

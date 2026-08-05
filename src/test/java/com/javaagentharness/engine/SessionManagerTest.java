package com.javaagentharness.engine;

import com.javaagentharness.schema.Message;
import com.javaagentharness.schema.Role;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SessionManagerTest {

    @TempDir
    Path root;

    @Test
    void rejectsSameSessionBoundToDifferentWorkDir() {
        Path front = root.resolve("front");
        Path back = root.resolve("back");
        SessionManager manager = new SessionManager(16, Duration.ofHours(1), true);

        manager.getOrCreate("chat_1", front.toString());

        assertThatThrownBy(() -> manager.getOrCreate("chat_1", back.toString()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("已绑定工作区");
    }

    @Test
    void reloadsHistoryFromDiskAfterEviction() {
        Path work = root.resolve("proj");
        SessionManager manager = new SessionManager(16, Duration.ofHours(1), true);

        Session first = manager.getOrCreate("chat_persist", work.toString());
        first.append(new Message(Role.USER, "持久化这句话"));
        first.append(new Message(Role.ASSISTANT, "收到"));
        assertThat(first.memorySize()).isEqualTo(2);

        manager.evict("chat_persist");
        assertThat(manager.size()).isZero();

        Session reloaded = manager.getOrCreate("chat_persist", work.toString());
        ListContents contents = new ListContents(reloaded.getWorkingMemory(10_000, 100));
        assertThat(contents.texts()).contains("持久化这句话", "收到");
    }

    @Test
    void evictsIdleSessionsByTtl() throws InterruptedException {
        Path work = root.resolve("ttl");
        SessionManager manager = new SessionManager(16, Duration.ofMillis(30), false);

        manager.getOrCreate("old", work.toString());
        Thread.sleep(50);
        Session kept = manager.getOrCreate("new", work.toString());

        assertThat(manager.size()).isEqualTo(1);
        assertThat(kept.getId()).isEqualTo("new");
    }

    @Test
    void evictsOldestWhenOverCapacity() {
        Path work = root.resolve("cap");
        SessionManager manager = new SessionManager(2, Duration.ofHours(1), false);

        Session s1 = manager.getOrCreate("s1", work.toString());
        s1.append(new Message(Role.USER, "from-s1"));
        Session s2 = manager.getOrCreate("s2", work.toString());
        s2.append(new Message(Role.USER, "from-s2"));
        Session s3 = manager.getOrCreate("s3", work.toString());
        s3.append(new Message(Role.USER, "from-s3"));

        assertThat(manager.size()).isEqualTo(2);
        assertThat(manager.contains("s1")).isFalse();
        assertThat(manager.contains("s2")).isTrue();
        assertThat(manager.contains("s3")).isTrue();
        assertThat(s2.memorySize()).isEqualTo(1);
        assertThat(s3.memorySize()).isEqualTo(1);
    }

    /** 便于断言 working memory 文本。 */
    private record ListContents(java.util.List<Message> messages) {
        java.util.List<String> texts() {
            return messages.stream().map(Message::getContent).toList();
        }
    }
}

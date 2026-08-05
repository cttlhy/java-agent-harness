package com.javaagentharness.collab;

import com.javaagentharness.context.BackgroundRequestContext;
import com.javaagentharness.tools.PostBoardTool;
import com.javaagentharness.tools.ReadBoardTool;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class BlackboardTest {

    @BeforeEach
    void clear() {
        BlackboardStore.clearAll();
    }

    @Test
    void postAndReadRoundTrip() {
        Blackboard board = new Blackboard();
        board.post("findings", "a", "密码在 config.txt");
        board.post("findings", "b", "确认路径 legacy/v1/auth");

        assertThat(board.read("findings")).hasSize(2);
        assertThat(board.read("findings", 1)).hasSize(1);
        assertThat(board.read("findings", 1).get(0).content()).contains("确认路径");
        assertThat(board.topics()).containsExactly("findings");
    }

    @Test
    void storeIsPerWorkDir(@TempDir Path temp) {
        Path dirA = temp.resolve("ws-a");
        Path dirB = temp.resolve("ws-b");
        Blackboard a = BlackboardStore.forWorkDir(dirA.toString());
        Blackboard b = BlackboardStore.forWorkDir(dirB.toString());
        a.post("x", "main", "only-a");
        assertThat(b.read("x")).isEmpty();
        assertThat(BlackboardStore.forWorkDir(dirA.toString()).read("x")).hasSize(1);
    }

    @Test
    void toolsWork() throws Exception {
        Blackboard board = new Blackboard();
        PostBoardTool post = new PostBoardTool(board);
        ReadBoardTool read = new ReadBoardTool(board);

        String posted = post.execute(
                BackgroundRequestContext.INSTANCE,
                JsonNodeFactory.instance.objectNode()
                        .put("topic", "password")
                        .put("content", "found: 42"));
        assertThat(posted).contains("topic=password");

        String listed = read.execute(
                BackgroundRequestContext.INSTANCE,
                JsonNodeFactory.instance.objectNode());
        assertThat(listed).contains("password");

        String entries = read.execute(
                BackgroundRequestContext.INSTANCE,
                JsonNodeFactory.instance.objectNode().put("topic", "password"));
        assertThat(entries).contains("found: 42");
    }

    @Test
    void rejectsBlankContent() {
        Blackboard board = new Blackboard();
        assertThatThrownBy(() -> board.post("t", "a", "  "))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void concurrentPostsKeepExactBoundWithoutLosingExtraEntries() throws Exception {
        Blackboard board = new Blackboard();
        int threadCount = 12;
        int postsPerThread = 80;
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(threadCount);
        List<Future<?>> futures = new ArrayList<>();
        try {
            for (int thread = 0; thread < threadCount; thread++) {
                int author = thread;
                futures.add(pool.submit(() -> {
                    start.await();
                    for (int i = 0; i < postsPerThread; i++) {
                        board.post("stress", "agent-" + author, author + "-" + i);
                    }
                    return null;
                }));
            }
            start.countDown();
            for (Future<?> future : futures) {
                future.get();
            }
        } finally {
            pool.shutdownNow();
        }

        assertThat(board.read("stress"))
                .hasSize(Blackboard.MAX_ENTRIES_PER_TOPIC)
                .doesNotHaveDuplicates();
    }
}

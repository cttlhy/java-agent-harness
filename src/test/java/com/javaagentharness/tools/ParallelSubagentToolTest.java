package com.javaagentharness.tools;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.javaagentharness.context.BackgroundRequestContext;
import com.javaagentharness.context.CancellableRequestContext;
import com.javaagentharness.context.ChildRequestContext;
import com.javaagentharness.context.RequestContext;
import com.javaagentharness.schema.SubagentReport;
import com.javaagentharness.schema.Usage;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ParallelSubagentToolTest {

    @Test
    void fanOutRunsTasksInParallelAndAggregates() throws Exception {
        AtomicInteger concurrent = new AtomicInteger();
        AtomicInteger maxConcurrent = new AtomicInteger();
        CountDownLatch entered = new CountDownLatch(2);

        AgentRunner runner = (ctx, prompt, registry, reporter) -> {
            int now = concurrent.incrementAndGet();
            maxConcurrent.accumulateAndGet(now, Math::max);
            entered.countDown();
            entered.await(2, TimeUnit.SECONDS);
            Thread.sleep(50);
            concurrent.decrementAndGet();
            return SubagentReport.success(
                    "done:" + prompt,
                    List.of(prompt.contains("A") ? "shared.txt" : "shared.txt"),
                    new Usage(5, 1, 6));
        };

        ParallelSubagentTool tool = new ParallelSubagentTool(
                runner, DefaultRegistry.newRegistry(), null);

        String out = tool.execute(
                BackgroundRequestContext.INSTANCE,
                JsonNodeFactory.instance.objectNode()
                        .set("task_prompts", JsonNodeFactory.instance.arrayNode()
                                .add("任务A")
                                .add("任务B")));

        assertThat(maxConcurrent.get()).isGreaterThanOrEqualTo(2);
        assertThat(out).contains("共 2 路");
        assertThat(out).contains("成功 2/2");
        assertThat(out).contains("合计 Token");
        assertThat(out).contains("文件触及重叠");
        assertThat(out).contains("shared.txt");
    }

    @Test
    void rejectsWhenDepthAtLimit() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        AgentRunner runner = (ctx, prompt, registry, reporter) -> {
            calls.incrementAndGet();
            return SubagentReport.success("x", List.of(), Usage.EMPTY);
        };
        ParallelSubagentTool tool = new ParallelSubagentTool(
                runner, DefaultRegistry.newRegistry(), null);

        RequestContext deep = BackgroundRequestContext.INSTANCE.withSpawnDepth(SubagentTool.MAX_SPAWN_DEPTH);
        String out = tool.execute(
                deep,
                JsonNodeFactory.instance.objectNode()
                        .set("task_prompts", JsonNodeFactory.instance.arrayNode().add("x")));

        assertThat(out).contains("并行委派被拒绝");
        assertThat(calls.get()).isZero();
    }

    @Test
    void parentCancelAbortsChildren() throws Exception {
        CancellableRequestContext parent = new CancellableRequestContext();
        CountDownLatch started = new CountDownLatch(1);
        CopyOnWriteArrayList<RequestContext> seen = new CopyOnWriteArrayList<>();

        AgentRunner runner = (ctx, prompt, registry, reporter) -> {
            seen.add(ctx);
            started.countDown();
            // 等待被取消
            for (int i = 0; i < 50 && !ctx.isCancelled(); i++) {
                Thread.sleep(40);
            }
            if (ctx.isCancelled()) {
                return SubagentReport.failure("子智能体任务已被取消", List.of(), Usage.EMPTY);
            }
            return SubagentReport.success("too-late", List.of(), Usage.EMPTY);
        };

        ParallelSubagentTool tool = new ParallelSubagentTool(
                runner, DefaultRegistry.newRegistry(), null);

        Thread canceler = new Thread(() -> {
            try {
                started.await(2, TimeUnit.SECONDS);
                Thread.sleep(30);
                parent.cancel();
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        });
        canceler.start();

        String out = tool.execute(
                parent,
                JsonNodeFactory.instance.objectNode()
                        .set("task_prompts", JsonNodeFactory.instance.arrayNode().add("慢任务")));

        canceler.join(2000);
        assertThat(seen).isNotEmpty();
        assertThat(seen.get(0)).isInstanceOf(ChildRequestContext.class);
        assertThat(out).containsAnyOf("取消", "失败", "成功: false");
    }

    @Test
    void rejectsTooManyTasks() {
        ParallelSubagentTool tool = new ParallelSubagentTool(
                (c, p, r, rep) -> SubagentReport.success("x", List.of(), Usage.EMPTY),
                DefaultRegistry.newRegistry(),
                null);
        var arr = JsonNodeFactory.instance.arrayNode();
        for (int i = 0; i < ParallelSubagentTool.MAX_TASKS + 1; i++) {
            arr.add("t" + i);
        }
        assertThatThrownBy(() -> tool.execute(
                BackgroundRequestContext.INSTANCE,
                JsonNodeFactory.instance.objectNode().set("task_prompts", arr)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("最多");
    }
}

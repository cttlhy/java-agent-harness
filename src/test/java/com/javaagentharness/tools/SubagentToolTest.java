package com.javaagentharness.tools;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.javaagentharness.context.BackgroundRequestContext;
import com.javaagentharness.context.RequestContext;
import com.javaagentharness.schema.SubagentReport;
import com.javaagentharness.schema.Usage;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

class SubagentToolTest {

    @Test
    void rejectsWhenSpawnDepthAtLimit() throws Exception {
        AtomicReference<RequestContext> seen = new AtomicReference<>();
        AgentRunner runner = (ctx, prompt, registry, reporter) -> {
            seen.set(ctx);
            return SubagentReport.success("should-not-run", List.of(), Usage.EMPTY);
        };
        SubagentTool tool = new SubagentTool(runner, DefaultRegistry.newRegistry(), null);

        RequestContext deep = BackgroundRequestContext.INSTANCE.withSpawnDepth(SubagentTool.MAX_SPAWN_DEPTH);
        String out = tool.execute(
                deep,
                JsonNodeFactory.instance.objectNode().put("task_prompt", "找密码"));

        assertThat(out).contains("派生子智能体被拒绝");
        assertThat(out).contains("成功: false");
        assertThat(seen.get()).isNull();
    }

    @Test
    void spawnsWithIncrementedDepthAndFormatsReport() throws Exception {
        AtomicReference<RequestContext> seen = new AtomicReference<>();
        AgentRunner runner = (ctx, prompt, registry, reporter) -> {
            seen.set(ctx);
            return SubagentReport.success(
                    "核心密码是 x",
                    List.of("legacy/v1/auth/config.txt"),
                    new Usage(10, 5, 15));
        };
        SubagentTool tool = new SubagentTool(runner, DefaultRegistry.newRegistry(), null);

        String out = tool.execute(
                BackgroundRequestContext.INSTANCE,
                JsonNodeFactory.instance.objectNode().put("task_prompt", "找密码"));

        assertThat(seen.get()).isNotNull();
        assertThat(seen.get().spawnDepth()).isEqualTo(1);
        assertThat(out).contains("成功: true");
        assertThat(out).contains("legacy/v1/auth/config.txt");
        assertThat(out).contains("prompt=10");
        assertThat(out).contains("核心密码是 x");
    }
}

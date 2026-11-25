package com.javaagentharness.memory;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.javaagentharness.schema.Message;
import com.javaagentharness.schema.Role;
import com.javaagentharness.schema.ToolDefinition;
import com.javaagentharness.schema.Usage;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class TokenMeterTest {

    @Test
    void observeCalibratesScaleFactorTowardActualUsage() {
        TokenMeter meter = new TokenMeter(ModelProfile.zhipuGlm("glm-test"));
        List<Message> msgs = List.of(
                new Message(Role.SYSTEM, "sys"),
                new Message(Role.USER, "hello world ".repeat(50)));

        int estimated = meter.estimatePromptTokens(msgs, List.of());
        assertThat(estimated).isPositive();

        // 假装 API 真实消耗是估算的 1.5 倍
        meter.observe(estimated, new Usage((int) Math.round(estimated * 1.5), 10, estimated + 10));

        assertThat(meter.scaleFactor()).isGreaterThan(1.0);
        assertThat(meter.lastPromptTokens()).isEqualTo((int) Math.round(estimated * 1.5));
        assertThat(meter.lastUtilization()).isPositive();

        int nextEstimate = meter.estimatePromptTokens(msgs, List.of());
        assertThat(nextEstimate).isGreaterThan(estimated);
    }

    @Test
    void breakdownSplitsMessageAndToolTokens() {
        TokenMeter meter = new TokenMeter(ModelProfile.defaults());
        List<Message> msgs = List.of(new Message(Role.USER, "hi"));
        ToolDefinition tool = new ToolDefinition(
                "bash",
                "x".repeat(3500),
                JsonNodeFactory.instance.objectNode().put("type", "object"));

        TokenMeter.PromptBreakdown split = meter.breakdown(msgs, List.of(tool));

        assertThat(split.totalTokens()).isEqualTo(meter.estimatePromptTokens(msgs, List.of(tool)));
        assertThat(split.toolTokens()).isGreaterThan(split.messageTokens());
        assertThat(split.toolShare()).isGreaterThan(0.5);
        assertThat(meter.breakdown(msgs, List.of()).toolShare()).isZero();
    }

    @Test
    void ignoreEmptyUsage() {
        TokenMeter meter = new TokenMeter(ModelProfile.defaults());
        double before = meter.scaleFactor();
        meter.observe(100, Usage.EMPTY);
        assertThat(meter.scaleFactor()).isEqualTo(before);
        assertThat(meter.lastPromptTokens()).isZero();
    }
}

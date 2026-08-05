package com.javaagentharness.memory;

import com.javaagentharness.schema.Message;
import com.javaagentharness.schema.Role;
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
    void ignoreEmptyUsage() {
        TokenMeter meter = new TokenMeter(ModelProfile.defaults());
        double before = meter.scaleFactor();
        meter.observe(100, Usage.EMPTY);
        assertThat(meter.scaleFactor()).isEqualTo(before);
        assertThat(meter.lastPromptTokens()).isZero();
    }
}

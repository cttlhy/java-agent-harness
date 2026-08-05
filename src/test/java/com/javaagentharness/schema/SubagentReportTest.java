package com.javaagentharness.schema;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class SubagentReportTest {

    @Test
    void usagePlusAggregates() {
        Usage a = new Usage(100, 20, 120);
        Usage b = new Usage(50, 10, 60);
        assertThat(a.plus(b)).isEqualTo(new Usage(150, 30, 180));
        assertThat(Usage.EMPTY.plus(a)).isEqualTo(a);
        assertThat(a.plus(Usage.EMPTY)).isEqualTo(a);
        assertThat(a.plus(null)).isEqualTo(a);
    }

    @Test
    void formatForParentIncludesMeta() {
        SubagentReport report = new SubagentReport(
                "密码是 secret",
                Map.of("password", "secret"),
                List.of("legacy/v1/auth/config.txt"),
                new Usage(200, 40, 240),
                true);
        String text = report.formatForParent();
        assertThat(text).contains("成功: true");
        assertThat(text).contains("legacy/v1/auth/config.txt");
        assertThat(text).contains("prompt=200");
        assertThat(text).contains("密码是 secret");
        assertThat(text).contains("结构化产出:");
    }

    @Test
    void failureFactory() {
        SubagentReport fail = SubagentReport.failure("超时", List.of("a.txt"), new Usage(1, 2, 3));
        assertThat(fail.success()).isFalse();
        assertThat(fail.summary()).isEqualTo("超时");
        assertThat(fail.filesTouched()).containsExactly("a.txt");
    }
}

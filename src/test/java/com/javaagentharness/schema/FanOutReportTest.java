package com.javaagentharness.schema;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class FanOutReportTest {

    @Test
    void aggregatesUsageAndDetectsFileConflicts() {
        FanOutReport report = FanOutReport.of(List.of(
                new FanOutReport.NamedReport(1, "找密码",
                        SubagentReport.success("ok1", List.of("a.txt", "b.txt"), new Usage(10, 1, 11))),
                new FanOutReport.NamedReport(2, "找配置",
                        SubagentReport.success("ok2", List.of("b.txt", "c.txt"), new Usage(20, 2, 22))),
                new FanOutReport.NamedReport(3, "失败任务",
                        SubagentReport.failure("boom", List.of(), Usage.EMPTY))));

        assertThat(report.successCount()).isEqualTo(2);
        assertThat(report.totalUsage()).isEqualTo(new Usage(30, 3, 33));
        assertThat(report.fileConflicts()).containsOnlyKeys("b.txt");
        assertThat(report.fileConflicts().get("b.txt")).containsExactly(1, 2);

        String text = report.formatForParent();
        assertThat(text).contains("共 3 路");
        assertThat(text).contains("文件触及重叠");
        assertThat(text).contains("任务 #1");
        assertThat(text).contains("ok1");
    }
}

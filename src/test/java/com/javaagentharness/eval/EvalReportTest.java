package com.javaagentharness.eval;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class EvalReportTest {

    @TempDir
    Path temp;

    @Test
    void compareBaselineFailsWhenPassRateDrops() throws Exception {
        Path baseline = temp.resolve("baseline.json");
        Files.writeString(baseline, """
                {
                  "passRate": 100.0,
                  "avgTurns": 3.0,
                  "avgCost": 0.01
                }
                """);

        EvalReport.SuiteSummary current = new EvalReport.SuiteSummary(
                "m", Instant.now(), 2, 1, 50.0, 0.02, 6, 0, 3.0, 0.01,
                List.of(
                        TestResult.pass("a", 0.01, 1, 3, 0),
                        TestResult.fail("b", 0.01, 1, "x", 3, 0)));

        EvalReport.CompareResult result = EvalReport.compareBaseline(
                current, baseline, 5.0, 0.25, 0.50);
        assertFalse(result.ok());
        assertTrue(result.failures().stream().anyMatch(f -> f.contains("passRate")));
    }

    @Test
    void compareBaselineFailsWhenAvgTurnsInflates() throws Exception {
        Path baseline = temp.resolve("baseline.json");
        Files.writeString(baseline, """
                {
                  "passRate": 100.0,
                  "avgTurns": 2.0,
                  "avgCost": 0.01
                }
                """);

        EvalReport.SuiteSummary current = new EvalReport.SuiteSummary(
                "m", Instant.now(), 1, 1, 100.0, 0.01, 10, 0, 10.0, 0.01,
                List.of(TestResult.pass("a", 0.01, 1, 10, 0)));

        EvalReport.CompareResult result = EvalReport.compareBaseline(
                current, baseline, 5.0, 0.25, 0.50);
        assertFalse(result.ok());
        assertTrue(result.failures().stream().anyMatch(f -> f.contains("avgTurns")));
    }

    @Test
    void loadsYamlCase() throws Exception {
        Path file = temp.resolve("case.yaml");
        Files.writeString(file, """
                id: t1
                name: demo
                setupScript: "echo hi"
                taskPrompt: "do it"
                validateScript: "true"
                maxTurns: 4
                """);
        TestCase tc = CaseLoader.loadFile(file);
        assertEquals("t1", tc.id());
        assertEquals("demo", tc.name());
        assertEquals(4, tc.maxTurns());
        assertTrue(tc.taskPrompt().contains("do it"));
    }
}

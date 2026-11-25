package com.javaagentharness.memory;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SessionSummaryStoreTest {

    @TempDir
    Path workDir;

    @Test
    void latestReturnsOnlyTheLastBlock() {
        SessionSummaryStore.append(workDir.toString(), "sess", "第一段结论 ALPHA");
        SessionSummaryStore.append(workDir.toString(), "sess", "第二段结论 BETA");

        String latest = SessionSummaryStore.latest(workDir.toString(), "sess");
        assertTrue(latest.contains("BETA"));
        assertFalse(latest.contains("ALPHA"));
        assertTrue(latest.startsWith("## "));
    }

    @Test
    void latestIsNullWhenMissing() {
        assertNull(SessionSummaryStore.latest(workDir.toString(), "missing"));
    }

    @Test
    void sessionIdIsSanitizedInThePath() {
        String path = SessionSummaryStore.summaryFile(workDir.toString(), "a:b").toString();
        assertTrue(path.contains("a_b"));
        assertFalse(path.contains("a:b"));
    }
}

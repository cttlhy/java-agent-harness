package com.javaagentharness.tools;

import com.javaagentharness.context.ToolException;
import com.javaagentharness.schema.ToolErrorCode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class FileFreshnessTrackerTest {

    @TempDir
    Path workDir;

    @AfterEach
    void tearDown() {
        FileFreshnessTracker.clearForWorkDir(workDir.toString());
    }

    @Test
    void requireFreshRejectsWhenNeverRead() {
        Path file = workDir.resolve("a.txt");
        FileFreshnessTracker tracker = FileFreshnessTracker.forWorkDir(workDir.toString());

        assertThatThrownBy(() -> tracker.requireFresh(file, "a.txt"))
                .isInstanceOf(ToolException.class)
                .satisfies(ex -> assertThat(((ToolException) ex).getCode())
                        .isEqualTo(ToolErrorCode.EDIT_FILE_NOT_READ));
    }

    @Test
    void requireFreshAcceptsAfterRead() throws Exception {
        Path file = workDir.resolve("a.txt");
        Files.writeString(file, "hello", StandardCharsets.UTF_8);
        FileFreshnessTracker tracker = FileFreshnessTracker.forWorkDir(workDir.toString());
        tracker.record(file, Files.readAllBytes(file));

        tracker.requireFresh(file, "a.txt");
    }

    @Test
    void requireFreshRejectsWhenContentChanged() throws Exception {
        Path file = workDir.resolve("a.txt");
        Files.writeString(file, "v1", StandardCharsets.UTF_8);
        FileFreshnessTracker tracker = FileFreshnessTracker.forWorkDir(workDir.toString());
        tracker.record(file, Files.readAllBytes(file));

        Files.writeString(file, "v2", StandardCharsets.UTF_8);

        assertThatThrownBy(() -> tracker.requireFresh(file, "a.txt"))
                .isInstanceOf(ToolException.class)
                .satisfies(ex -> assertThat(((ToolException) ex).getCode())
                        .isEqualTo(ToolErrorCode.EDIT_FILE_STALE));
    }

    @Test
    void invalidateForcesReRead() throws Exception {
        Path file = workDir.resolve("a.txt");
        Files.writeString(file, "hello", StandardCharsets.UTF_8);
        FileFreshnessTracker tracker = FileFreshnessTracker.forWorkDir(workDir.toString());
        tracker.record(file, Files.readAllBytes(file));
        tracker.invalidate(file);

        assertThatThrownBy(() -> tracker.requireFresh(file, "a.txt"))
                .isInstanceOf(ToolException.class)
                .satisfies(ex -> assertThat(((ToolException) ex).getCode())
                        .isEqualTo(ToolErrorCode.EDIT_FILE_NOT_READ));
    }
}

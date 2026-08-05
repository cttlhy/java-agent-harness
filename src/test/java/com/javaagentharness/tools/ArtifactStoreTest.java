package com.javaagentharness.tools;

import com.javaagentharness.context.BackgroundRequestContext;
import com.javaagentharness.context.RequestContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;

class ArtifactStoreTest {

    @TempDir
    Path workDir;

    @Test
    void shortContentPassesThroughUnchanged() {
        String content = "hello world";
        String out = ArtifactStore.spillIfNeeded(
                workDir.toString(),
                BackgroundRequestContext.INSTANCE,
                "tc-1",
                content);

        assertThat(out).isEqualTo(content);
        assertThat(Files.exists(ArtifactStore.artifactPath(workDir.toString(), "default", "tc-1")))
                .isFalse();
    }

    @Test
    void oversizedContentCreatesArtifactAndReturnsUsablePath() throws Exception {
        String payload = "A".repeat(ArtifactStore.SPILL_THRESHOLD_BYTES + 500);
        String sessionId = "test-session";
        String toolCallId = "call-oversized";

        RequestContext ctx = new RequestContext() {
            @Override
            public boolean isCancelled() {
                return false;
            }

            @Override
            public String sessionId() {
                return sessionId;
            }
        };
        String out = ArtifactStore.spillIfNeeded(workDir.toString(), ctx, toolCallId, payload);

        Path artifact = ArtifactStore.artifactPath(workDir.toString(), sessionId, toolCallId);
        assertThat(Files.isRegularFile(artifact)).isTrue();
        assertThat(Files.readString(artifact, StandardCharsets.UTF_8)).isEqualTo(payload);

        assertThat(out).startsWith(ArtifactStore.headBytes(payload, ArtifactStore.HEAD_BYTES));
        assertThat(out).contains(ArtifactStore.tailBytes(payload, ArtifactStore.TAIL_BYTES));
        assertThat(out).contains("共 " + payload.getBytes(StandardCharsets.UTF_8).length + " 字节");
        assertThat(out).contains("bash grep/sed");
        assertThat(out).contains("完整 artifact 路径:");
        assertThat(out).contains(artifact.toAbsolutePath().normalize().toString());
    }

    @Test
    void byteArraySpillMatchesStringSpill() {
        byte[] payload = ("line\n".repeat(3000)).getBytes(StandardCharsets.UTF_8);
        assertThat(payload.length).isGreaterThan(ArtifactStore.SPILL_THRESHOLD_BYTES);

        String fromBytes = ArtifactStore.spillIfNeeded(
                workDir.toString(),
                BackgroundRequestContext.INSTANCE,
                "bytes-call",
                payload);

        assertThat(fromBytes).contains("完整 artifact 路径:");
    }

    @Test
    void cleanupOlderThanRemovesStaleArtifacts() throws Exception {
        Path stale = ArtifactStore.artifactPath(workDir.toString(), "default", "stale");
        Files.createDirectories(stale.getParent());
        Files.writeString(stale, "old");

        Path fresh = ArtifactStore.artifactPath(workDir.toString(), "default", "fresh");
        Files.writeString(fresh, "new");

        Instant oldTime = Instant.now().minus(Duration.ofDays(2));
        Files.setLastModifiedTime(stale, java.nio.file.attribute.FileTime.from(oldTime));

        int removed = ArtifactStore.cleanupOlderThan(workDir.toString(), Duration.ofDays(1));

        assertThat(removed).isEqualTo(1);
        assertThat(Files.exists(stale)).isFalse();
        assertThat(Files.exists(fresh)).isTrue();
    }

    @Test
    void sessionIdDefaultsWhenContextNull() throws Exception {
        String payload = "x".repeat(ArtifactStore.SPILL_THRESHOLD_BYTES + 100);
        ArtifactStore.spillIfNeeded(workDir.toString(), null, "null-ctx", payload);

        Path artifact = ArtifactStore.artifactPath(workDir.toString(), "default", "null-ctx");
        assertThat(Files.isRegularFile(artifact)).isTrue();
    }
}

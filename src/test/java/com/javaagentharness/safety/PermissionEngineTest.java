package com.javaagentharness.safety;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.javaagentharness.context.BackgroundRequestContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PermissionEngineTest {

    private static final String POLICY = """
            approval_timeout_minutes: 1
            always_require_approval:
              - write_file
            dangerous_patterns:
              bash:
                - "sudo\\\\s+"
            deny_patterns:
              bash:
                - "rm\\\\s+-rf\\\\s+/"
            """;

    @Test
    void denyPatternsHardBlockRegardlessOfMode(@TempDir Path dir) throws Exception {
        SafetyPolicy policy = loadPolicy(dir);
        PermissionEngine engine = new PermissionEngine(policy, PermissionMode.ASK);

        var args = JsonNodeFactory.instance.objectNode().put("command", "rm -rf /");
        assertEquals(PermissionVerdict.DENY,
                engine.evaluate("bash", args, BackgroundRequestContext.INSTANCE));

        PermissionEngine autoEngine = new PermissionEngine(policy, PermissionMode.AUTO);
        assertEquals(PermissionVerdict.DENY,
                autoEngine.evaluate("bash", args, BackgroundRequestContext.INSTANCE));
    }

    @Test
    void askPatternsNeedApprovalInAskMode(@TempDir Path dir) throws Exception {
        SafetyPolicy policy = loadPolicy(dir);
        PermissionEngine engine = new PermissionEngine(policy, PermissionMode.ASK);

        var args = JsonNodeFactory.instance.objectNode().put("command", "sudo apt update");
        assertEquals(PermissionVerdict.ASK,
                engine.evaluate("bash", args, BackgroundRequestContext.INSTANCE));
    }

    @Test
    void askPatternsAutoAllowInAutoMode(@TempDir Path dir) throws Exception {
        SafetyPolicy policy = loadPolicy(dir);
        PermissionEngine engine = new PermissionEngine(policy, PermissionMode.AUTO);

        var args = JsonNodeFactory.instance.objectNode().put("command", "sudo apt update");
        assertEquals(PermissionVerdict.ALLOW,
                engine.evaluate("bash", args, BackgroundRequestContext.INSTANCE));
    }

    @Test
    void askPatternsBecomeDenyInDenyMode(@TempDir Path dir) throws Exception {
        SafetyPolicy policy = loadPolicy(dir);
        PermissionEngine engine = new PermissionEngine(policy, PermissionMode.DENY);

        var args = JsonNodeFactory.instance.objectNode().put("command", "sudo apt update");
        assertEquals(PermissionVerdict.DENY,
                engine.evaluate("bash", args, BackgroundRequestContext.INSTANCE));
    }

    @Test
    void alwaysRequireApproval(@TempDir Path dir) throws Exception {
        SafetyPolicy policy = loadPolicy(dir);
        PermissionEngine engine = new PermissionEngine(policy, PermissionMode.ASK);

        var args = JsonNodeFactory.instance.objectNode().put("path", "a.txt");
        assertEquals(PermissionVerdict.ASK,
                engine.evaluate("write_file", args, BackgroundRequestContext.INSTANCE));
    }

    @Test
    void allowOtherwise(@TempDir Path dir) throws Exception {
        SafetyPolicy policy = loadPolicy(dir);
        PermissionEngine engine = new PermissionEngine(policy, PermissionMode.ASK);

        var args = JsonNodeFactory.instance.objectNode().put("command", "echo hi");
        assertEquals(PermissionVerdict.ALLOW,
                engine.evaluate("bash", args, BackgroundRequestContext.INSTANCE));
    }

    @Test
    void normalizedArgsIgnoreJsonFieldOrder(@TempDir Path dir) throws Exception {
        SafetyPolicy policy = loadPolicy(dir);

        var forward = JsonNodeFactory.instance.objectNode()
                .put("command", "sudo ls")
                .put("cwd", "/tmp");
        var reversed = JsonNodeFactory.instance.objectNode()
                .put("cwd", "/tmp")
                .put("command", "sudo ls");

        assertTrue(policy.requiresApproval("bash", forward));
        assertTrue(policy.requiresApproval("bash", reversed));
        assertEquals(
                PermissionEngine.formatArgs(forward),
                PermissionEngine.formatArgs(reversed));
    }

    @Test
    void samePolicyYieldsConsistentVerdictAcrossModesExceptAskHandling(@TempDir Path dir) throws Exception {
        SafetyPolicy policy = loadPolicy(dir);
        var args = JsonNodeFactory.instance.objectNode().put("command", "sudo reboot");

        PermissionEngine askEngine = new PermissionEngine(policy, PermissionMode.ASK);
        PermissionEngine autoEngine = new PermissionEngine(policy, PermissionMode.AUTO);
        PermissionEngine denyEngine = new PermissionEngine(policy, PermissionMode.DENY);

        assertEquals(PermissionVerdict.ASK, askEngine.evaluate("bash", args, BackgroundRequestContext.INSTANCE));
        assertEquals(PermissionVerdict.ALLOW, autoEngine.evaluate("bash", args, BackgroundRequestContext.INSTANCE));
        assertEquals(PermissionVerdict.DENY, denyEngine.evaluate("bash", args, BackgroundRequestContext.INSTANCE));

        assertFalse(policy.isDenied("bash", args));
        assertTrue(policy.requiresApproval("bash", args));
    }

    @Test
    void mapOverloadMatchesJsonNode(@TempDir Path dir) throws Exception {
        SafetyPolicy policy = loadPolicy(dir);
        PermissionEngine engine = new PermissionEngine(policy, PermissionMode.ASK);

        Map<String, Object> mapArgs = Map.of("command", "rm -rf /");
        var jsonArgs = JsonNodeFactory.instance.objectNode().put("command", "rm -rf /");

        assertEquals(
                engine.evaluate("bash", mapArgs, BackgroundRequestContext.INSTANCE),
                engine.evaluate("bash", jsonArgs, BackgroundRequestContext.INSTANCE));
    }

    private static SafetyPolicy loadPolicy(Path dir) throws Exception {
        Path policyFile = dir.resolve("safety-policy.yml");
        Files.writeString(policyFile, POLICY);
        return SafetyPolicy.load(policyFile);
    }
}
